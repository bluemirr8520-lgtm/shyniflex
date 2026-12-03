package io.mirr.shynigsy.data

import io.mirr.shynigsy.player.PlaybackProgressFailureStage
import io.mirr.shynigsy.player.commitPlaybackProgress
import io.mirr.shynigsy.player.isTransientProgressFailure
import io.mirr.shynigsy.player.playbackProgressFailure
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PlexProgressDeliveryTest {
    private val spec = PlaybackSpec("Fixture", "https://fixture.test/library/parts/81/file.mkv",
        itemId = 7, libraryId = 3, partId = 81, sessionId = "fixture-watch")

    @Test fun busyPlexTimelineGetsTimeToAcknowledgeWithoutDuplicateWrites() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setHeadersDelay(6, TimeUnit.SECONDS))
            repeat(2) { server.enqueue(MockResponse().setResponseCode(200)) }
            val client = PlexPlayerServer(server.url("/").toString(), "fixture-token", "fixture-player")
            withTimeout(20_000) {
                commitPlaybackProgress { client.saveProgress(spec, 42_000, 100_000, "playing", 12_000, false) }
            }
            assertEquals(1, server.requestCount)
            val request = server.takeRequest(1, TimeUnit.SECONDS) ?: throw AssertionError("No timeline request")
            assertEquals("/:/timeline", request.requestUrl!!.encodedPath)
            assertEquals("42000", request.requestUrl!!.queryParameter("time"))
            assertEquals("7", request.requestUrl!!.queryParameter("ratingKey"))
            assertEquals("fixture-watch", request.requestUrl!!.queryParameter("X-Plex-Session-Identifier"))
        }
    }

    @Test fun accessDenialDoesNotRetryAndRetainsItsSafeHttpStatus() = runBlocking {
        for (status in listOf(401, 403, 404, 422)) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(status))
                repeat(2) { server.enqueue(MockResponse().setResponseCode(200)) }
                val client = PlexPlayerServer(server.url("/").toString(), "fixture-token", "fixture-player")
                val error = runCatching {
                    commitPlaybackProgress(pause = { fail("Access denial must not retry") }) {
                        client.saveProgress(spec, 42_000, 100_000, "playing", 12_000, false)
                    }
                }.exceptionOrNull()
                assertTrue(error is PlexRequestException)
                assertEquals(1, server.requestCount)
                val details = playbackProgressFailure(PlaybackProgressFailureStage.POSITION, error as Exception)
                assertEquals(status, details.httpStatus)
                assertFalse(details.toString().contains("fixture-token"))
            }
        }
    }

    @Test fun retryClassificationUsesPlexHttpStatusRatherThanIOExceptionInheritance() {
        for (status in listOf(408, 429, 500, 502, 503, 599))
            assertTrue("HTTP $status", isTransientProgressFailure(PlexRequestException(status, "fixture")))
        for (status in listOf(301, 400, 401, 403, 404, 409, 422))
            assertFalse("HTTP $status", isTransientProgressFailure(PlexRequestException(status, "fixture")))
    }
}
