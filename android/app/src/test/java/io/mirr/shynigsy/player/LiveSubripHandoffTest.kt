package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.SubtitleTrack
import org.junit.Assert.*
import org.junit.Test

class LiveSubripHandoffTest {
    @Test fun incompleteInventoryDoesNotOverrideAnExplicitServerChoice() {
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
    }

    @Test fun exactMatroskaNumberPreservesSecondSubripAcrossTrackOrder() {
        val rows = """[{"type":"sub","codec":"subrip","src-id":8,"ff-index":2},
            {"type":"sub","codec":"srt","src-id":11,"ff-index":3,"selected":true}]"""
        val selected = selectedLiveSubrip(rows, nativeMkv = true)!!
        assertEquals(3, selected.streamIndex)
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
        assertNull(selected.resolve(emptyList()))
        for (unsupported in listOf("ass", "ssa", "hdmv_pgs_subtitle", "dvd_subtitle", "webvtt"))
            assertNull(selectedLiveSubrip(rows.replace("\"srt\"", "\"$unsupported\""), nativeMkv = false))
        assertNull(selectedLiveSubrip(rows.replace("true", "false"), nativeMkv = false))
        assertNull(selectedLiveSubrip(null, nativeMkv = false))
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
}
