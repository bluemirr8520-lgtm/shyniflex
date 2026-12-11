package io.mirr.shynigsy.data

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlexPlayerServerTest {
    private val spec = PlaybackSpec("Movie", "https://media.test/pms/library/parts/81/file.mkv",
        itemId = 7, libraryId = 3, partId = 81, sessionId = "watch")

    @Test fun onlyTheInMemoryPlaybackUrlGetsTheToken() {
        val client = PlexPlayerServer("https://media.test/pms", "sample-token", "test-player")
        assertEquals("sample-token", client.playbackUrl(spec).toHttpUrl().queryParameter("X-Plex-Token"))
        assertTrue(client.playbackHeaders(spec).isEmpty())
        assertFalse(spec.toJson().contains("sample-token"))
        assertThrows(ApiException::class.java) { client.playbackUrl(spec.copy(url = "https://media.test/other")) }
        assertThrows(ApiException::class.java) { client.playbackUrl(spec.copy(url = "https://other.test/pms/library")) }
    }

    @Test fun reportsPlexStopAndScrobblesOncePerPlayback() = runBlocking {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setResponseCode(200)) }
            val client = PlexPlayerServer(server.url("/").toString(), "sample-token", "test-player")
            client.saveProgress(spec, 8000, 8000, "completed", 8000, true)
            val update = server.takeRequest()
            assertEquals("/:/timeline", update.requestUrl!!.encodedPath)
            assertEquals("stopped", update.requestUrl!!.queryParameter("state"))
            assertEquals("8000", update.requestUrl!!.queryParameter("time"))
            assertEquals("7", update.requestUrl!!.queryParameter("ratingKey"))
            client.markPlaybackWatched(spec)
            client.markPlaybackWatched(spec)
            assertEquals(2, server.requestCount)
            assertEquals("/:/scrobble", server.takeRequest().requestUrl!!.encodedPath)
            client.markPlaybackWatched(spec.copy(sessionId = "another-watch"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun firstPartEofDoesNotScrobbleOrConsumeTheFinalPartsCompletion() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200))
            val client = PlexPlayerServer(server.url("/").toString(), "sample-token", "test-player")
            val first = spec.copy(durationMs = 60_000, plexTimelineOffsetMs = 0,
                plexTimelineDurationMs = 100_000, plexPartIndex = 0, plexPartCount = 2)
            client.markPlaybackWatched(first)
            assertEquals(0, server.requestCount)
            client.markPlaybackWatched(first.copy(partId = 82, durationMs = 40_000,
                plexTimelineOffsetMs = 60_000, plexPartIndex = 1))
            assertEquals(1, server.requestCount)
            assertEquals("/:/scrobble", server.takeRequest().requestUrl!!.encodedPath)
        }
    }

    @Test fun finalPartWithUnknownTimelineNeverMarksTheWholeItemWatched() = runBlocking {
        MockWebServer().use { server ->
            val client = PlexPlayerServer(server.url("/").toString(), "sample-token", "test-player")
            client.markPlaybackWatched(spec.copy(durationMs = 40_000, plexTimelineOffsetMs = null,
                plexTimelineDurationMs = 0, plexPartIndex = 1, plexPartCount = 2))
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun nextEpisodeStartsAtItsFirstFileWhileNormalPlaybackUsesTheResumedFile() = runBlocking {
        MockWebServer().use { server ->
            val metadata = """{"MediaContainer":{"Metadata":[{"ratingKey":"7","librarySectionID":3,
                "type":"episode","title":"Next episode","duration":100000,"viewOffset":75000,
                "Media":[{"Part":[
                    {"id":81,"key":"/library/parts/81/first.mkv","duration":60000},
                    {"id":82,"key":"/library/parts/82/second.mkv","duration":40000}
                ]}]}]}}"""
            repeat(2) { server.enqueue(MockResponse().setBody(metadata)) }
            val client: PlayerServer = PlexPlayerServer(server.url("/").toString(), "sample-token", "test-player")
            val item = MediaItem(7, 3, "Next episode", "episode")
            val continued = client.playback(item)
            assertEquals(82, continued.partId)
            assertEquals(15_000L, continued.resumeMs)
            assertEquals(60_000L, continued.plexTimelineOffsetMs)
            val next = client.playbackFromStart(item)
            assertEquals(81, next.partId)
            assertEquals(0L, next.resumeMs)
            assertEquals(0L, next.plexTimelineOffsetMs)
            assertEquals(60_000L, next.durationMs)
            assertEquals(100_000L, next.plexTimelineDurationMs)
            assertEquals(75_000L, next.sourceItem!!.resumeMs)
            assertEquals(2, server.requestCount)
        }
    }
}
