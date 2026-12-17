package io.mirr.shynigsy.data

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class CellularPlaybackConversionTest {
    @Test fun mobilePolicyBuildsAuthorized480StreamForTheSelectedFile() = runBlocking {
        MockWebServer().use { server ->
            val requests = CopyOnWriteArrayList<RecordedRequest>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.add(request)
                    return when (request.requestUrl!!.encodedPath) {
                        "/playback/transcode-ticket/90" -> MockResponse().setBody("""{"ticket":"fixture-video","mode":"video"}""")
                        "/stream-ticket/90" -> MockResponse().setBody("""{"ticket":"fixture-subtitles","library_view_id":8,"view_item_id":501}""")
                        "/subtitles/90" -> MockResponse().setBody("[]")
                        "/transcode/90/hls" -> MockResponse().setResponseCode(404) // Old-server progressive compatibility.
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            val client = ShyniClient(server.url("/").toString(), "fixture-account")
            val original = PlaybackSpec("Fixture", server.url("/stream/90?ticket=old").toString(),
                itemId = 23, libraryId = 8, partId = 90, viewItemId = 501, resumeMs = 42_000,
                durationMs = 7_200_000, progressToken = "fixture-context", selectedAudioStreamIndex = 2,
                sourceItem = MediaItem(23, 8, "Fixture", "movie", viewItemId = 501))
            val converted = applyPlaybackNetworkQuality(original, PlaybackNetwork.CELLULAR) { source, height, position ->
                client.convertPlayback(source, height, position)
            }
            val stream = converted.url.toHttpUrl()
            assertEquals("/transcode/90", stream.encodedPath)
            assertEquals("video", stream.queryParameter("mode"))
            assertEquals("480", stream.queryParameter("max_height"))
            assertEquals("42000", stream.queryParameter("start_ms"))
            assertEquals("2", stream.queryParameter("audio_stream_index"))
            assertEquals("fixture-video", stream.queryParameter("ticket"))
            assertEquals(480, converted.conversionHeight)
            assertEquals(42_000L, converted.streamStartPositionMs)
            assertEquals(original.itemId, converted.itemId)
            assertEquals(original.partId, converted.partId)
            assertFalse(converted.qualitySelectionExplicit)
            val ticket = requests.first { it.requestUrl!!.encodedPath == "/playback/transcode-ticket/90" }
            assertEquals("POST", ticket.method)
            assertEquals("video", ticket.requestUrl!!.queryParameter("mode"))
            assertEquals("fixture-context", ticket.requestUrl!!.queryParameter("playback_context_token"))
            val hls = requests.single { it.requestUrl!!.encodedPath == "/transcode/90/hls" }
            assertEquals("POST", hls.method)
            assertEquals("480", hls.requestUrl!!.queryParameter("max_height"))
            assertEquals("42000", hls.requestUrl!!.queryParameter("start_ms"))
            assertEquals(converted.sessionId, hls.requestUrl!!.queryParameter("client_session_id"))

            val manual = client.convertPlayback(converted.copy(qualitySelectionExplicit = true), 720, 50_000)
            assertTrue(manual.qualitySelectionExplicit)
            assertEquals("720", manual.url.toHttpUrl().queryParameter("max_height"))
            assertEquals("720", requests.last { it.requestUrl!!.encodedPath == "/transcode/90/hls" }
                .requestUrl!!.queryParameter("max_height"))
        }
    }

    @Test fun expiredPlaylistPreparationCanContinueOnlyWithAnAuthorized480pStream() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = ShyniClient(server.url("/").toString(), "fixture-account")
            val original = PlaybackSpec("Fixture", server.url("/stream/90?ticket=old").toString(),
                itemId = 23, libraryId = 8, partId = 90, viewItemId = 501, sessionId = "player",
                progressToken = "fixture-context", resumeMs = 42_000, subtitlesPending = true,
                sourceItem = MediaItem(23, 8, "Fixture", "movie", viewItemId = 501))
            server.enqueue(MockResponse().setBody("""{"ticket":"video","library_view_id":8,"view_item_id":501}"""))
            server.enqueue(MockResponse().setResponseCode(500)
                .setBody("""{"detail":"ffmpeg가 HLS playlist를 준비하지 못했습니다"}"""))
            val ready = applyPlaybackNetworkQuality(original, PlaybackNetwork.CELLULAR, convert = client::convertInitialPlayback)
            assertFalse(ready.isHlsConversion)
            assertTrue(ready.isServerConversion)
            assertEquals(480, ready.conversionHeight)
            assertEquals(42_000L, ready.streamStartPositionMs)
            assertTrue(ready.subtitlesPending)
            val url = ready.url.toHttpUrl()
            assertEquals("/transcode/90", url.encodedPath)
            assertEquals("480", url.queryParameter("max_height"))
            assertEquals("video", url.queryParameter("ticket"))
            assertEquals("player", url.queryParameter("client_session_id"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun mobileTranscodeRefusalDoesNotRequestAnOriginalTicket() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"denied"}"""))
            server.start()
            val client = ShyniClient(server.url("/").toString(), "fixture-account")
            val original = PlaybackSpec("Fixture", server.url("/stream/90?ticket=old").toString(),
                itemId = 23, libraryId = 8, partId = 90, viewItemId = 501, progressToken = "fixture-context")
            val error = runCatching {
                applyPlaybackNetworkQuality(original, PlaybackNetwork.CELLULAR) { source, height, position ->
                    client.convertPlayback(source, height, position)
                }
            }.exceptionOrNull()
            assertTrue(error is ApiException)
            assertEquals(403, (error as ApiException).status)
            assertEquals(1, server.requestCount)
            assertEquals("/playback/transcode-ticket/90", server.takeRequest().requestUrl!!.encodedPath)
        }
    }
}
