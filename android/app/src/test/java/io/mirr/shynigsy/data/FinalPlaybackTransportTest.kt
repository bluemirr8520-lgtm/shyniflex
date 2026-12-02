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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FinalPlaybackTransportTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ShyniClient
    private val item = MediaItem(23, 8, "회차", "episode", durationMs = 120_000, viewItemId = 501, resumeMs = 65_000)
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val created = AtomicInteger()
    private var createBarrier: CountDownLatch? = null
    private val createEntered = CountDownLatch(1)
    private val deleted = CountDownLatch(1)
    private var hlsStatus = 200
    private var rejectSubtitleReads = false
    private fun json(value: String) = MockResponse().setBody(value).setHeader("Content-Type", "application/json")

    @Before fun setup() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return when (val path = request.requestUrl!!.encodedPath) {
                    "/spoiler/client/unlock" -> json("""{"token":"spc_fixture-grant","expires_in":1800}""")
                    "/playback/decision" -> json("""{"selected":{"part_id":90,"duration_ms":120000},"library_view_id":8,"view_item_id":501,"playback_context_token":"context","decision":"video_transcode","selected_audio_stream_index":2,"transcode":{"mode":"video","max_height":1080,"audio_stream_index":2}}""")
                    "/playback/transcode-ticket/90" -> json("""{"ticket":"transcode-ticket","library_view_id":8,"view_item_id":501,"part_id":90}""")
                    "/stream-ticket/90" -> if (rejectSubtitleReads) MockResponse().setResponseCode(503)
                        else json("""{"ticket":"original-ticket","library_view_id":8,"view_item_id":501,"part_id":90}""")
                    "/subtitles/90" -> if (rejectSubtitleReads) MockResponse().setResponseCode(503)
                        else json("""[{"id":4,"source":"embedded","format":"ass","stream_index":3,"playable":true}]""")
                    "/playback/progress" -> json("""{"23":{"position_ms":65000,"duration_ms":120000}}""")
                    "/transcode/90/hls" -> {
                        val id = created.incrementAndGet().toString(16).padStart(32, '0')
                        createEntered.countDown()
                        createBarrier?.await(8, TimeUnit.SECONDS)
                        if (hlsStatus != 200) MockResponse().setResponseCode(hlsStatus)
                        else json(JSONObject().put("session_id", id).put("playlist", "/transcode/hls/$id/index.m3u8")
                            .put("start_ms", request.requestUrl!!.queryParameter("start_ms")!!.toLong())
                            .put("segment_format", "mpegts").toString())
                    }
                    else -> if (path.startsWith("/transcode/hls/") && request.method == "DELETE") {
                        deleted.countDown(); MockResponse().setResponseCode(204)
                    } else MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        client = ShyniClient(server.url("/").toString(), "account")
    }

    @After fun close() { createBarrier?.countDown(); server.shutdown() }
    private suspend fun pending() = client.playback(item, deferSubtitles = true, deferHlsTransport = true)
    private fun creates() = requests.filter { it.requestUrl!!.encodedPath == "/transcode/90/hls" }
    private fun subtitleReads() = requests.filter { it.requestUrl!!.encodedPath in setOf("/stream-ticket/90", "/subtitles/90") }

    @Test fun restartUsesOnlyTheFinalZeroPositionAndCannotLaunchAnUnpreparedTransport() = runBlocking {
        val pending = pending()
        assertEquals(65_000L, pending.resumeMs)
        assertEquals(0, created.get())
        assertTrue(runCatching { pending.toJson() }.exceptionOrNull() is IllegalStateException)
        val ready = client.preparePlaybackTransport(pending.copy(resumeMs = 0))
        assertEquals(1, created.get())
        assertEquals("0", creates().single().requestUrl!!.queryParameter("start_ms"))
        assertEquals(0L, ready.streamStartPositionMs)
        assertNull(ready.pendingHlsTransport)
        assertTrue(PlaybackSpec.fromJson(ready.toJson()).isHlsConversion)
        assertSame(ready, client.preparePlaybackTransport(ready))
        assertEquals(1, created.get())
    }

    @Test fun cellularChooses480BeforeTheOnlyEncoderAndDoesNotWaitForSubtitleReads() = runBlocking {
        rejectSubtitleReads = true
        val selected = pending().copy(resumeMs = 0)
        val quality = applyPlaybackNetworkQuality(selected, PlaybackNetwork.CELLULAR) { source, height, position ->
            client.convertPlayback(source, height, position)
        }
        val ready = client.preparePlaybackTransport(quality)
        assertEquals(1, created.get())
        val request = creates().single().requestUrl!!
        assertEquals("480", request.queryParameter("max_height"))
        assertEquals("0", request.queryParameter("start_ms"))
        assertEquals(ready.sessionId, request.queryParameter("client_session_id"))
        assertTrue(ready.subtitlesPending)
        assertTrue(subtitleReads().isEmpty())
        rejectSubtitleReads = false
        val subtitle = client.playbackSubtitles(ready).single()
        assertEquals("external", subtitle.source)
        assertNull(subtitle.streamIndex)
        assertEquals("original-ticket", subtitle.url.toHttpUrl().queryParameter("ticket"))
        assertEquals(2, subtitleReads().size)
    }

    @Test fun explicitOriginalWinsWithoutStartingAnUnusedEncoder() = runBlocking {
        val selected = pending()
        val previous = selected.copy(qualitySelectionExplicit = true, conversionHeight = null)
        val quality = applyPlaybackNetworkQuality(selected, PlaybackNetwork.CELLULAR, previous) { source, height, position ->
            client.convertPlayback(source, height, position)
        }
        val ready = client.preparePlaybackTransport(quality)
        assertFalse(ready.isServerConversion)
        assertNull(ready.pendingHlsTransport)
        assertEquals("/stream/90", ready.url.toHttpUrl().encodedPath)
        assertEquals(65_000L, ready.resumeMs)
        assertEquals(0, created.get())
    }

    @Test fun unsupportedServerKeepsFinalProgressiveOffsetWithoutRetryingHls() = runBlocking {
        hlsStatus = 404
        val ready = client.preparePlaybackTransport(pending().copy(resumeMs = 12_000))
        assertFalse(ready.isHlsConversion)
        assertTrue(ready.isServerConversion)
        assertEquals("12000", ready.url.toHttpUrl().queryParameter("start_ms"))
        assertNull(ready.pendingHlsTransport)
        client.preparePlaybackTransport(ready)
        assertEquals(1, created.get())
    }

    @Test fun alteredIdentityOrAnotherClientCannotUseThePendingGrant() = runBlocking {
        val source = pending()
        for (changed in listOf(source.copy(partId = 91), source.copy(libraryId = 9),
            source.copy(sessionId = "other"), source.copy(url = "https://foreign.invalid/transcode/90?ticket=other"))) {
            assertEquals(403, (runCatching { client.preparePlaybackTransport(changed) }.exceptionOrNull() as ApiException).status)
        }
        val otherClient = ShyniClient(server.url("/").toString(), "another-account")
        assertEquals(403, (runCatching { otherClient.preparePlaybackTransport(source) }.exceptionOrNull() as ApiException).status)
        assertEquals(0, created.get())
    }

    @Test fun changedAccountCannotFinalizeOrConvertThePreviouslyPreparedTicket() = runBlocking {
        val source = pending()
        client.token = "another-account"
        assertEquals(401, (runCatching { client.preparePlaybackTransport(source) }.exceptionOrNull() as ApiException).status)
        assertEquals(401, (runCatching { client.convertPlayback(source, 480, 0) }.exceptionOrNull() as ApiException).status)
        assertEquals(0, created.get())
        assertEquals(3, requests.size)
    }

    @Test fun lockingPrivateLibraryInvalidatesThePreparedTicketBeforeEncoderCreation() = runBlocking {
        client.unlockSpoiler("1234")
        val source = client.playback(item.copy(isSpoiler = true), deferSubtitles = true, deferHlsTransport = true)
        client.clearSpoilerGrant()
        assertEquals(403, (runCatching { client.preparePlaybackTransport(source) }.exceptionOrNull() as ApiException).status)
        assertEquals(0, created.get())
    }

    @Test fun cancellingFinalCreationCleansTheLateExactSessionWithoutBlockingCancellation() = runBlocking {
        val source = pending()
        createBarrier = CountDownLatch(1)
        var published = false
        val job = launch(Dispatchers.Default) { client.preparePlaybackTransport(source); published = true }
        assertTrue(withContext(Dispatchers.IO) { createEntered.await(5, TimeUnit.SECONDS) })
        withTimeout(1_000) { job.cancelAndJoin() }
        assertFalse(published)
        createBarrier!!.countDown()
        assertTrue(withContext(Dispatchers.IO) { deleted.await(5, TimeUnit.SECONDS) })
        val cleanup = requests.single { it.method == "DELETE" }
        assertEquals("/transcode/hls/${"1".padStart(32, '0')}", cleanup.requestUrl!!.encodedPath)
        assertEquals("transcode-ticket", cleanup.requestUrl!!.queryParameter("ticket"))
    }

    @Test fun accountChangeWhileCreatingDoesNotPublishAndCleansTheSession() = runBlocking {
        val source = pending()
        createBarrier = CountDownLatch(1)
        val result = async(Dispatchers.Default) { runCatching { client.preparePlaybackTransport(source) } }
        assertTrue(withContext(Dispatchers.IO) { createEntered.await(5, TimeUnit.SECONDS) })
        client.token = "other"
        createBarrier!!.countDown()
        assertEquals(401, (result.await().exceptionOrNull() as ApiException).status)
        assertTrue(withContext(Dispatchers.IO) { deleted.await(5, TimeUnit.SECONDS) })
    }

    @Test fun manualConversionWithResolvedSubtitleSelectionStillRefreshesOriginalAuthorization() = runBlocking {
        val initial = client.preparePlaybackTransport(pending())
        val selected = initial.copy(subtitlesPending = false, subtitles = client.playbackSubtitles(initial))
        requests.clear()
        val converted = client.convertPlayback(selected, 720, 70_000)
        assertFalse(converted.subtitlesPending)
        assertEquals(2, subtitleReads().size)
        assertEquals("original-ticket", converted.subtitles.single().url.toHttpUrl().queryParameter("ticket"))
        assertEquals("70000", creates().single().requestUrl!!.queryParameter("start_ms"))
    }
}
