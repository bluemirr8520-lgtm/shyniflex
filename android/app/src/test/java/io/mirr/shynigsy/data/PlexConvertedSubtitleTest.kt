package io.mirr.shynigsy.data

import io.mirr.shynigsy.player.PlaybackTrackPreference
import io.mirr.shynigsy.player.PlexSubtitleTimelineKey
import io.mirr.shynigsy.player.SubtitleOverlayOwner
import io.mirr.shynigsy.player.plexAdjustableSubtitle
import io.mirr.shynigsy.player.plexMuxedTextIndex
import io.mirr.shynigsy.player.subtitles.EmbeddedSubtitleOption
import io.mirr.shynigsy.player.subtitles.SubtitleLoadException
import io.mirr.shynigsy.player.subtitles.SubtitleLoader
import io.mirr.shynigsy.player.subtitles.SubtitleTimeline
import io.mirr.shynigsy.player.subtitles.isEmbedded
import io.mirr.shynigsy.player.subtitles.preferredSubtitle
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PlexConvertedSubtitleTest {
    private val item = MediaItem(7, 3, "Fixture", "movie")
    private fun client(server: MockWebServer) = PlexClient(server.url("/plex").toString(), "fixture-token", "fixture-id")
    private fun metadata(selected: Int) = MockResponse().setBody("""{"MediaContainer":{"Metadata":[{
        "ratingKey":"7","librarySectionID":"3","type":"movie","title":"Fixture","duration":180000,
        "Media":[{"container":"mp4","Part":[{"id":80,"key":"/library/parts/80/alternate.mp4"}]},
        {"container":"mkv","Part":[
        {"id":81,"duration":90000,"key":"/library/parts/81/first.mkv",
         "Stream":[{"id":15,"index":2,"streamType":3,"codec":"srt"}]},
        {"id":82,"duration":90000,"key":"/library/parts/82/second.mkv","Stream":[
            {"id":20,"index":1,"streamType":2,"codec":"aac","languageCode":"eng","selected":1},
            {"id":21,"index":2,"streamType":3,"codec":"ass","languageCode":"kor","selected":${selected == 21}},
            {"id":22,"index":3,"streamType":3,"codec":"srt","languageCode":"eng"},
            {"id":23,"index":4,"streamType":3,"codec":"pgs","languageCode":"kor","selected":${selected == 23}},
            {"id":24,"streamType":3,"codec":"srt","key":"/library/streams/24","selected":${selected == 24}},
            {"id":25,"streamType":3,"codec":"srt","key":"https://elsewhere.invalid/sub.srt"},
            {"id":26,"streamType":3,"codec":"vobsub"},
            {"streamType":3,"codec":"subrip"}
        ]}]}]}]}}""")

    private fun approved() = MockResponse().setBody("""{"MediaContainer":{"transcodeDecisionCode":1001}}""")
    private fun burn() = MockResponse().setBody("""{"MediaContainer":{"transcodeDecisionCode":1001,
        "Metadata":[{"Media":[{"Part":[{"Stream":[{"streamType":3,"decision":"burn"}]}]}]}]}}""")

    @Test fun seekReusesOnlyTheSameAuthorizedLogicalTrackAndNeverChangesThePlaybackSpec() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server)
            repeat(2) { server.enqueue(metadata(21)); server.enqueue(approved()) }
            val original = client.preparePlayback(item, 82, false, { PlaybackNetwork.CELLULAR })
            val originalJson = original.toJson()
            val renewed = client.convertPlayback(original, 480, 42_000, null, null)
            val owner = SubtitleOverlayOwner(client.server, "fixture-token", original.libraryId,
                original.itemId, original.partId, original.viewItemId, original.sessionId)
            fun key(spec: PlaybackSpec, identity: SubtitleOverlayOwner = owner, epoch: Long? = 3L, id: Int = 21) =
                PlexSubtitleTimelineKey.capture(identity, epoch, spec, id, client::headersFor)
            val loaded = requireNotNull(key(original))
            assertNotEquals(original.url, renewed.url)
            assertNotEquals(preferredSubtitle(original)?.url, preferredSubtitle(renewed)?.url)
            assertEquals(loaded, key(renewed))
            assertEquals(originalJson, original.toJson())
            assertFalse(loaded.toString().contains("fixture-token"))
            assertNotEquals(loaded, key(renewed, owner.copy(account = "other")))
            assertNotEquals(loaded, key(renewed, owner.copy(server = "https://other.invalid")))
            assertNotEquals(loaded, key(renewed, epoch = 4))
            assertNull(key(renewed, epoch = null))
            assertNull(key(renewed.copy(sessionId = "different")))
            assertNull(key(renewed.copy(partId = 81)))
            assertNotEquals(loaded, key(renewed, id = 22))
            val track = preferredSubtitle(renewed)!!
            assertNull(key(renewed.copy(subtitles = listOf(track, track))))
            assertNotEquals(loaded, key(renewed.copy(subtitles = listOf(track.copy(streamIndex = 8)))))
            val shifted = track.url.toHttpUrl().newBuilder().setQueryParameter("offset", "42").build().toString()
            assertNull(key(renewed.copy(subtitles = listOf(track.copy(url = shifted)))))
            val moved = track.url.toHttpUrl().newBuilder().setQueryParameter("mediaIndex", "0").build().toString()
            assertNotEquals(loaded, key(renewed.copy(subtitles = listOf(track.copy(url = moved)))))
            assertNull(key(renewed.copy(subtitles = listOf(track.copy(url = "https://other.invalid/subtitle")))))
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun cellularOffersSourceTextStreamsAndLoadsJustTheChosenTrackWithFullTimeline() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata(0))
            server.enqueue(approved())
            val client = client(server)
            val spec = client.preparePlayback(item, 82, false, { PlaybackNetwork.CELLULAR })
            assertEquals(480, spec.conversionHeight)
            assertEquals(listOf(24, 21, 22), spec.subtitles.map { it.id })
            assertEquals(21, preferredSubtitle(spec)?.id)
            assertEquals(21, spec.plexMuxedTextId())
            assertEquals(2, server.requestCount)
            assertFalse(spec.toJson().contains("fixture-token"))
            server.takeRequest()
            assertEquals("embedded", server.takeRequest().requestUrl!!.queryParameter("subtitles"))
            val track = PlaybackSpec.fromJson(spec.toJson()).subtitles.single { it.id == 22 }
            assertTrue(track.isPlexExtractedText)
            assertFalse(track.isEmbedded)
            assertEquals(3, track.streamIndex)
            assertTrue(track.headers.isEmpty())
            val url = track.url.toHttpUrl()
            assertEquals("/plex/video/:/transcode/universal/subtitles", url.encodedPath)
            assertEquals("/library/metadata/7", url.queryParameter("path"))
            assertEquals("1", url.queryParameter("mediaIndex"))
            assertEquals("1", url.queryParameter("partIndex"))
            assertEquals("22", url.queryParameter("subtitleStreamID"))
            assertEquals("sidecar", url.queryParameter("subtitles"))
            assertEquals("dash", url.queryParameter("protocol"))
            assertEquals(url.queryParameter("session"), url.queryParameter("transcodeSessionId"))
            assertEquals("0", url.queryParameter("offset"))
            assertNotEquals(spec.url.toHttpUrl().queryParameter("session"), url.queryParameter("session"))
            server.enqueue(MockResponse().setBody("1\n00:00:42,500 --> 00:00:44,000\nHello\n\n"))
            val timeline = SubtitleTimeline(SubtitleLoader(headersFor = client::headersFor).load(track))
            assertEquals("", timeline.textAt(42_000))
            assertEquals("Hello", timeline.textAt(42_000 + 500L))
            val request = server.takeRequest()
            assertEquals("fixture-token", request.getHeader("X-Plex-Token"))
            assertEquals("Generic", request.getHeader("X-Plex-Platform"))
            assertNull(request.requestUrl!!.queryParameter("X-Plex-Token"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun nativeSelectionCanBeAdjustedAndBitmapOrExternalSelectionsRemainDistinct() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server)
            for (id in listOf(21, 23, 24)) {
                server.enqueue(metadata(id))
                server.enqueue(approved())
                val spec = client.preparePlayback(item, 82, false, { PlaybackNetwork.CELLULAR })
                val url = spec.url.toHttpUrl()
                assertEquals(id, spec.selectedSubtitleId)
                when (id) {
                    21 -> {
                        assertEquals(21, spec.plexMuxedTextId())
                        assertEquals(21, preferredSubtitle(spec)?.id)
                        assertEquals(21, plexAdjustableSubtitle(spec, PlaybackTrackPreference("ko", null))?.id)
                        assertEquals(22, plexAdjustableSubtitle(spec, PlaybackTrackPreference("en", null))?.id)
                        assertNull(plexAdjustableSubtitle(spec, PlaybackTrackPreference("fr", null)))
                    }
                    23 -> {
                        assertEquals("embedded", url.queryParameter("subtitles"))
                        assertEquals("23", url.queryParameter("subtitleStreamID"))
                        assertNull(url.queryParameter("advancedSubtitles"))
                        assertNull(preferredSubtitle(spec))
                        assertNull(spec.plexMuxedTextId())
                        assertNull(plexAdjustableSubtitle(spec, PlaybackTrackPreference("ko", null)))
                    }
                    24 -> {
                        assertEquals("none", url.queryParameter("subtitles"))
                        assertEquals("/plex/library/streams/24", preferredSubtitle(spec)!!.url.toHttpUrl().encodedPath)
                    }
                }
            }
        }
    }

    @Test fun matchOnlyTheRequestedConvertedNativeTextAndReopenAnotherLanguageAtTheSameCap() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server)
            repeat(2) { server.enqueue(metadata(0)); server.enqueue(approved()) }
            val start = client.preparePlayback(item, 82, false, { PlaybackNetwork.CELLULAR })
            val ko = preferredSubtitle(start)!!
            val en = start.subtitles.single { it.id == 22 }
            val option = EmbeddedSubtitleOption(true, "ko", "ko")
            assertNull(plexMuxedTextIndex(start, ko, emptyList()))
            assertNull(plexMuxedTextIndex(start, ko, listOf(option, option)))
            assertNull(plexMuxedTextIndex(start, en, listOf(option)))
            assertNull(plexMuxedTextIndex(start, ko, listOf(option.copy(language = "eng"))))
            assertNull(plexMuxedTextIndex(start, ko, listOf(option.copy(supported = false))))
            assertEquals(0, plexMuxedTextIndex(start, ko, listOf(option)))
            val changed = client.convertPlayback(start, 480, 42_000L, null, en.streamIndex)
            assertEquals(22, changed.plexMuxedTextId())
            assertEquals(22, preferredSubtitle(changed)?.id)
            assertEquals(480, changed.conversionHeight)
            assertEquals(42_000L, changed.resumeMs)
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun burnedTextRequiresANewApprovedSubtitleFreeVideoAtTheSameCap() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata(21))
            server.enqueue(burn())
            server.enqueue(approved())
            val spec = client(server).preparePlayback(item, 82, false, { PlaybackNetwork.CELLULAR })
            server.takeRequest()
            val initial = server.takeRequest().requestUrl!!
            val next = server.takeRequest().requestUrl!!
            val start = spec.url.toHttpUrl()
            assertNotEquals(initial.queryParameter("session"), next.queryParameter("session"))
            assertEquals(next.encodedQuery, start.encodedQuery)
            assertEquals("none", start.queryParameter("subtitles"))
            assertEquals("0", start.queryParameter("subtitleStreamID"))
            assertEquals("1", start.queryParameter("skipSubtitles"))
            assertEquals("854x480", start.queryParameter("videoResolution"))
            assertEquals("1500", start.queryParameter("maxVideoBitrate"))
            assertEquals(21, preferredSubtitle(spec)?.id)
            assertNull(spec.plexMuxedTextId())
        }
    }

    @Test fun noUnapprovedVideoOrRedirectedSubtitleFallback() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server)
            for (denied in listOf(MockResponse().setResponseCode(403), burn())) {
                server.enqueue(metadata(21))
                server.enqueue(burn())
                server.enqueue(denied)
                assertTrue(runCatching { client.preparePlayback(item, 82, false, { PlaybackNetwork.CELLULAR }) }
                    .exceptionOrNull() is ApiException)
            }
            server.enqueue(metadata(21))
            server.enqueue(approved())
            val spec = client.preparePlayback(item, 82, false, { PlaybackNetwork.CELLULAR })
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/other")))
            val error = runCatching { SubtitleLoader(headersFor = client::headersFor).load(preferredSubtitle(spec)!!) }
                .exceptionOrNull() as SubtitleLoadException
            assertEquals(302, error.status)
            assertEquals(9, server.requestCount)
        }
    }
}
