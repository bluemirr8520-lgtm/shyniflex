package io.mirr.shynigsy.data

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ShyniLibraryTitleIndexTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ShyniClient
    private val library = Library(7, "영화", "movie")

    @Before fun setup() {
        SpoilerAccessRegistry.clearAll()
        server = MockWebServer().apply { start() }
        client = ShyniClient(server.url("/").toString(), "first-account")
    }
    @After fun close() { SpoilerAccessRegistry.clearAll(); server.shutdown() }

    private fun catalog(aCount: Int = 90, bCount: Int = 70, koreanCount: Int = 40): String {
        val rows = JSONArray()
        repeat(aCount + bCount + koreanCount) { index ->
            val letter = if (index < aCount) "A" else if (index < aCount + bCount) "B" else "가"
            rows.put(JSONObject().put("id", index + 1).put("title", "$letter ${index + 1}").put("view_item_id", index + 101))
        }
        return rows.toString()
    }

    @Test fun indexIncludesUnloadedWorksAndJumpReusesTheExistingCompleteCatalog() = runBlocking {
        server.enqueue(MockResponse().setBody(catalog()))
        repeat(3) { server.enqueue(MockResponse().setBody("{}")) }
        val first = client.items(library)
        assertEquals(60, first.items.size)
        val entries = client.libraryTitleIndex(library)
        assertEquals(90, entries.single { it.key == "B" }.offset)
        assertEquals(160, entries.single { it.key == "ㄱ" }.offset)
        assertEquals(40, entries.single { it.key == "ㄱ" }.count)
        val jump = client.indexedItems(library, "B")
        assertEquals(90, jump.offset)
        assertEquals(91, jump.page.items.first().id)
        assertEquals(150, jump.page.items.last().id)
        assertEquals(200, jump.page.total)
        val next = client.items(library, offset = jump.offset + jump.page.items.size)
        assertEquals(151, next.items.first().id)
        assertEquals(200, next.items.last().id)
        val requests = (1..4).map { server.takeRequest() }
        assertEquals("/libraries/7/movies?sort=title&sort_dir=asc", requests.first().path)
        assertTrue(requests.drop(1).all { it.path!!.startsWith("/playback/progress?item_ids=") })
        assertEquals(4, server.requestCount)
    }

    @Test fun openingTheIndexDoesNotReadWatchHistoryOrPlaybackFiles() = runBlocking {
        server.enqueue(MockResponse().setBody(catalog()))
        val entries = client.libraryTitleIndex(library)
        assertEquals(setOf("A", "B", "ㄱ"), entries.map { it.key }.toSet())
        assertEquals(1, server.requestCount)
        assertEquals("/libraries/7/movies?sort=title&sort_dir=asc", server.takeRequest().path)
    }

    @Test fun keyIsResolvedAgainWhenTheCatalogWasInvalidatedAfterTheDialogOpened() = runBlocking {
        server.enqueue(MockResponse().setBody(catalog()))
        assertEquals(90, client.libraryTitleIndex(library).single { it.key == "B" }.offset)
        client.clearSpoilerGrant() // Invalidates catalog snapshots without modifying server records.
        server.enqueue(MockResponse().setBody(catalog(aCount = 110)))
        server.enqueue(MockResponse().setBody("{}"))
        val jump = client.indexedItems(library, "B")
        assertEquals(110, jump.offset)
        assertEquals(111, jump.page.items.first().id)
    }

    @Test fun aDifferentSortCanRequestAFreshTitleSnapshotWithoutReadingProgress() = runBlocking {
        server.enqueue(MockResponse().setBody(catalog()))
        server.enqueue(MockResponse().setBody(catalog(aCount = 10)))
        client.libraryTitleIndex(library)
        assertEquals(10, client.libraryTitleIndex(library, refresh = true).single { it.key == "B" }.offset)
        assertEquals(2, server.requestCount)
    }

    @Test fun changingAccountDiscardsTheInflightIndexAndItsCache() = runBlocking {
        server.enqueue(MockResponse().setBody(catalog()).setBodyDelay(200, TimeUnit.MILLISECONDS))
        val request = async(Dispatchers.Default) { runCatching { client.libraryTitleIndex(library) }.exceptionOrNull() }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        client.token = "different-account"
        assertTrue(request.await() is CancellationException)
        server.enqueue(MockResponse().setBody(catalog(aCount = 3, bCount = 0, koreanCount = 0)))
        assertEquals(3, client.libraryTitleIndex(library).single().count)
        assertEquals("Bearer different-account", server.takeRequest().getHeader("Authorization"))
    }

    @Test fun lockedPrivateLibrariesDoNotSendRequests() = runBlocking {
        val error = runCatching { client.libraryTitleIndex(library.copy(isSpoiler = true)) }.exceptionOrNull()
        assertTrue(error is ApiException)
        assertEquals(403, (error as ApiException).status)
        assertEquals(0, server.requestCount)
    }

    @Test fun privateRowsCannotExposeEvenLetterCountsWithoutAGrant() = runBlocking {
        server.enqueue(MockResponse().setBody("""[{"id":1,"title":"Hidden","spoiler_enabled":true}]"""))
        val error = runCatching { client.libraryTitleIndex(library) }.exceptionOrNull()
        assertTrue(error is ApiException)
        assertEquals(403, (error as ApiException).status)
    }

    @Test fun failedCatalogIsRetryableAndUnknownLettersDoNotFetchProgress() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setBody("{}"))
        assertTrue(runCatching { client.libraryTitleIndex(library) }.isFailure)
        server.enqueue(MockResponse().setBody(catalog(aCount = 2, bCount = 0, koreanCount = 0)))
        assertEquals(listOf("A"), client.libraryTitleIndex(library).map { it.key })
        assertTrue(runCatching { client.indexedItems(library, "Z") }.exceptionOrNull() is ApiException)
        assertEquals(2, server.requestCount)
    }

    @Test fun backgroundRefreshPreservesTheWholeIndexedWindowAndFetchesANewSnapshot() = runBlocking {
        server.enqueue(MockResponse().setBody(catalog()))
        client.libraryTitleIndex(library)
        val fresh = JSONArray(catalog()).also { rows ->
            (0 until rows.length()).forEach { index ->
                rows.getJSONObject(index).put("title", rows.getJSONObject(index).getString("title") + " 새 목록")
            }
        }.toString()
        server.enqueue(MockResponse().setBody(fresh))
        repeat(2) { server.enqueue(MockResponse().setBody("{}")) }
        val updated = client.refreshedItemsWindow(library, offset = 90, loadedCount = 110)
        assertEquals(90, updated.offset)
        assertEquals(110, updated.page.items.size)
        assertEquals(91, updated.page.items.first().id)
        assertEquals(200, updated.page.items.last().id)
        assertTrue(updated.page.items.all { it.title.endsWith("새 목록") })
        assertEquals(200, updated.page.total)
        val requests = (1..4).map { server.takeRequest() }
        assertEquals(2, requests.count { it.path!!.startsWith("/libraries/7/movies?") })
        val progress = requests.filter { it.path!!.startsWith("/playback/progress?") }
            .flatMap { it.requestUrl!!.queryParameter("item_ids")!!.split(",").map(String::toInt) }
        assertEquals((91..200).toList(), progress)
        assertEquals(90, client.libraryTitleIndex(library).single { it.key == "B" }.offset)
        assertEquals(4, server.requestCount)
    }

    @Test fun backgroundRefreshRetainsTheLoadedRangeEvenAtTheBeginningOfTheLibrary() = runBlocking {
        server.enqueue(MockResponse().setBody(catalog()))
        repeat(2) { server.enqueue(MockResponse().setBody("{}")) }
        val updated = client.refreshedItemsWindow(library, offset = 0, loadedCount = 120)
        assertEquals(0, updated.offset)
        assertEquals(120, updated.page.items.size)
        assertEquals(1, updated.page.items.first().id)
        assertEquals(120, updated.page.items.last().id)
        assertEquals(3, server.requestCount)
    }

    @Test fun aShrunkenCatalogReturnsItsClampedOffsetWithoutReadingOutOfRangeHistory() = runBlocking {
        server.enqueue(MockResponse().setBody(catalog(aCount = 30, bCount = 0, koreanCount = 0)))
        val updated = client.refreshedItemsWindow(library, offset = 90, loadedCount = 110)
        assertEquals(30, updated.offset)
        assertEquals(30, updated.page.total)
        assertTrue(updated.page.items.isEmpty())
        assertEquals(updated.page.total, updated.offset + updated.page.items.size)
        assertEquals(1, server.requestCount)
    }
}
