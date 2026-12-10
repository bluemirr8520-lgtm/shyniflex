package io.mirr.shynigsy.data

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ShyniResumePlaybackTest {
    private fun json(body: String, status: Int = 200) = MockResponse().setResponseCode(status).setBody(body)

    private inner class Fixture : AutoCloseable {
        val server = MockWebServer()
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        lateinit var client: ShyniClient
        var decisionStatus = 200
        var selectedPart = 90
        var selectedLibrary = 8
        var selectedView = 501
        var onDecision: () -> Unit = {}
        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    val url = request.requestUrl!!
                    return when (url.encodedPath) {
                        "/spoiler/client/unlock" -> json("""{"token":"spc_resume_fixture","expires_in":1800}""")
                        "/playback/decision" -> {
                            onDecision()
                            if (decisionStatus != 200) json("""{"detail":"fixture permission denied"}""", decisionStatus)
                            else json("""{"selected":{"part_id":$selectedPart,"duration_ms":120000,"audio_codec":"aac"},"library_view_id":$selectedLibrary,"view_item_id":$selectedView,"playback_context_token":"fresh-context","decision":"direct_play"}""")
                        }
                        "/stream-ticket/90", "/playback/transcode-ticket/90", "/subtitles/90" -> {
                            if (url.queryParameter("playback_context_token") != "fresh-context")
                                json("""{"detail":"fixture expired playback context"}""", 403)
                            else if (url.encodedPath == "/subtitles/90")
                                json("""[{"id":4,"source":"embedded","format":"srt","stream_index":3,"lang_code":"ko","playable":true}]""")
                            else json("""{"ticket":"fresh-ticket","part_id":90,"library_view_id":8,"view_item_id":501}""")
                        }
                        // The shared regression also covers servers without the optional HLS endpoint.
                        "/transcode/90/hls" -> json("{}", 404)
                        else -> json("{}", 404)
                    }
                }
            }
            server.start()
            client = ShyniClient(server.url("/").toString(), "account-token", deviceId = "resume-fixture")
        }
        fun source(privateItem: Boolean = false) = PlaybackSpec("fixture", server.url("/stream/90?ticket=expired").toString(),
            itemId = 23, libraryId = 8, partId = 90, viewItemId = 501, sessionId = "old-session",
            progressToken = "expired-context", durationMs = 120000, requestedPartId = 90,
            selectedAudioStreamIndex = 2, selectedAudioLanguage = "ko", selectedAudioCodec = "aac", selectedSubtitleId = 4,
            qualitySelectionExplicit = true,
            sourceItem = MediaItem(23, 8, "fixture", "movie", viewItemId = 501, isSpoiler = privateItem, durationMs = 120000))
        override fun close() { client.clearSpoilerGrant(); server.shutdown() }
    }

    @Test fun restoredDirectPlaybackGetsFreshContextBeforeAnyTicketAndPreservesSelection() = runBlocking {
        Fixture().use { fixture ->
            val old = PlaybackSpec.fromJson(fixture.source().toJson())
            val resumed = fixture.client.resumePlayback(old, 42000, 5)
            val requests = fixture.requests.toList()
            assertEquals("/playback/decision", requests.first().requestUrl!!.encodedPath)
            val decision = JSONObject(requests.first().body.readUtf8())
            assertEquals(90, decision.getInt("part_id")); assertEquals(8, decision.getInt("library_view_id"))
            assertEquals(501, decision.getInt("view_item_id")); assertFalse(decision.has("playback_context_token"))
            assertEquals("fresh-context", resumed.progressToken); assertNotEquals(old.sessionId, resumed.sessionId)
            assertEquals(resumed.sessionId, decision.getString("client_session_id"))
            assertEquals(90, resumed.partId); assertEquals(23, resumed.itemId); assertEquals(501, resumed.viewItemId)
            assertEquals(42000L, resumed.resumeMs); assertEquals(42000L, resumed.sourceItem!!.resumeMs)
            assertEquals(5, resumed.selectedAudioStreamIndex); assertEquals("ko", resumed.selectedAudioLanguage)
            assertEquals(4, resumed.selectedSubtitleId); assertEquals(90, resumed.requestedPartId)
            assertTrue(resumed.qualitySelectionExplicit); assertFalse(resumed.isServerConversion)
            assertEquals("fresh-ticket", resumed.url.toHttpUrl().queryParameter("ticket"))
            assertEquals(4, resumed.subtitles.single().id)
            assertEquals("fresh-ticket", resumed.subtitles.single().url.toHttpUrl().queryParameter("ticket"))
            assertTrue(requests.none { it.requestUrl!!.queryParameter("playback_context_token") == "expired-context" })
        }
    }

    @Test fun wakeRetainsVideoAudioRemuxAndMusicDeliveryInsteadOfDecisionDefault() = runBlocking {
        for (mode in listOf("video", "audio", "remux", "music")) Fixture().use { fixture ->
            val path = if (mode == "music") "/transcode/music/90" else "/transcode/90"
            val old = fixture.source().copy(url = fixture.server.url("$path?ticket=expired&mode=$mode&max_height=720&bitrate_kbps=256").toString(),
                conversionHeight = 720.takeIf { mode == "video" }, streamStartPositionMs = 10000)
            val resumed = fixture.client.resumePlayback(old, 42000, 5)
            val url = resumed.url.toHttpUrl()
            assertEquals(path, url.encodedPath); assertEquals(mode, url.queryParameter("mode"))
            assertEquals("42000", url.queryParameter("start_ms")); assertEquals("5", url.queryParameter("audio_stream_index"))
            // This client's progressive URLs use ticket authorization; the decision owns the reporting UUID.
            val decision = JSONObject(fixture.requests.first().body.readUtf8())
            assertEquals(resumed.sessionId, decision.getString("client_session_id"))
            assertNotEquals(old.sessionId, resumed.sessionId)
            assertEquals(42000L, resumed.streamStartPositionMs); assertEquals(4, resumed.selectedSubtitleId)
            assertEquals(720.takeIf { mode == "video" }, resumed.conversionHeight)
            if (mode == "music") assertEquals("256", url.queryParameter("bitrate_kbps"))
            assertEquals("fresh-context", resumed.progressToken)
        }
    }

    @Test fun changedDecisionFileOrViewCannotAcquireAReplacementTicket() = runBlocking {
        for (field in listOf("part", "library", "view")) Fixture().use { fixture ->
            when (field) { "part" -> fixture.selectedPart = 91; "library" -> fixture.selectedLibrary = 9; else -> fixture.selectedView = 502 }
            val error = runCatching { fixture.client.resumePlayback(fixture.source(), 42000) }.exceptionOrNull()
            assertEquals(403, (error as ApiException).status)
            assertEquals(listOf("/playback/decision"), fixture.requests.map { it.requestUrl!!.encodedPath })
        }
    }

    @Test fun forbiddenFreshDecisionNeverFallsBackToOldTicketOrTokenlessPlayback() = runBlocking {
        Fixture().use { fixture ->
            fixture.decisionStatus = 403
            val old = fixture.source().let { it.copy(sourceItem = it.sourceItem!!.copy(type = "episode")) }
            val error = runCatching { fixture.client.resumePlayback(old, 42000) }.exceptionOrNull()
            assertEquals(403, (error as ApiException).status)
            assertEquals(listOf("/playback/decision"), fixture.requests.map { it.requestUrl!!.encodedPath })
        }
    }

    @Test fun changedAccountWhileAuthorizingCannotAcquireTransport() = runBlocking {
        Fixture().use { fixture ->
            fixture.onDecision = { fixture.client.token = "replacement-account" }
            val error = runCatching { fixture.client.resumePlayback(fixture.source(), 42000) }.exceptionOrNull()
            assertEquals(401, (error as ApiException).status)
            assertEquals(listOf("/playback/decision"), fixture.requests.map { it.requestUrl!!.encodedPath })
        }
    }

    @Test fun transientDecisionFailureLeavesNoTransportAndAUserRetryReauthorizesTheSavedPosition() = runBlocking {
        Fixture().use { fixture ->
            val old = fixture.source()
            fixture.decisionStatus = 503
            val error = runCatching { fixture.client.resumePlayback(old, 42000) }.exceptionOrNull()
            assertEquals(503, (error as ApiException).status)
            assertEquals(listOf("/playback/decision"), fixture.requests.map { it.requestUrl!!.encodedPath })
            fixture.decisionStatus = 200
            val resumed = fixture.client.resumePlayback(old, 42000)
            assertEquals(42000L, resumed.resumeMs); assertEquals("fresh-context", resumed.progressToken)
            assertEquals(2, fixture.requests.count { it.requestUrl!!.encodedPath == "/playback/decision" })
        }
    }

    @Test fun wakeRequiresTheCurrentPrivateGrantAndNeverUnlocksAutomatically() = runBlocking {
        Fixture().use { fixture ->
            val old = fixture.source(privateItem = true)
            val locked = runCatching { fixture.client.resumePlayback(old, 42000) }.exceptionOrNull()
            assertEquals(403, (locked as ApiException).status); assertTrue(fixture.requests.isEmpty())
            fixture.client.unlockSpoiler("1234")
            fixture.requests.clear()
            val resumed = fixture.client.resumePlayback(old, 42000)
            assertEquals(42000L, resumed.resumeMs); assertTrue(resumed.sourceItem!!.isSpoiler)
            assertTrue(fixture.requests.all { it.getHeader("X-Shyni-Spoiler") == "spc_resume_fixture" })
            assertTrue(fixture.requests.none { it.requestUrl!!.encodedPath == "/spoiler/client/unlock" })
            fixture.requests.clear()
            fixture.onDecision = { fixture.client.clearSpoilerGrant() }
            val revoked = runCatching { fixture.client.resumePlayback(old, 42000) }.exceptionOrNull()
            assertEquals(403, (revoked as ApiException).status)
            assertEquals(listOf("/playback/decision"), fixture.requests.map { it.requestUrl!!.encodedPath })
            assertEquals("spc_resume_fixture", fixture.requests.single().getHeader("X-Shyni-Spoiler"))
        }
    }

    @Test fun invalidRestoredSourceIsRejectedBeforeAnyRequest() = runBlocking {
        Fixture().use { fixture ->
            val old = fixture.source()
            for (invalid in listOf(old.copy(sourceItem = null), old.copy(sourceItem = old.sourceItem!!.copy(id = 24)),
                old.copy(url = "https://other.example/stream/90?ticket=expired"),
                old.copy(url = fixture.server.url("/stream/91?ticket=expired").toString()))) {
                val error = runCatching { fixture.client.resumePlayback(invalid, 42000) }.exceptionOrNull()
                assertEquals(403, (error as ApiException).status)
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }
}
