package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.SubtitleTrack
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.player.subtitles.ManualSubtitleCue
import org.junit.Assert.*
import org.junit.Test

class ManualExoEmbeddedSubtitleTest {
    @Test fun stalledMpvCanTransferVerifiedMatroskaTrackBeforeFirstFrameWithoutCarryingStaleText() {
        val choice = subtitle.copy(language = "ko", sdh = false)
        val hearingImpaired = choice.copy(id = 13, streamIndex = 5, sdh = true)
        val tracks = listOf(hearingImpaired, choice)
        val native = LiveSubripHandoff(LiveSubripIdentity(4, 11, false), true, ManualSubtitleCue(0, 1000, "old"))
        val verified = native.forEngineSwitch(false, choice.id, tracks)!!
        assertEquals(1, verified.identity.resolve(listOf("12", "11")))
        assertNull(verified.cue)
        assertSame(native, native.forEngineSwitch(true, choice.id, tracks))
        assertNull(native.forEngineSwitch(false, hearingImpaired.id, tracks))
        assertNull(native.forEngineSwitch(false, null, tracks))
        assertNull(native.copy(identity = LiveSubripIdentity(4, null, true))
            .forEngineSwitch(false, choice.id, tracks))
    }

    @Test fun incompleteServerInventoryCanUseSelectedNativeSubripButCannotReplaceASavedChoice() {
        val identity = LiveSubripIdentity(4, 9, false)
        val selected = SubtitleTrack(12, "selected", "https://media.example.test/subtitles/12",
            "text/vtt", source = "embedded", streamIndex = 4, format = "srt")
        assertTrue(nativeSubripMatchesServerChoice(identity, null, emptyList()))
        assertTrue(nativeSubripMatchesServerChoice(identity, 12, listOf(selected)))
        assertFalse(nativeSubripMatchesServerChoice(identity, 13, listOf(selected)))
        assertFalse(nativeSubripMatchesServerChoice(identity, 12, listOf(selected.copy(streamIndex = 5))))
        assertFalse(nativeSubripMatchesServerChoice(identity, 12, listOf(selected.copy(format = "ass"))))
        assertFalse(nativeSubripMatchesServerChoice(identity, 12, listOf(selected.copy(source = "external"))))
        assertFalse(nativeSubripMatchesServerChoice(identity, 12, listOf(selected, selected)))
        assertTrue(hasNativeSubripChoice(12, listOf(selected, selected.copy(id = 13, format = "ass"))))
        assertTrue(hasNativeSubripChoice(null, listOf(selected)))
        assertFalse(hasNativeSubripChoice(null, listOf(selected, selected.copy(id = 13))))
        assertFalse(hasNativeSubripChoice(12, listOf(selected.copy(format = "mov_text"))))
        assertFalse(hasNativeSubripChoice(12, listOf(selected.copy(source = "external"))))
    }

    @Test fun subtitlePrerollOnlyReadsANearbyEarlierCluster() {
        assertTrue(withinSubripPreroll(30_000_000L, 25_000_000L, 10_000_000L, 8_000_000L))
        assertFalse(withinSubripPreroll(30_000_000L, 31_000_000L, 10_000_000L, 8_000_000L))
        assertFalse(withinSubripPreroll(30_000_000L, 10_000_000L, 10_000_000L, 8_000_000L))
        assertFalse(withinSubripPreroll(30_000_000L, 25_000_000L, 10_000_000L, 1_000_000L))
        assertTrue(withinSubripPreroll(30_000_000L, 28_000_000L, 40_000_000L, 20_000_000L, indexed = true))
        assertFalse(withinSubripPreroll(30_000_000L, 28_000_000L, 40_000_000L, 1_000_000L, indexed = true))
        assertFalse(withinSubripPreroll(30_000_000L, 25_000_000L, 10_000_000L, 10_000_000L))
    }

    private val server = "https://media.example.test:8443"
    private val subtitle = SubtitleTrack(12, "dialogue",
        "$server/subtitles/track/12.vtt?ticket=fixture&library_view_id=2", "text/vtt",
        source = "embedded", streamIndex = 4, format = "srt")

    @Test fun progressRefreshCannotChangeTheAuthorizedSubtitleSource() {
        val item = MediaItem(11, 2, "movie", "movie")
        val start = PlaybackSpec("movie", "$server/stream/3?ticket=fixture", itemId = 11, libraryId = 2,
            partId = 3, sourceItem = item, sessionId = "session", progressToken = "grant", subtitles = listOf(subtitle))
        val refreshed = start.copy(multipartServerRevision = "updated", multipartServerPartId = 3,
            sourceItem = item.copy(watched = true))
        assertTrue(sameSubtitleHandoffSource(start, refreshed))
        assertFalse(sameSubtitleHandoffSource(start, refreshed.copy(sessionId = "other")))
        assertFalse(sameSubtitleHandoffSource(start, refreshed.copy(partId = 4)))
        assertFalse(sameSubtitleHandoffSource(start, refreshed.copy(progressToken = "another grant")))
        assertFalse(sameSubtitleHandoffSource(start, refreshed.copy(subtitles = emptyList())))
    }

    @Test fun exactMatroskaNumberPreservesTheSecondSubripAcrossDifferentTrackOrder() {
        val rows = """[{"type":"sub","codec":"subrip","src-id":8,"ff-index":2},
            {"type":"sub","codec":"srt","src-id":11,"ff-index":3,"selected":true}]"""
        val selected = selectedLiveSubrip(rows, nativeMkv = true)!!
        assertEquals(0, selected.resolve(listOf("11", "8")))
        assertNull(selected.resolve(listOf("8")))
        assertNull(selected.resolve(listOf("11", "11")))
        assertNull(selectedLiveSubrip(rows, nativeMkv = false))
        assertNull(selectedLiveSubrip(rows.replace("11", "8"), nativeMkv = true))
        assertNull(selectedLiveSubrip(rows.replace("\"selected\":true", "\"selected\":true,\"external\":true"), nativeMkv = true))
    }

    @Test fun withoutContainerNumberBothPlayersMustSeeOneSubrip() {
        val rows = """[{"type":"sub","codec":"hdmv_pgs_subtitle"},{"type":"sub","codec":"srt","selected":true}]"""
        val selected = selectedLiveSubrip(rows, nativeMkv = false)!!
        assertEquals(0, selected.resolve(listOf("3")))
        assertNull(selected.resolve(listOf("3", "4")))
        assertNull(selectedLiveSubrip(rows.replace("\"srt\"", "\"ass\""), nativeMkv = false))
    }

    @Test fun acceptsOnlyOneSelectedSupportedServerTextConversion() {
        for (format in listOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt", "smi", "sami", "ttml", "dfxp", "mov_text", "tx3g")) {
            val track = subtitle.copy(format = format, source = "internal")
            assertEquals(track, manualEmbeddedSubtitleCandidate(12, listOf(track), server))
        }
        assertNull(manualEmbeddedSubtitleCandidate(null, listOf(subtitle), server))
        assertNull(manualEmbeddedSubtitleCandidate(0, listOf(subtitle), server))
        assertNull(manualEmbeddedSubtitleCandidate(12, listOf(subtitle, subtitle.copy(format = "ass")), server))
        assertNull(manualEmbeddedSubtitleCandidate(12, listOf(subtitle.copy(source = "external")), server))
        // Keep classification identical to the player's isEmbedded routing.
        assertNull(manualEmbeddedSubtitleCandidate(12, listOf(subtitle.copy(source = "EMBEDDED")), server))
        assertNull(manualEmbeddedSubtitleCandidate(12, listOf(subtitle.copy(streamIndex = -1)), server))
        assertNull(manualEmbeddedSubtitleCandidate(12, listOf(subtitle.copy(streamIndex = null)), server))
        for (format in listOf("pgs", "hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "vobsub", "unknown"))
            assertNull(manualEmbeddedSubtitleCandidate(12, listOf(subtitle.copy(format = format)), server))
    }

    @Test fun rejectsUntrustedLocationsTicketsAndFallbacks() {
        val bad = listOf(
            subtitle.copy(url = "https://other.example.test:8443/subtitles/track/12.vtt?ticket=x"),
            subtitle.copy(url = "http://media.example.test:8443/subtitles/track/12.vtt?ticket=x"),
            subtitle.copy(url = "https://media.example.test/subtitles/track/12.vtt?ticket=x"),
            subtitle.copy(url = "$server/subtitles/track/13.vtt?ticket=x"),
            subtitle.copy(url = "$server/subtitles/raw/12?ticket=x"),
            subtitle.copy(url = "$server/subtitles/track/12.vtt"),
            subtitle.copy(url = "$server/subtitles/track/12.vtt?ticket="),
            subtitle.copy(url = "$server/subtitles/track/12.vtt?ticket=a&ticket=b"),
            subtitle.copy(url = "$server/subtitles/track/12.vtt?ticket=a#fragment"),
            subtitle.copy(url = "https://user:pass@media.example.test:8443/subtitles/track/12.vtt?ticket=x"),
            subtitle.copy(fallbackUrl = "https://other.example.test/fallback"),
            subtitle.copy(headers = mapOf("Host" to "other.example.test")),
            subtitle.copy(headers = mapOf("X-Test" to "valid\r\nInjected: yes")),
        )
        bad.forEach { assertNull(manualEmbeddedSubtitleCandidate(12, listOf(it), server)) }
        assertNull(manualEmbeddedSubtitleCandidate(12, listOf(subtitle), "not a server"))
    }

    @Test fun selectedNativeStreamMustUniquelyMatchCodecAndFfIndex() {
        val video = """{"id":1,"type":"video","codec":"hevc","selected":true}"""
        val audio = """{"id":2,"type":"audio","codec":"aac","ff-index":1,"selected":true}"""
        val selected = """{"id":3,"type":"sub","codec":"subrip","ff-index":4,"selected":true}"""
        val otherBitmap = """{"id":4,"type":"sub","codec":"hdmv_pgs_subtitle","ff-index":5,"selected":false}"""
        assertTrue(mpvSelectedEmbeddedTextMatches("[$video,$audio,$selected,$otherBitmap]", subtitle))
        val pairs = listOf("ass" to "ssa", "webvtt" to "webvtt-webm", "smi" to "sami",
            "dfxp" to "ttml", "tx3g" to "mov_text")
        for ((serverFormat, mpvCodec) in pairs) {
            assertTrue(mpvSelectedEmbeddedTextMatches("[$video,${selected.replace("subrip", mpvCodec)}]",
                subtitle.copy(format = serverFormat)))
        }
        assertFalse(mpvSelectedEmbeddedTextMatches("[$video,${selected.replace("subrip", "ass")}]", subtitle))
        assertFalse(mpvSelectedEmbeddedTextMatches("[$video,${selected.replace("true", "false")}]", subtitle))
        assertFalse(mpvSelectedEmbeddedTextMatches("[$video,${selected.replace("4", "5")}]", subtitle))
        assertFalse(mpvSelectedEmbeddedTextMatches("[$video,$selected,${otherBitmap.replace("5", "4")}]", subtitle))
        assertFalse(mpvSelectedEmbeddedTextMatches("[$video,$selected,${otherBitmap.replace("false", "true")}]", subtitle))
        assertFalse(mpvSelectedEmbeddedTextMatches("[$video,${selected.replace("\"selected\":true", "\"selected\":true,\"external\":true")}]", subtitle))
        assertFalse(mpvSelectedEmbeddedTextMatches("[$video,${selected.replace("\"ff-index\":4", "\"ff-index\":4.5")}]", subtitle))
        assertFalse(mpvSelectedEmbeddedTextMatches("[$video,$selected,${otherBitmap.replace("\"ff-index\":5,", "")} ]", subtitle))
        assertFalse(mpvSelectedEmbeddedTextMatches("broken", subtitle))
        assertFalse(mpvSelectedEmbeddedTextMatches(null, subtitle))
    }

    @Test fun manualHandoffAdoptsOnlyTheExactSelectedServerText() {
        val selected = """[{"id":1,"type":"video"},{"id":3,"type":"sub","codec":"subrip","ff-index":4,"selected":true}]"""
        val other = subtitle.copy(id = 13, url = "$server/subtitles/track/13.vtt?ticket=fixture", streamIndex = 5)
        fun match(tracks: List<SubtitleTrack>, native: String? = selected) =
            manualSelectedServerSubtitle(tracks, server) { mpvSelectedEmbeddedTextMatches(native, it) }
        assertEquals(subtitle, match(listOf(subtitle, other)))
        assertNull(match(listOf(other)))
        assertNull(match(listOf(subtitle), selected.replace("\"selected\":true", "\"selected\":false")))
        assertNull(match(listOf(subtitle), selected.replace("subrip", "ass")))
        assertNull(match(listOf(subtitle), null))
        assertNull(match(listOf(subtitle, subtitle)))
        assertNull(match(listOf(subtitle, other.copy(streamIndex = 4, format = "pgs"))))
        assertNull(match(listOf(subtitle.copy(format = "pgs")), selected.replace("subrip", "hdmv_pgs_subtitle")))
        assertNull(match(listOf(subtitle.copy(url = "https://other.example.test/subtitles/track/12.vtt?ticket=x"))))
    }
}
