package io.mirr.shynigsy.data

import io.mirr.shynigsy.player.commitPlaybackProgress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ProgressSlowServerTest {
    @Test fun validProgressResponseAfterSixSecondsCommitsWithoutRestartingTheWrite() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("{\"ok\":true}").setHeadersDelay(6, TimeUnit.SECONDS))
            // Make an accidental premature retry observable without hanging the test.
            repeat(2) { server.enqueue(MockResponse().setBody("{\"ok\":true}")) }
            val client = ShyniClient(server.url("/").toString(), "fixture-account", deviceId = "fixture-device")
            val source = MediaItem(23, 8, "Fixture", "episode", viewItemId = 501)
            val spec = PlaybackSpec("Fixture", server.url("/stream/90").toString(), itemId = 23,
                libraryId = 8, partId = 90, viewItemId = 501, sessionId = "fixture-session", sourceItem = source)
            withTimeout(20_000) {
                commitPlaybackProgress {
                    client.saveProgress(spec, 42_000, 100_000, "playing", 12_000, completionEligible = false)
                }
            }
            assertEquals(1, server.requestCount)
            val request = server.takeRequest(1, TimeUnit.SECONDS) ?: throw AssertionError("No progress request")
            assertEquals("/playback/progress", request.requestUrl!!.encodedPath)
            val body = JSONObject(request.body.readUtf8())
            assertEquals(42_000L, body.getLong("position_ms"))
            assertEquals(12_000L, body.getLong("watched_ms"))
            assertEquals(90, body.getInt("part_id"))
            assertEquals(501, body.getInt("view_item_id"))
            assertFalse(body.getBoolean("completion_eligible"))
        }
    }
}
