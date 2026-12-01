package io.mirr.shynigsy.player

import org.junit.Assert.*
import org.junit.Test

class HlsSeekGuardTest {
    private fun allowed(current: Boolean = true, closing: Boolean = false, ownSeek: Boolean = false,
        refreshing: Boolean = false, quality: Boolean = false, navigation: Boolean = false,
        spoiler: Boolean = false) = mayAcceptHlsSeek(current, closing, ownSeek, refreshing, quality, navigation, spoiler)

    @Test fun normalSeekAndLatestTargetWithinOwnSeekAreAccepted() {
        assertTrue(allowed())
        assertTrue(allowed(ownSeek = true, refreshing = true))
        assertFalse(allowed(refreshing = true))
    }

    @Test fun foreignHandoffsWinEvenIfAnOldSeekIsStillRunning() {
        for (ownSeek in listOf(false, true)) {
            assertFalse(allowed(ownSeek = ownSeek, quality = true))
            assertFalse(allowed(ownSeek = ownSeek, navigation = true))
            assertFalse(allowed(ownSeek = ownSeek, spoiler = true))
        }
    }

    @Test fun retiredOrClosingPlayersCannotRequestAnotherSession() {
        assertFalse(allowed(current = false))
        assertFalse(allowed(closing = true))
        assertFalse(allowed(closing = true, ownSeek = true, refreshing = true))
    }
}
