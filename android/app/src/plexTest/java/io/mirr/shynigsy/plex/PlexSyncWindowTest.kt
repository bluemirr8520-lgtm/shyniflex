package io.mirr.shynigsy.plex

import org.junit.Assert.*
import org.junit.Test

class PlexSyncWindowTest {
    @Test fun repeatedForegroundTicksDoNotDuplicateRequestsOrIgnoreMinimumInterval() {
        val window = PlexSyncWindow(15_000)
        val first = window.begin(0)!!
        assertNull(window.begin(60_000))
        window.finish(100, true, first)
        assertNull(window.begin(15_099))
        assertNotNull(window.begin(15_100))
    }

    @Test fun disconnectedServerBacksOffAndSuccessfulRecoveryRestoresFastCadence() {
        val window = PlexSyncWindow(15_000)
        window.finish(0, false, window.begin(0)!!)
        assertNull(window.begin(29_999))
        window.finish(30_000, false, window.begin(30_000)!!)
        assertNull(window.begin(89_999))
        window.finish(90_000, false, window.begin(90_000)!!)
        assertNull(window.begin(209_999))
        window.finish(210_000, true, window.begin(210_000)!!)
        assertNotNull(window.begin(225_000))
    }

    @Test fun previousAccountsLateCompletionAndCancellationCannotUnlockNewAttempt() {
        val window = PlexSyncWindow(15_000)
        val old = window.begin(0)!!
        window.reset()
        val current = window.begin(100)!!
        window.cancel(old)
        window.finish(200, false, old)
        assertNull(window.begin(500_000))
        window.finish(300, true, current)
        assertNotNull(window.begin(15_300))
    }

    @Test fun watchWriteDuringReadSchedulesAnotherSnapshotWithoutConcurrentReads() {
        val window = PlexSyncWindow(15_000)
        val first = window.begin(0)!!
        window.invalidate()
        assertNull(window.begin(10))
        window.finish(100, true, first)
        assertNotNull(window.begin(101))
    }

    @Test fun cancelledForegroundReadCanBeRetriedWhenReturning() {
        val window = PlexSyncWindow(60_000)
        window.cancel(window.begin(0)!!)
        assertNotNull(window.begin(1))
    }
}
