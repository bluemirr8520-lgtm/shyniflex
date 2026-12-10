package io.mirr.shynigsy.data

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class PlexInteractiveRequestTest {
    private val item = MediaItem(42, 9, "Fixture", "movie")
    private fun client(server: MockWebServer, token: String = "fixture-token") =
        PlexClient(server.url("/").toString(), token, "fixture-device")

    private fun metadata() = MockResponse().setBody("""{"MediaContainer":{"size":1,"totalSize":1,"Metadata":[
        {"ratingKey":"42","librarySectionID":9,"type":"movie","title":"Fresh fixture","duration":600000,
        "Media":[{"container":"mkv","videoCodec":"h264","Part":[{"id":90,
        "key":"/library/parts/90/file.mkv","container":"mkv"}]}]}]}}""")
    private fun emptySections() = MockResponse().setBody("""{"MediaContainer":{"Directory":[]}}""")

    @Test fun interactiveDetailChildrenAndPageBypassSaturatedCatalogWithoutPromotingDefaultReads() = runBlocking {
        val blocked = CountDownLatch(2)
        val release = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                    "/library/sections" -> {
                        blocked.countDown()
                        release.await(15, TimeUnit.SECONDS)
                        emptySections()
                    }
                    "/library/metadata/42", "/library/metadata/10/children", "/library/sections/9/all" -> metadata()
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val active = client(server)
            val catalog = (1..2).map { async { active.libraries() } }
            val defaultDetail = async { active.itemInfo(item) }
            try {
                withTimeout(5_000) { while (blocked.count > 0) delay(5) }
                withTimeout(5_000) {
                    withContext(PlexInteractiveRequest) {
                        val info = active.itemInfo(item)
                        assertEquals("Fresh fixture", info.item.title)
                        assertEquals(90, info.versions.single().partId)
                        assertEquals(42, active.children(MediaItem(10, 9, "Season", "season")).single().id)
                        assertEquals(42, active.page(Library(9, "Movies", "movie")).items.single().id)
                    }
                }
                assertEquals(1L, release.count)
                assertTrue(catalog.all { !it.isCompleted })
                assertFalse(defaultDetail.isCompleted)
                assertEquals(5, server.requestCount)
                repeat(5) { assertEquals("fixture-token", server.takeRequest().getHeader("X-Plex-Token")) }
            } finally {
                release.countDown()
                catalog.awaitAll()
                defaultDetail.await()
            }
        }
    }

    @Test fun interactiveScopeKeepsExplicitControlAndCollectionWritesOutOfPreparationSlots() = runBlocking {
        val blocked = CountDownLatch(2)
        val release = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl!!.encodedPath == "/library/sections") {
                        blocked.countDown()
                        release.await(15, TimeUnit.SECONDS)
                        return emptySections()
                    }
                    return MockResponse().setResponseCode(200)
                }
            }
            val active = client(server)
            val preparation = (1..3).map { async(PlexInteractiveRequest) { active.libraries() } }
            try {
                withTimeout(5_000) { while (blocked.count > 0) delay(5) }
                withTimeout(5_000) {
                    withContext(PlexInteractiveRequest) {
                        active.setWatched(42, true)
                        active.request("/library/sections/9/all", expectContainer = false, method = "PUT")
                    }
                }
                assertEquals(4, server.requestCount)
                assertEquals(1L, release.count)
                assertTrue(preparation.all { !it.isCompleted })
                val requests = (1..4).map { server.takeRequest() }
                assertEquals(2, requests.count { it.requestUrl!!.encodedPath == "/library/sections" })
                assertEquals(1, requests.count { it.requestUrl!!.encodedPath == "/:/scrobble" })
                assertEquals(1, requests.count { it.method == "PUT" })
            } finally {
                release.countDown()
                preparation.awaitAll()
            }
        }
    }

    @Test fun interactiveDetailAlwaysUsesTheCurrentTokenAndNeverFallsBackToOldMetadata() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata())
            server.enqueue(MockResponse().setResponseCode(403))
            withContext(PlexInteractiveRequest) {
                assertEquals("Fresh fixture", client(server, "first-user").itemInfo(item).item.title)
                val failure = runCatching { client(server, "second-user").itemInfo(item) }.exceptionOrNull()
                assertEquals(403, (failure as? PlexRequestException)?.status)
            }
            assertEquals(2, server.requestCount)
            assertEquals("first-user", server.takeRequest().getHeader("X-Plex-Token"))
            assertEquals("second-user", server.takeRequest().getHeader("X-Plex-Token"))
        }
    }
}
