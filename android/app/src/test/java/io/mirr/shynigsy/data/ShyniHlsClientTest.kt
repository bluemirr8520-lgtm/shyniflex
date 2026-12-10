package io.mirr.shynigsy.data

import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ShyniHlsClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ShyniClient
    private val item = MediaItem(23, 8, "회차", "episode", durationMs = 120_000, viewItemId = 501, resumeMs = 42_000)
    private val created = AtomicInteger()
    private var hlsStatus = 200
    private var mode = "video"
    private var responseEdit: (JSONObject) -> JSONObject = { it }
    private var createBarrier: CountDownLatch? = null
    private var createEntered: CountDownLatch? = null
    private fun id(number: Int) = number.toString(16).padStart(32, '0')
    private fun json(value: String) = MockResponse().setBody(value).setHeader("Content-Type", "application/json")

    @Before fun setup() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when {
                    path == "/playback/decision" -> json("""{"selected":{"part_id":90,"duration_ms":120000},"library_view_id":8,"view_item_id":501,"playback_context_token":"context","decision":"video_transcode","transcode":{"mode":"$mode","max_height":480,"audio_stream_index":2}}""")
                    path == "/playback/transcode-ticket/90" -> json("""{"ticket":"conversion &? ticket"}""")
                    path == "/stream-ticket/90" -> json("""{"ticket":"original-ticket","library_view_id":8,"view_item_id":501,"part_id":90}""")
                    path == "/subtitles/90" -> json("""[{"id":4,"source":"embedded","format":"ass","stream_index":3,"playable":true}]""")
                    path == "/playback/progress" -> json("{}")
                    path == "/transcode/90/hls" -> {
                        val number = created.incrementAndGet()
                        createEntered?.countDown()
                        createBarrier?.await(8, TimeUnit.SECONDS)
                        if (hlsStatus != 200) json("""{"detail":"fixture failure"}""").setResponseCode(hlsStatus)
                        else json(responseEdit(JSONObject().put("session_id", id(number))
                            .put("playlist", "/transcode/hls/${id(number)}/index.m3u8")
                            .put("start_ms", request.requestUrl!!.queryParameter("start_ms")!!.toLong())
                            .put("segment_format", "mpegts")).toString())
                    }
                    path.startsWith("/transcode/hls/") && request.method == "DELETE" -> MockResponse().setResponseCode(204)
                    path.startsWith("/transcode/hls/") && request.method == "GET" -> MockResponse().setBody("#EXTM3U\n#EXT-X-ENDLIST\n")
                    else -> json("""{"detail":"unexpected fixture route"}""").setResponseCode(404)
                }
            }
        }
        server.start()
        client = ShyniClient(server.url("/").toString(), "account-token")
    }
    @After fun finish() { createBarrier?.countDown(); server.shutdown() }
    private fun original() = PlaybackSpec("회차", server.url("/stream/90?ticket=old").toString(),
        itemId = 23, libraryId = 8, partId = 90, sessionId = "old-player-session", progressToken = "context",
        viewItemId = 501, durationMs = 120_000, selectedAudioStreamIndex = 2, sourceItem = item)
    private fun take() = server.takeRequest(8, TimeUnit.SECONDS) ?: throw AssertionError("Expected request")
    private fun drain() = List(server.requestCount) { take() }

    @Test fun manual480UsesRealHlsRequestAndOriginalSubtitleTicket() = runBlocking {
        val result = client.convertPlayback(original(), 480, 42_000)
        assertTrue(result.isHlsConversion)
        assertEquals(id(1), result.hlsSessionId)
        assertEquals(480, result.conversionHeight)
        assertEquals(42_000L, result.streamStartPositionMs)
        assertEquals(42_000L, result.resumeMs)
        assertEquals("external", result.subtitles.single().source)
        assertEquals("original-ticket", result.subtitles.single().url.toHttpUrl().queryParameter("ticket"))
        val create = drain().single { it.requestUrl!!.encodedPath == "/transcode/90/hls" }
        assertEquals("POST", create.method)
        val query = create.requestUrl!!
        assertEquals("480", query.queryParameter("max_height"))
        assertEquals("video", query.queryParameter("mode"))
        assertEquals("42000", query.queryParameter("start_ms"))
        assertEquals("2", query.queryParameter("audio_stream_index"))
        assertEquals(result.sessionId, query.queryParameter("client_session_id"))
        assertEquals("conversion &? ticket", query.queryParameter("ticket"))
        assertNull(create.getHeader("Authorization"))
        assertNull(query.queryParameter("subtitle_id"))
        assertTrue(result.headers.isEmpty())
    }

    @Test fun automaticVideoAudioRemuxUseDecisionUuidAndSavedSourcePosition() = runBlocking {
        for (delivery in listOf("video", "audio", "remux")) {
            mode = delivery
            val result = client.playback(item, deferSubtitles = true)
            val sent = List(4) { take() }
            val decision = sent.single { it.requestUrl!!.encodedPath == "/playback/decision" }
            val create = sent.single { it.requestUrl!!.encodedPath == "/transcode/90/hls" }
            assertEquals(result.sessionId, JSONObject(decision.body.readUtf8()).getString("client_session_id"))
            assertEquals(result.sessionId, create.requestUrl!!.queryParameter("client_session_id"))
            assertEquals(delivery, result.hlsMode)
            assertEquals(42_000L, result.streamStartPositionMs)
            assertTrue(result.isServerConversion)
        }
    }

    @Test fun seekKeepsReportingUuidAndRenewRotatesItWithoutLosingModeOrAudio() = runBlocking {
        mode = "audio"
        val initial = client.playback(item, deferSubtitles = true)
        repeat(4) { take() }
        val seek = client.seekHlsPlayback(initial, 60_000, 4)
        assertEquals(initial.sessionId, seek.sessionId)
        assertNotEquals(initial.hlsSessionId, seek.hlsSessionId)
        assertEquals("audio", seek.hlsMode)
        assertEquals(60_000L, seek.streamStartPositionMs)
        assertEquals(4, seek.selectedAudioStreamIndex)
        repeat(4) { take() }
        val renewed = client.renewPlayback(seek, 70_000)
        assertNotEquals(seek.sessionId, renewed.sessionId)
        assertEquals("audio", renewed.hlsMode)
        assertEquals(70_000L, renewed.streamStartPositionMs)
    }

    @Test fun wakingExpiredHlsCreatesOneFreshContextAndLeaseAtTheSavedSourcePosition() = runBlocking {
        val old = original().copy(url = server.url("/transcode/hls/${id(99)}/index.m3u8?ticket=expired").toString(),
            hlsSessionId = id(99), hlsMode = "audio", hlsSegmentFormat = "mpegts", progressToken = "expired-context",
            streamStartPositionMs = 10000, selectedSubtitleId = 4)
        val resumed = client.resumePlayback(PlaybackSpec.fromJson(old.toJson()), 65000, 5)
        assertTrue(resumed.isHlsConversion); assertEquals("audio", resumed.hlsMode)
        assertNotEquals(old.hlsSessionId, resumed.hlsSessionId); assertNotEquals(old.sessionId, resumed.sessionId)
        assertEquals("context", resumed.progressToken); assertEquals(65000L, resumed.streamStartPositionMs)
        assertEquals(5, resumed.selectedAudioStreamIndex); assertEquals(4, resumed.selectedSubtitleId)
        val requests = drain()
        assertEquals("/playback/decision", requests.first().requestUrl!!.encodedPath)
        val decision = JSONObject(requests.first().body.readUtf8())
        assertEquals(90, decision.getInt("part_id")); assertEquals(resumed.sessionId, decision.getString("client_session_id"))
        assertFalse(decision.has("playback_context_token"))
        val create = requests.single { it.requestUrl!!.encodedPath == "/transcode/90/hls" }.requestUrl!!
        assertEquals("audio", create.queryParameter("mode")); assertEquals("65000", create.queryParameter("start_ms"))
        assertEquals("5", create.queryParameter("audio_stream_index")); assertEquals(resumed.sessionId, create.queryParameter("client_session_id"))
        assertEquals(1, created.get())
        assertTrue(requests.none { it.requestUrl!!.queryParameter("playback_context_token") == "expired-context" })
    }

    @Test fun onlyUnsupported404FallsBackAndPolicyOrServerFailuresRemainErrors() = runBlocking {
        hlsStatus = 404
        assertFalse(client.convertPlayback(original(), 480, 0).isHlsConversion)
        for (status in listOf(401, 403, 500)) {
            hlsStatus = status
            val error = runCatching { client.convertPlayback(original(), 480, 0) }.exceptionOrNull()
            assertTrue(error is ApiException)
            assertEquals(status, (error as ApiException).status)
        }
        assertEquals(4, created.get())
    }

    @Test fun exactSessionTouchAndCloseUseOnlyScopedTicket() = runBlocking {
        val initial = client.convertPlayback(original(), 480, 0)
        repeat(4) { take() }
        client.touchHlsPlayback(initial)
        client.closeHlsPlayback(initial)
        val requests = listOf(take(), take())
        assertEquals(listOf("GET", "DELETE"), requests.map { it.method })
        assertEquals(listOf("/transcode/hls/${id(1)}/index.m3u8", "/transcode/hls/${id(1)}"), requests.map { it.requestUrl!!.encodedPath })
        requests.forEach { assertNull(it.getHeader("Authorization")); assertEquals("conversion &? ticket", it.requestUrl!!.queryParameter("ticket")) }
    }

    @Test fun deferredHlsSubtitlesStillUseOriginalClockAndTicket() = runBlocking {
        val initial = client.playback(item, deferSubtitles = true)
        repeat(4) { take() }
        val subtitle = client.playbackSubtitles(initial).single()
        assertEquals("external", subtitle.source)
        assertNull(subtitle.streamIndex)
        assertEquals("original-ticket", subtitle.url.toHttpUrl().queryParameter("ticket"))
        assertEquals("/stream-ticket/90", take().requestUrl!!.encodedPath)
        assertEquals("/subtitles/90", take().requestUrl!!.encodedPath)
    }

    @Test fun unsafePlaylistAndWrongStartCleanOnlyReturnedId() = runBlocking {
        for (mutate in listOf<(JSONObject) -> JSONObject>(
            { it.put("playlist", "https://foreign.invalid/steal") }, { it.put("start_ms", 1) })) {
            responseEdit = mutate
            assertTrue(runCatching { client.convertPlayback(original(), 480, 0) }.exceptionOrNull() is ApiException)
            repeat(4) { take() }
            val cleanup = take()
            assertEquals("DELETE", cleanup.method)
            assertEquals("/transcode/hls/${id(created.get())}", cleanup.requestUrl!!.encodedPath)
            assertNull(cleanup.getHeader("Authorization"))
        }
    }

    @Test fun cancelledCreateReturnsImmediatelyThenCleansLateResponse() = runBlocking {
        createBarrier = CountDownLatch(1); createEntered = CountDownLatch(1)
        var published = false
        val job = launch(Dispatchers.Default) { client.convertPlayback(original(), 480, 0); published = true }
        assertTrue(withContext(Dispatchers.IO) { createEntered!!.await(5, TimeUnit.SECONDS) })
        withTimeout(1_000) { job.cancelAndJoin() }
        assertFalse(published)
        createBarrier!!.countDown()
        repeat(4) { withContext(Dispatchers.IO) { take() } }
        val cleanup = withContext(Dispatchers.IO) { take() }
        assertEquals("DELETE", cleanup.method)
        assertEquals("/transcode/hls/${id(1)}", cleanup.requestUrl!!.encodedPath)
    }

    @Test fun changedAccountAfterCreateDoesNotPublishAndUsesOldScopedTicketForCleanup() = runBlocking {
        createBarrier = CountDownLatch(1); createEntered = CountDownLatch(1)
        val result = async(Dispatchers.Default) { runCatching { client.convertPlayback(original(), 480, 0) } }
        assertTrue(withContext(Dispatchers.IO) { createEntered!!.await(5, TimeUnit.SECONDS) })
        client.token = "another-account"
        createBarrier!!.countDown()
        assertEquals(401, (result.await().exceptionOrNull() as ApiException).status)
        repeat(4) { take() }
        assertEquals("DELETE", take().method)
    }

    @Test fun cancelledSeekCannotLetANewerSamePlayerPostOvertakeItsCleanup() = runBlocking {
        val initial = client.convertPlayback(original(), 480, 0)
        repeat(4) { take() }
        createBarrier = CountDownLatch(1); createEntered = CountDownLatch(1)
        val old = launch(Dispatchers.Default) { client.seekHlsPlayback(initial, 20_000) }
        assertTrue(withContext(Dispatchers.IO) { createEntered!!.await(5, TimeUnit.SECONDS) })
        withTimeout(1_000) { old.cancelAndJoin() }
        // Recreation constructs another client while the previous POST is still
        // running. Both screens must share one server/account/player gate.
        val recreatedClient = ShyniClient(server.url("/").toString(), "account-token")
        val next = async(Dispatchers.Default) { recreatedClient.seekHlsPlayback(initial, 30_000) }
        // Both requests use exactly the same dashboard UUID, so their POSTs
        // must stay serialized even after the first screen request is canceled.
        repeat(4) { withContext(Dispatchers.IO) { take() } }
        repeat(3) { withContext(Dispatchers.IO) { take() } }
        assertEquals(2, created.get())
        createBarrier!!.countDown()
        val result = withTimeout(5_000) { next.await() }
        assertEquals(initial.sessionId, result.sessionId)
        assertEquals(30_000L, result.streamStartPositionMs)
        val cleanup = take()
        assertEquals("DELETE", cleanup.method)
        assertEquals("/transcode/hls/${id(2)}", cleanup.requestUrl!!.encodedPath)
        assertEquals("/transcode/90/hls", take().requestUrl!!.encodedPath)
    }

    @Test fun originalSelectionRemovesHlsStateAndDoesNotStartAnotherEncoder() = runBlocking {
        val converted = client.convertPlayback(original(), 480, 20_000)
        val direct = client.convertPlayback(converted, null, 25_000)
        assertFalse(direct.isHlsConversion)
        assertFalse(direct.isServerConversion)
        assertNull(direct.hlsSessionId)
        assertNull(direct.hlsMode)
        assertEquals("/stream/90", direct.url.toHttpUrl().encodedPath)
        assertEquals(0L, direct.streamStartPositionMs)
        assertEquals(25_000L, direct.resumeMs)
        assertEquals(1, created.get())
    }
}
