package io.mirr.shynigsy.data

import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class HomeRecoveryIntegrationTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ShyniClient
    private val movie = Library(8, "영화", "movie")
    private val next = Library(9, "신작", "movie")
    private val history = "/continue-watching?limit=30"
    private fun shelf(id: Int) = "/libraries/$id/movies?sort=added&sort_dir=desc"
    private fun progress(id: Int) = "/playback/progress?item_ids=${id * 10 + 1}&library_view_id=$id"

    @Before fun setup() {
        server = MockWebServer().apply { start() }
        client = ShyniClient(server.url("/").toString(), "fixture-account", deviceId = "fixture-device")
    }

    @After fun close() = server.shutdown()

    private fun response(code: Int, body: String = "{}") = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "application/json").setBody(body)

    // Always answer unexpected requests so an extra attempt fails a count assertion instead of hanging.
    private fun respond(block: (String) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = block(request.path.orEmpty())
        }
    }

    private fun assertReads(vararg expected: String) {
        assertEquals(expected.size, server.requestCount)
        val paths = List(expected.size) {
            val request = server.takeRequest(3, TimeUnit.SECONDS) ?: error("Missing home request")
            assertEquals("GET", request.method)
            assertEquals(0L, request.bodySize)
            assertEquals("Bearer fixture-account", request.getHeader("Authorization"))
            assertEquals("fixture-device", request.getHeader("X-Device-Id"))
            assertNull(request.getHeader("X-Shyni-Spoiler"))
            requireNotNull(request.path)
        }
        // Shelves load in parallel; the wire order between distinct libraries is not significant.
        assertEquals(expected.sorted(), paths.sorted())
    }

    @Test fun librariesRecoverFromServiceUnavailable() = runBlocking {
        val attempts = AtomicInteger()
        respond { if (attempts.incrementAndGet() == 1) response(503)
            else response(200, """[{"id":8,"name":"영화","type":"movies"}]""") }

        assertEquals(listOf(movie), client.libraries(recoverStartup = true))
        assertReads("/libraries", "/libraries")
    }

    @Test fun continueWatchingRecoversFromBadGatewayWithoutLosingPosition() = runBlocking {
        val attempts = AtomicInteger()
        respond { if (attempts.incrementAndGet() == 1) response(502)
            else response(200, """{"items":[{"id":1,"metadata_item_id":81,"library_view_id":8,
                "view_item_id":801,"type":"movie","title":"영화","position_ms":45000,"duration_ms":120000}]}""") }

        val row = client.continueWatching(recoverStartup = true).single()
        assertEquals(81, row.id)
        assertEquals(8, row.libraryId)
        assertEquals(801, row.viewItemId)
        assertEquals(45_000L, row.resumeMs)
        assertReads(history, history)
    }

    @Test fun onlyTheFailedShelfIsRetriedAndNeitherShelfFlashesAnError() = runBlocking {
        val attempts = AtomicInteger()
        val snapshots = Collections.synchronizedList(mutableListOf<RecentArtworkUpdate>())
        respond { path ->
            when (path) {
                shelf(8) -> if (attempts.incrementAndGet() == 1) response(503)
                    else response(200, """[{"id":81,"title":"영화 A","view_item_id":801}]""")
                shelf(9) -> response(200, """[{"id":91,"title":"영화 B","view_item_id":901}]""")
                progress(8) -> response(200, """{"items":[{"metadata_item_id":81,"completed":true}]}""")
                progress(9) -> response(200, """{"items":[{"metadata_item_id":91,"completed":true}]}""")
                else -> response(404)
            }
        }
        val result = client.recentlyAdded(listOf(movie, next),
            onArtworkReady = { snapshots.add(it) }, recoverStartup = true)

        assertEquals(listOf(81, 91), result.map { it.id })
        assertTrue(result.all { it.watchState == MediaWatchState.WATCHED && it.watched })
        assertEquals(result, snapshots.last().items)
        assertTrue(snapshots.all { it.transientViewIds.isEmpty() && it.deniedViewIds.isEmpty() })
        for (id in listOf(8, 9)) {
            val statuses = snapshots.map { it.statuses.getValue(id) }
            assertEquals(RecentLibraryStatus.LOADING, statuses.first())
            assertEquals(RecentLibraryStatus.READY, statuses.last())
            assertTrue(statuses.dropWhile { it == RecentLibraryStatus.LOADING }.all { it == RecentLibraryStatus.READY })
            assertTrue(snapshots.any { snapshot -> snapshot.items.any { it.libraryId == id && it.watchState == null } })
        }
        assertReads(shelf(8), shelf(8), shelf(9), progress(8), progress(9))
    }

    @Test fun aDeniedShelfIsRemovedWithoutRetryingTheCatalog() = runBlocking {
        val snapshots = mutableListOf<RecentArtworkUpdate>()
        respond { response(403) }
        val failure = runCatching {
            client.recentlyAdded(listOf(movie), onArtworkReady = { snapshots.add(it) }, recoverStartup = true)
        }.exceptionOrNull()

        assertTrue(failure is RecentLibrariesIncompleteException)
        assertEquals(setOf(8), snapshots.last().deniedViewIds)
        assertFalse(8 in snapshots.last().retainViewIds)
        assertEquals(RecentLibraryStatus.ERROR, snapshots.last().statuses[8])
        assertReads(shelf(8))
    }

    @Test fun expiredOrForbiddenCredentialsNeverTriggerStartupRecovery() = runBlocking {
        respond { if (it == history) response(403) else response(401) }
        val libraries = runCatching { client.libraries(recoverStartup = true) }.exceptionOrNull()
        val resume = runCatching { client.continueWatching(recoverStartup = true) }.exceptionOrNull()
        val movies = runCatching {
            client.recentlyAdded(listOf(movie), onArtworkReady = {}, recoverStartup = true)
        }.exceptionOrNull()

        assertEquals(401, (libraries as ApiException).status)
        assertEquals(403, (resume as ApiException).status)
        assertEquals(401, (movies as ApiException).status)
        assertReads("/libraries", history, shelf(8))
    }

    @Test fun ordinaryCallsKeepTheirSingleAttemptBehavior() = runBlocking {
        respond { response(503) }
        val libraries = runCatching { client.libraries() }.exceptionOrNull()
        val resume = runCatching { client.continueWatching() }.exceptionOrNull()
        val movies = runCatching { client.recentlyAdded(listOf(movie)) }.exceptionOrNull()

        for (failure in listOf(libraries, resume, movies)) assertEquals(503, (failure as ApiException).status)
        assertReads("/libraries", history, shelf(8))
    }
}
