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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PlexResolutionChangeTest {
    @Test fun mobileDefaultRequests480ResolutionAndBitrateFromPms() = runBlocking {
        MockWebServer().use { pms ->
            val decisions = CopyOnWriteArrayList<RecordedRequest>()
            pms.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                    "/plex/library/metadata/7" -> MockResponse().setBody(metadata)
                    "/plex/video/:/transcode/universal/decision" -> {
                        decisions.add(request)
                        MockResponse().setBody("""{"MediaContainer":{"generalDecisionCode":1001,"transcodeDecisionCode":1001}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            pms.start()
            val client = PlexClient(pms.url("/plex").toString(), "fixture-token", "fixture-client")
            val original = client.playback(MediaItem(7, 3, "Fixture", "movie"), selectedPartId = 82)
                .copy(resumeMs = 42_000)
            val converted = applyPlaybackNetworkQuality(original, PlaybackNetwork.CELLULAR) { source, height, position ->
                client.convertPlayback(source, height, position, source.selectedAudioStreamIndex, null)
            }
            assertEquals(480, converted.conversionHeight)
            assertEquals(42_000L, converted.streamStartPositionMs)
            assertEquals(82, converted.partId)
            assertEquals(original.sessionId, converted.sessionId)
            assertFalse(converted.qualitySelectionExplicit)
            for (url in listOf(converted.url.toHttpUrl(), decisions.single().requestUrl!!)) {
                assertEquals("854x480", url.queryParameter("videoResolution"))
                assertEquals("1500", url.queryParameter("maxVideoBitrate"))
                assertEquals("0", url.queryParameter("directPlay"))
                assertEquals("0", url.queryParameter("directStream"))
                assertEquals("1", url.queryParameter("mediaIndex"))
                assertEquals(42.0, url.queryParameter("offset")!!.toDouble(), 0.001)
            }
        }
    }

    @Test fun requestedHeightUsesSelectedMediaVersionAndKeepsPlaybackIdentity() = runBlocking {
        MockWebServer().use { pms ->
            val decisions = CopyOnWriteArrayList<RecordedRequest>()
            val rejectConversion = AtomicBoolean(false)
            pms.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.requestUrl!!.encodedPath) {
                        "/plex/library/metadata/7" -> MockResponse().setBody(metadata)
                        "/plex/video/:/transcode/universal/decision" -> {
                            decisions.add(request)
                            if (rejectConversion.get()) MockResponse().setBody(
                                """{"MediaContainer":{"generalDecisionCode":4000,"transcodeDecisionCode":4000,"generalDecisionText":"Conversion disabled"}}""")
                            else MockResponse().setBody(
                                """{"MediaContainer":{"generalDecisionCode":1001,"transcodeDecisionCode":1001}}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            pms.start()
            val server = pms.url("/plex").toString()
            val token = "fixture-resolution-token"
            val client = PlexPlayerServer(server, token, "fixture-client")
            val original = PlexClient(server, token, "fixture-client").playback(
                MediaItem(7, 3, "Fixture", "movie"), selectedPartId = 82)
            var current = original.copy(qualitySelectionExplicit = true)
            val conversions = mutableSetOf<String>()
            for ((height, width) in listOf(1080 to 1920, 720 to 1280, 480 to 854)) {
                current = client.convertPlayback(current, height, 90_500, 2, if (current.isServerConversion) null else 3)
                val start = client.playbackUrl(current).toHttpUrl()
                val decisionRequest = decisions.last()
                assertEquals("GET", decisionRequest.method)
                assertEquals(token, decisionRequest.getHeader("X-Plex-Token"))
                assertEquals("/plex/video/:/transcode/universal/start.mkv", start.encodedPath)
                val expected = mapOf("path" to "/library/metadata/7", "mediaIndex" to "1", "partIndex" to "0",
                    "directPlay" to "0", "directStream" to "0", "videoResolution" to "${width}x$height",
                    "audioStreamID" to "902", "subtitleStreamID" to "903")
                for (url in listOf(start, decisionRequest.requestUrl!!)) {
                    expected.forEach { (key, value) -> assertEquals(key, value, url.queryParameter(key)) }
                    assertTrue("Positive video bitrate", url.queryParameter("maxVideoBitrate")!!.toInt() > 0)
                }
                assertEquals(90.5, start.queryParameter("offset")!!.toDouble(), 0.001)
                assertTrue(conversions.add(requireNotNull(start.queryParameter("session"))))
                assertEquals(start.queryParameter("session"), decisionRequest.requestUrl!!.queryParameter("session"))
                assertEquals(token, start.queryParameter("X-Plex-Token"))
                assertFalse(current.toJson().contains(token))
                assertTrue(current.isServerConversion)
                assertEquals(height, current.conversionHeight)
                assertTrue(current.qualitySelectionExplicit)
                assertEquals(original.sessionId, current.sessionId)
                assertEquals(82, current.partId)
                assertEquals(90_500L, current.resumeMs)
            }

            rejectConversion.set(true)
            assertTrue("PMS refusal must not replace the current stream",
                runCatching { client.convertPlayback(current, 720, 91_000, 2) }.isFailure)
            val restored = client.convertPlayback(current, null, 95_000, 2)
            assertFalse(restored.isServerConversion)
            assertTrue(restored.qualitySelectionExplicit)
            assertEquals(original.url, restored.url)
            assertEquals(original.sessionId, restored.sessionId)
            assertEquals(95_000L, restored.resumeMs)
            assertEquals(2, restored.selectedAudioStreamIndex)
        }
    }

    @Test fun suspendedPlaybackRefreshesTransportWithoutChangingSourceOrUserChoices() = runBlocking {
        MockWebServer().use { pms ->
            val decisions = CopyOnWriteArrayList<RecordedRequest>()
            pms.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                    "/plex/library/metadata/7" -> MockResponse().setBody(metadata)
                    "/plex/video/:/transcode/universal/decision" -> {
                        decisions.add(request)
                        MockResponse().setBody("""{"MediaContainer":{"generalDecisionCode":1001,"transcodeDecisionCode":1001}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            pms.start()
            val origin = pms.url("/plex").toString()
            val client = PlexPlayerServer(origin, "fixture-wake-token", "fixture-client")
            val original = PlexClient(origin, "fixture-wake-token", "fixture-client")
                .playback(MediaItem(7, 3, "Fixture", "movie"), selectedPartId = 82)
                .copy(qualitySelectionExplicit = true)
            val suspended = client.convertPlayback(original, 480, 42_000, 2, 3)
            val resumed = client.resumePlayback(suspended, 93_250, 2)
            val oldUrl = suspended.url.toHttpUrl()
            val newUrl = resumed.url.toHttpUrl()
            assertEquals(original.sessionId, resumed.sessionId)
            assertEquals(original.itemId, resumed.itemId)
            assertEquals(original.libraryId, resumed.libraryId)
            assertEquals(82, resumed.partId)
            assertEquals(original.viewItemId, resumed.viewItemId)
            assertEquals(480, resumed.conversionHeight)
            assertTrue(resumed.qualitySelectionExplicit)
            assertEquals(2, resumed.selectedAudioStreamIndex)
            assertEquals(93_250L, resumed.resumeMs)
            assertEquals(93_250L, resumed.streamStartPositionMs)
            assertNotEquals(oldUrl.queryParameter("transcodeSessionId"), newUrl.queryParameter("transcodeSessionId"))
            assertEquals(2, decisions.size)
            for (url in listOf(newUrl, decisions.last().requestUrl!!)) {
                assertEquals("1", url.queryParameter("mediaIndex"))
                assertEquals("902", url.queryParameter("audioStreamID"))
                assertEquals("903", url.queryParameter("subtitleStreamID"))
                assertEquals("854x480", url.queryParameter("videoResolution"))
                assertEquals(93.25, url.queryParameter("offset")!!.toDouble(), 0.001)
                assertEquals(original.sessionId, url.queryParameter("X-Plex-Session-Identifier"))
            }
            assertFalse(resumed.toJson().contains("fixture-wake-token"))

            val direct = client.resumePlayback(original, 95_500, 2)
            assertEquals(original.url, direct.url)
            assertEquals(original.sessionId, direct.sessionId)
            assertEquals(82, direct.partId)
            assertEquals(95_500L, direct.resumeMs)
            assertEquals(2, direct.selectedAudioStreamIndex)
            assertTrue(direct.qualitySelectionExplicit)
            assertFalse(direct.isServerConversion)
            assertEquals("Direct wake must not request a conversion", 2, decisions.size)
        }
    }

    @Test fun suspendedPlaybackDoesNotAcceptDeniedPlexConversionAuthority() = runBlocking {
        MockWebServer().use { pms ->
            val decisionStatus = AtomicInteger(200)
            val decisions = CopyOnWriteArrayList<RecordedRequest>()
            pms.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                    "/plex/library/metadata/7" -> MockResponse().setBody(metadata)
                    "/plex/video/:/transcode/universal/decision" -> {
                        decisions.add(request)
                        MockResponse().setResponseCode(decisionStatus.get()).setBody(
                            """{"MediaContainer":{"generalDecisionCode":1001,"transcodeDecisionCode":1001}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            pms.start()
            val origin = pms.url("/plex").toString()
            val client = PlexPlayerServer(origin, "fixture-wake-token", "fixture-client")
            val original = PlexClient(origin, "fixture-wake-token", "fixture-client")
                .playback(MediaItem(7, 3, "Fixture", "movie"), selectedPartId = 82)
            val suspended = client.convertPlayback(original, 480, 42_000, 2, 3)
            for (status in listOf(401, 403)) {
                decisionStatus.set(status)
                val before = decisions.size
                val failure = runCatching { client.resumePlayback(suspended, 93_250, 2) }.exceptionOrNull()
                assertTrue("Denied authority must reach the caller", failure is ApiException)
                assertEquals(status, (failure as ApiException).status)
                assertEquals("The client must not loop a denied decision", before + 1, decisions.size)
                assertEquals(42_000L, suspended.resumeMs)
            }
        }
    }

    private val metadata = """{"MediaContainer":{"Metadata":[{
        "ratingKey":"7","librarySectionID":"3","type":"movie","title":"Fixture","duration":180000,
        "Media":[{"container":"mp4","Part":[{"id":81,"key":"/library/parts/81/first.mp4"}]},
          {"container":"mkv","Part":[{"id":82,"key":"/library/parts/82/second.mkv","Stream":[
            {"streamType":2,"index":1,"id":901,"codec":"aac","selected":1},
            {"streamType":2,"index":2,"id":902,"codec":"aac"},
            {"streamType":3,"index":3,"id":903,"codec":"srt"}
          ]}]}]
    }]}}"""
}
