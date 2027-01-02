package io.mirr.shynigsy.data

import io.mirr.shynigsy.player.prepareContinuousEpisode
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
    private var eac3SingleStream = false
    private var eac3Index: Int? = 2
    private var eac3Bitrate: Int? = null
    private var eac3ReportedKbps: Int? = null
    private var eac3Video = """{"resolution":"3840x2160","video_codec":"hevc","hdr_format":"DoVi/HDR10"}"""
    private var ticketMode = "video"
    private var ticketPart = 90
    private var textRendition = false
    private var rejectText = false
    private val decisions = CopyOnWriteArrayList<JSONObject>()
    private var rejectSubtitleReads = false
    private fun json(value: String) = MockResponse().setBody(value).setHeader("Content-Type", "application/json")

    @Before fun setup() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return when (val path = request.requestUrl!!.encodedPath) {
                    "/spoiler/client/unlock" -> json("""{"token":"spc_fixture-grant","expires_in":1800}""")
                    "/playback/decision" -> {
                        val body = JSONObject(request.body.clone().readUtf8())
                        decisions += body
                        if (!eac3SingleStream) json("""{"selected":{"part_id":90,"duration_ms":120000},"library_view_id":8,"view_item_id":501,"playback_context_token":"context","decision":"video_transcode","selected_audio_stream_index":2,"transcode":{"mode":"video","max_height":1080,"audio_stream_index":2}}""")
                        else if (body.getString("client_session_id") != decisions.first().getString("client_session_id"))
                            json("""{"detail":"stream limit"}""").setResponseCode(403)
                        else if ((eac3Bitrate != null || eac3ReportedKbps != null) && body.has("max_video_height"))
                            json("""{"decision":"unsupported","selected":null,"reasons":["no_playable_candidate"]}""")
                        else if (eac3Bitrate != null || eac3ReportedKbps != null) {
                            val selected = JSONObject(eac3Video).put("part_id", 90).put("duration_ms", 120000)
                                .put("audio_codec", "eac3").put("audio_bitrate_bps", eac3Bitrate)
                            json("""{
                                "selected":$selected,
                                "playback_info":{"audio":{"source_codec":"eac3","source_bitrate_kbps":$eac3ReportedKbps}},
                                "library_view_id":8,"view_item_id":501,"playback_context_token":"context",
                                "subtitle":{"id":4,"source":"embedded","lang_code":"ko","stream_index":19,"format":"srt"},
                                "playback_source":{"status":"proxy","url":"/stream/90?ticket=original","stream_ticket":"original","headers":{}},
                                "decision":"direct_play","selected_audio_stream_index":2}""")
                        } else if (!body.has("max_video_height")) json("""{
                            "selected":{"part_id":90,"duration_ms":120000,"audio_codec":"eac3"},
                            "library_view_id":8,"view_item_id":501,"playback_context_token":"context",
                            "decision":"direct_play","selected_audio_stream_index":$eac3Index}""")
                        else json("""{
                            "selected":{"part_id":90,"duration_ms":120000,"audio_codec":"eac3"},
                            "library_view_id":8,"view_item_id":501,"playback_context_token":"fresh-aac-context",
                            "decision":"video_transcode","selected_audio_stream_index":$eac3Index,
                            "transcode":{"mode":"video","max_height":480,"audio_stream_index":$eac3Index},
                            "playback_info":{"playback_method":"video_transcode","is_transcoding":true,
                                "audio":{"source_codec":"eac3","output_codec":"aac"}}}""")
                    }
                    "/playback/transcode-ticket/90" -> json("""{"ticket":"transcode-ticket","mode":"$ticketMode","library_view_id":8,"view_item_id":501,"part_id":$ticketPart}""")
                    "/stream-ticket/90" -> if (rejectSubtitleReads) MockResponse().setResponseCode(503)
                        else json("""{"ticket":"original-ticket","library_view_id":8,"view_item_id":501,"part_id":90}""")
                    "/subtitles/90" -> if (rejectSubtitleReads) MockResponse().setResponseCode(503)
                        else if (textRendition) json("""[{"id":4,"source":"embedded","lang_code":"ko","format":"srt","stream_index":19,"playable":true}]""")
                        else json("""[{"id":4,"source":"embedded","format":"ass","stream_index":3,"playable":true}]""")
                    "/playback/progress" -> json("""{"23":{"position_ms":65000,"duration_ms":120000}}""")
                    "/transcode/90/hls" -> {
                        val id = created.incrementAndGet().toString(16).padStart(32, '0')
                        createEntered.countDown()
                        createBarrier?.await(8, TimeUnit.SECONDS)
                        if (hlsStatus != 200) MockResponse().setResponseCode(hlsStatus)
                        else if (rejectText && request.requestUrl!!.queryParameter("subtitle_id") != null)
                            json("""{"detail":"선택한 자막이 이 재생 버전에 없습니다"}""").setResponseCode(400)
                        else if (textRendition && request.requestUrl!!.queryParameter("subtitle_id") == "4")
                            json("""{"session_id":"$id","playlist":"/transcode/hls/$id/master.m3u8","start_ms":65000,"segment_format":"mpegts","subtitle_included":true}""")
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
            client.convertInitialPlayback(source, height, position)
        }
        val ready = client.preparePlaybackTransport(quality)
        assertEquals(1, created.get())
        val request = creates().single().requestUrl!!
        assertEquals("480", request.queryParameter("max_height"))
        assertEquals(selected.sessionId, ready.sessionId)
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

    @Test fun eac3ConversionFitsOneStreamReservationAndKeepsTheFreshAudioGrant() = runBlocking {
        eac3SingleStream = true
        val selected = pending()
        val quality = applyPlaybackNetworkQuality(selected, PlaybackNetwork.CELLULAR) { source, height, position ->
            client.convertInitialPlayback(source, height, position)
        }
        val ready = client.preparePlaybackTransport(quality)
        assertEquals(2, decisions.size)
        assertEquals(480, decisions.last().getInt("max_video_height"))
        assertEquals(listOf(selected.sessionId, selected.sessionId), decisions.map { it.getString("client_session_id") })
        assertTrue(ready.aacConversionContext)
        assertEquals("fresh-aac-context", ready.progressToken)
        val ticket = requests.single { it.requestUrl!!.encodedPath == "/playback/transcode-ticket/90" }
        assertEquals(ready.progressToken, ticket.requestUrl!!.queryParameter("playback_context_token"))
        val hls = creates().single().requestUrl!!
        assertEquals(selected.sessionId, hls.queryParameter("client_session_id"))
        assertEquals(selected.sessionId, ready.sessionId)
        assertEquals("65000", hls.queryParameter("start_ms"))
        assertEquals("480", hls.queryParameter("max_height"))
        assertEquals("2", hls.queryParameter("audio_stream_index"))
    }

    @Test fun cellularEpisodeWithNoIndexedTracksUsesAuthorizedDefaultForHlsAndSeek() = runBlocking {
        eac3SingleStream = true
        eac3Index = null
        val source = client.playback(item, 90, deferSubtitles = true, deferHlsTransport = true,
            initialCellular480 = true)
        val ready = applyPlaybackNetworkQuality(source, PlaybackNetwork.CELLULAR,
            convert = client::convertInitialPlayback)
        assertTrue(ready.isHlsConversion)
        assertEquals(480, ready.conversionHeight)
        assertNull(ready.selectedAudioStreamIndex)
        val seek = client.seekHlsPlayback(PlaybackSpec.fromJson(ready.toJson()), 75_000)
        assertEquals(75_000L, seek.streamStartPositionMs)
        assertEquals(2, decisions.size)
        assertEquals(2, creates().size)
        for (hls in creates().map { it.requestUrl!! }) {
            assertEquals("480", hls.queryParameter("max_height"))
            assertNull(hls.queryParameter("audio_stream_index"))
        }
    }

    @Test fun cellularUhdEpisodeMintsOnlyTheVideoTicketBeforePlayback() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 768_000
        textRendition = true
        val prepared = client.playback(item, 90, deferSubtitles = true, deferHlsTransport = true,
            initialCellular480 = true)
        assertEquals(480, prepared.conversionHeight)
        assertNull(prepared.serverStreamTicket)
        assertEquals(0, created.get())
        val quality = applyPlaybackNetworkQuality(prepared, PlaybackNetwork.CELLULAR) { _, _, _ ->
            error("Duplicate conversion")
        }
        val ready = client.preparePlaybackTransport(quality)
        assertTrue(ready.isHlsConversion)
        assertEquals(4, ready.hlsSubtitleId)
        assertEquals(1, decisions.size)
        assertEquals(1, requests.count { it.requestUrl!!.encodedPath == "/playback/transcode-ticket/90" })
        val hls = creates().single().requestUrl!!
        assertEquals("transcode-ticket", hls.queryParameter("ticket"))
        assertEquals("2", hls.queryParameter("audio_stream_index"))
        assertEquals("480", hls.queryParameter("max_height"))
        assertEquals("65000", hls.queryParameter("start_ms"))
        assertEquals(ready.sessionId, hls.queryParameter("client_session_id"))
        assertTrue(subtitleReads().isEmpty())
        val subtitle = client.playbackSubtitles(ready).single()
        assertEquals("original-ticket", subtitle.url.toHttpUrl().queryParameter("ticket"))
        assertEquals(1, requests.count { it.requestUrl!!.encodedPath == "/stream-ticket/90" })
    }

    @Test fun cellular1080pEac3AtThresholdStartsWithOnlyOne480VideoGrant() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 300_000
        eac3Video = """{"resolution":"1920x1080","video_codec":"h264"}"""
        val prepared = client.playback(item, 90, deferSubtitles = true, deferHlsTransport = true,
            initialCellular480 = true)
        assertEquals(480, prepared.conversionHeight)
        assertNull(prepared.serverStreamTicket)
        assertEquals(0, created.get())
        val quality = applyPlaybackNetworkQuality(prepared, PlaybackNetwork.CELLULAR) { _, _, _ ->
            error("Duplicate conversion")
        }
        val ready = client.preparePlaybackTransport(quality)
        assertTrue(ready.isHlsConversion)
        assertEquals(1, decisions.size)
        assertEquals(1, requests.count { it.requestUrl!!.encodedPath == "/playback/transcode-ticket/90" })
        assertTrue(subtitleReads().isEmpty())
        val hls = creates().single().requestUrl!!
        assertEquals("480", hls.queryParameter("max_height"))
        assertEquals("2", hls.queryParameter("audio_stream_index"))
        assertEquals("65000", hls.queryParameter("start_ms"))
        assertEquals("transcode-ticket", hls.queryParameter("ticket"))
    }

    @Test fun manual480UsesHighRateEac3WithoutResolutionAfterPlayerHandoff() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 640_000
        eac3Video = """{"video_codec":"hevc"}"""
        val source = PlaybackSpec.fromJson(pending().toJson())
        val ready = client.convertPlayback(source, 480, 71_000)
        assertTrue(ready.isHlsConversion)
        assertEquals(1, decisions.size)
        assertEquals(source.progressToken, ready.progressToken)
        val hls = creates().single().requestUrl!!
        assertEquals("480", hls.queryParameter("max_height"))
        assertEquals("2", hls.queryParameter("audio_stream_index"))
        assertEquals("71000", hls.queryParameter("start_ms"))
    }

    @Test fun highRate1080pGrantCannotChangeTrackOrFileOrFallBackWhenHlsIsUnavailable() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 384_000
        eac3Video = """{"resolution":"1080p","video_codec":"h264"}"""
        val source = pending()
        requests.clear()
        val changedTrack = runCatching {
            client.convertPlayback(source, 480, 0, audioStreamIndex = 3, initialPreparation = true)
        }.exceptionOrNull()
        assertTrue(changedTrack is ApiException)
        assertTrue(requests.none { it.requestUrl!!.encodedPath == "/playback/transcode-ticket/90" })
        ticketPart = 91
        val wrongFile = runCatching { client.convertInitialPlayback(source, 480, 0) }.exceptionOrNull()
        assertEquals(403, (wrongFile as ApiException).status)
        assertEquals(0, created.get())
        ticketPart = 90
        hlsStatus = 404
        val unsupported = runCatching {
            applyPlaybackNetworkQuality(source, PlaybackNetwork.CELLULAR, convert = client::convertInitialPlayback)
        }.exceptionOrNull()
        assertTrue(unsupported is ApiException)
        assertEquals(1, created.get())
        assertTrue(requests.none { it.requestUrl!!.encodedPath.startsWith("/stream") })
    }

    @Test fun continuousCellularUhdStartsAtZeroWithoutAnOriginalTicket() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 768_000
        val previous = PlaybackSpec("Previous", "https://media.test/previous", itemId = 22,
            libraryId = 8, partId = 89, navigationQuery = "series")
        val transports = mutableListOf<PlaybackSpec>()
        val ready = client.prepareContinuousEpisode(item, previous, { PlaybackNetwork.CELLULAR }) { transports += it }
        assertEquals(listOf(ready), transports)
        assertEquals(480, ready.conversionHeight)
        assertEquals("series", ready.navigationQuery)
        assertEquals(0L, ready.resumeMs)
        assertEquals("0", creates().single().requestUrl!!.queryParameter("start_ms"))
        assertEquals(1, decisions.size)
        assertEquals(1, requests.count { it.requestUrl!!.encodedPath == "/playback/transcode-ticket/90" })
        assertTrue(subtitleReads().isEmpty())
    }

    @Test fun continuousCellularUhdHonorsExplicitOriginal() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 768_000
        val previous = PlaybackSpec("Previous", "https://media.test/previous", itemId = 22,
            libraryId = 8, partId = 89, qualitySelectionExplicit = true)
        val ready = client.prepareContinuousEpisode(item, previous, { PlaybackNetwork.CELLULAR }) {}
        assertTrue(ready.qualitySelectionExplicit)
        assertNull(ready.conversionHeight)
        assertEquals(0L, ready.resumeMs)
        assertEquals(0, created.get())
        assertFalse(requests.any { it.requestUrl!!.encodedPath == "/playback/transcode-ticket/90" })
    }

    @Test fun cellularUhdEpisodeRejectsUnverifiedTicketsAndCannotFallBackToOriginal() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 768_000
        ticketMode = "audio"
        val error = runCatching {
            client.playback(item, 90, deferSubtitles = true, deferHlsTransport = true, initialCellular480 = true)
        }.exceptionOrNull()
        assertEquals(403, (error as ApiException).status)
        assertTrue(subtitleReads().isEmpty())
        assertEquals(0, created.get())
        ticketMode = "video"
        decisions.clear()
        val pending = client.playback(item, 90, deferSubtitles = true, deferHlsTransport = true, initialCellular480 = true)
        hlsStatus = 404
        assertTrue(runCatching { client.preparePlaybackTransport(pending) }.exceptionOrNull() is ApiException)
        assertTrue(subtitleReads().isEmpty())
    }

    @Test fun uhdEac3UsesAuthorized480HlsWithTheOriginalClockEvenAfterSeeking() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 768_000
        val selected = pending()
        val ready = applyPlaybackNetworkQuality(selected, PlaybackNetwork.CELLULAR, convert = client::convertInitialPlayback)
        val next = client.seekHlsPlayback(PlaybackSpec.fromJson(ready.toJson()), 92_000L)
        assertEquals(1, decisions.size)
        assertEquals(2, created.get())
        assertEquals(listOf("65000","92000"), creates().map { it.requestUrl!!.queryParameter("start_ms") })
        for (req in creates()) {
            assertEquals("480", req.requestUrl!!.queryParameter("max_height"))
            assertEquals("2", req.requestUrl!!.queryParameter("audio_stream_index"))
            assertEquals(selected.sessionId, req.requestUrl!!.queryParameter("client_session_id"))
            assertEquals("transcode-ticket", req.requestUrl!!.queryParameter("ticket"))
        }
        assertTrue(next.isHlsConversion)
        assertFalse(next.aacConversionContext)
        assertEquals("external", client.playbackSubtitles(next).single().source)
    }

    @Test fun uhdAudioObservationCannotReplaceVideoAuthorizationOrEnableUnverifiedProgressive() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 768_000
        val source = pending()
        ticketMode = "audio"
        val error = runCatching { client.convertInitialPlayback(source, 480, 0) }.exceptionOrNull()
        assertEquals(403, (error as ApiException).status)
        assertEquals(0, created.get())
        ticketMode = "video"
        hlsStatus = 404
        assertTrue(runCatching { client.convertInitialPlayback(source, 480, 0) }.exceptionOrNull() is ApiException)
        assertEquals(1, created.get())
    }

    @Test fun separateRenditionUsesTheSubtitleIdNotTheStreamIndexAndKeepsNativeTextOff() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 768_000
        textRendition = true
        val source = pending()
        // An initial direct-play decision already has its stream ticket.
        val initialReads = subtitleReads()
        val ready = PlaybackSpec.fromJson(client.convertInitialPlayback(source, 480, 65_000).toJson())
        assertEquals("4", creates().single().requestUrl!!.queryParameter("subtitle_id"))
        assertEquals("false", creates().single().requestUrl!!.queryParameter("subtitle_default"))
        assertEquals(initialReads, subtitleReads())
        assertTrue(initialReads.none { it.requestUrl!!.encodedPath == "/subtitles/90" })
        assertEquals(4, ready.hlsSubtitleId)
        assertEquals("index.m3u8", ready.url.toHttpUrl().pathSegments.last())
        val track = client.playbackSubtitles(ready).single()
        val verified = ready.copy(subtitlesPending = false, subtitles = listOf(track))
        val playlist = client.subtitlePreviewPlaylist(verified, track)!!
        assertEquals("index_vtt.m3u8", playlist.pathSegments.last())
        assertEquals("transcode-ticket", playlist.queryParameter("ticket"))
        assertNull(client.subtitlePreviewPlaylist(ready, track))
        assertNull(client.subtitlePreviewPlaylist(verified.copy(hlsSubtitleId = 7), track))
        val other = ready.url.toHttpUrl().newBuilder().host("other.invalid").build()
        assertNull(client.subtitlePreviewPlaylist(verified.copy(url = other.toString()), track))
    }

    @Test fun unavailableRenditionCanOnlyRetryVideoWithTheSame480Ticket() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 768_000
        rejectText = true
        val ready = client.convertInitialPlayback(pending(), 480, 65_000)
        assertEquals(2, creates().size)
        assertNull(ready.hlsSubtitleId)
        assertNull(creates().last().requestUrl!!.queryParameter("subtitle_id"))
        assertEquals(creates().first().requestUrl!!.newBuilder().removeAllQueryParameters("subtitle_id")
            .removeAllQueryParameters("subtitle_default").build(), creates().last().requestUrl)
        hlsStatus = 403
        assertEquals(403, (runCatching { client.seekHlsPlayback(ready, 76_000) }.exceptionOrNull() as ApiException).status)
        assertEquals(3, creates().size)
    }

    @Test fun roundedSourceRateIsOnlyUsedWhenItUnambiguouslyMeetsTheThreshold() = runBlocking {
        eac3SingleStream = true
        for ((bps, kbps, expectedIndex) in listOf(
            Triple(null, 300, null), Triple(null, 301, 2),
            Triple(299_999, 768, null), Triple(300_000, 300, 2)
        )) {
            eac3Bitrate = bps
            eac3ReportedKbps = kbps
            assertEquals(expectedIndex, pending().hlsDataSaverAudioIndex)
            decisions.clear()
        }
    }

    @Test fun lowRateEac3StillRequiresAnExplicitAacDecision() = runBlocking {
        eac3SingleStream = true
        eac3Bitrate = 256_000
        val source = pending()
        assertTrue(runCatching { client.convertInitialPlayback(source, 480, 0) }.exceptionOrNull() is ApiException)
        assertEquals(2, decisions.size)
        assertEquals(0, created.get())
    }

    @Test fun explicitOriginalWinsWithoutStartingAnUnusedEncoder() = runBlocking {
        val selected = pending()
        val previous = selected.copy(qualitySelectionExplicit = true, conversionHeight = null)
        val quality = applyPlaybackNetworkQuality(selected, PlaybackNetwork.CELLULAR, previous) { source, height, position ->
            client.convertInitialPlayback(source, height, position)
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
