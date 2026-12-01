package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.PlaybackSpec
import org.junit.Assert.*
import org.junit.Test

class HlsSessionOwnershipTest {
    private fun source(id: String) = PlaybackSpec("test", "https://test.invalid/playlist.m3u8?ticket=test",
        itemId = 1, libraryId = 2, partId = 3, sessionId = "same-client-uuid",
        hlsSessionId = id, hlsMode = "video", hlsSegmentFormat = "fmp4")

    @Test fun lateResultAndOldSessionAreRetiredWithoutClosingTheNewClientSession() {
        val owner = HlsSessionOwnership()
        val old = source("1".repeat(32))
        val current = source("2".repeat(32))
        val late = source("3".repeat(32))
        listOf(old, current, late).forEach(owner::remember)
        assertEquals(listOf(old, late), owner.retireExcept(current))
        assertTrue(owner.retireExcept(current).isEmpty())
        assertEquals(listOf(current), owner.retireExcept())
    }

    @Test fun configurationChangeRetainsOnlyTheAdoptedPlaylist() {
        val owner = HlsSessionOwnership()
        val playing = source("4".repeat(32))
        val canceled = source("5".repeat(32))
        owner.remember(playing); owner.remember(canceled)
        assertEquals(listOf(canceled), owner.retireExcept(playing))
        owner.remember(canceled)
        assertTrue(owner.retireExcept(playing).isEmpty())
    }
}
