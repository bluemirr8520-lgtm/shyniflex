package io.mirr.shynigsy.data

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class PlexControlPriorityTest {
    @Test fun playbackStateAndWatchedWritesBypassRunningAndQueuedCatalogRequests() = runBlocking {
        val blocked = CountDownLatch(2)
        val release = CountDownLatch(1)
        val writes = AtomicInteger()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.encodedPath == "/library/sections") {
                        blocked.countDown()
                        release.await(8, TimeUnit.SECONDS)
                        return MockResponse().setBody("""{"MediaContainer":{"Directory":[]}}""")
                    }
                    if (request.requestUrl?.encodedPath in setOf("/:/timeline", "/:/scrobble", "/:/unscrobble")) {
                        writes.incrementAndGet()
                        return MockResponse().setResponseCode(200)
                    }
                    return MockResponse().setResponseCode(404)
                }
            }
            val browse = PlexClient(server.url("/").toString(), "test-token", "test-browser")
            val player = PlexClient(server.url("/").toString(), "test-token", "test-player")
            val reads = (1..4).map { async { browse.libraries() } }
            try {
                // Suspend until async children enqueue; do not block runBlocking's dispatcher.
                withTimeout(2_000) {
                    while (blocked.count > 0) kotlinx.coroutines.delay(5)
                }
                withTimeout(2_000) {
                    player.timeline(PlaybackSpec(url = server.url("/part.mp4").toString(), title = "Fixture",
                        itemId = 1, libraryId = 1, partId = 1), 1_000, 10_000, "playing")
                    player.setWatched(1, true)
                    player.setWatched(1, false)
                }
                assertEquals(3, writes.get())
                assertEquals(1L, release.count)
                assertTrue(reads.all { !it.isCompleted })
            } finally {
                release.countDown()
                reads.awaitAll()
            }
        }
    }
}
