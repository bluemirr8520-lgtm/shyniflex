package io.mirr.shynigsy.data

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class VisibleProgressSyncTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ShyniClient
    private val movie = MediaItem(5, 2, "영화", "movie", viewItemId = 22)

    @Before fun setup() {
        SpoilerAccessRegistry.clearAll()
        server = MockWebServer().apply { start() }
        client = ShyniClient(server.url("/").toString(), "account")
    }
    @After fun close() { SpoilerAccessRegistry.clearAll(); server.shutdown() }

    @Test fun visibleHistoryUsesOneExistingBatchAndNeverFetchesCatalogOrVersions() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"5":{"position_ms":12000},"6":{"completed":true}}"""))
        val result = client.refreshVisibleProgress(listOf(movie, movie, movie.copy(id = 6)))
        assertEquals(2, result.size)
        assertEquals(12_000L, result.first().resumeMs)
        assertTrue(result.last().watched)
        val request = server.takeRequest()
        assertEquals("/playback/progress?item_ids=5,6&library_view_id=2", request.path)
        assertEquals("Bearer account", request.getHeader("Authorization"))
        assertEquals(1, server.requestCount)
    }

    @Test fun sameMetadataIdsInDifferentLibrariesKeepTheirHistorySeparate() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"5":{"completed":true}}"""))
        server.enqueue(MockResponse().setBody("{}"))
        val result = client.refreshVisibleProgress(listOf(movie, movie.copy(libraryId = 3)))
        assertTrue(result.first().watched)
        assertFalse(result.last().watched)
        assertTrue(server.takeRequest().path!!.endsWith("library_view_id=2"))
        assertTrue(server.takeRequest().path!!.endsWith("library_view_id=3"))
    }

    @Test fun virtualMultipartPositionsAndNonplayableCardsCreateNoRequests() = runBlocking {
        val result = client.refreshVisibleProgress(listOf(movie.copy(localResumeOnly = true), movie.copy(type = "show")))
        assertTrue(result.isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test fun accountSwitchDiscardsTheInFlightReply() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"5":{"completed":true}}""").setBodyDelay(250, TimeUnit.MILLISECONDS))
        val request = async(Dispatchers.Default) { runCatching { client.refreshVisibleProgress(listOf(movie)) }.exceptionOrNull() }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        client.token = "different-account"
        assertTrue(request.await() is CancellationException)
    }

    @Test fun privateTargetsRequireAnActiveGrantBeforeAnyRequest() = runBlocking {
        val error = runCatching { client.refreshVisibleProgress(listOf(movie.copy(isSpoiler = true))) }.exceptionOrNull()
        assertTrue(error is ApiException)
        assertEquals(403, (error as ApiException).status)
        assertEquals(0, server.requestCount)
    }

    @Test fun aFailedReadNeverInventsAnUnwatchedResult() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setBody("{}"))
        assertTrue(runCatching { client.refreshVisibleProgress(listOf(movie.copy(watched = true))) }.exceptionOrNull() is ApiException)
        assertEquals(1, server.requestCount)
    }
}
