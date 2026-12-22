package io.mirr.shynigsy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PipPlaybackWindowsTest {
    @Test fun returningToFullscreenAndStoppingReleaseTheLauncherGuard() {
        val windows = PipPlaybackWindows()
        val owner = Any()
        assertFalse(windows.active.value)
        windows.update(owner, true)
        windows.update(owner, true)
        assertTrue(windows.active.value)
        windows.update(owner, false)
        assertFalse(windows.active.value)
        windows.update(owner, true)
        assertTrue(windows.active.value)
        windows.update(owner, false)
        windows.update(owner, false)
        assertFalse(windows.active.value)
    }

    @Test fun lateStopFromARecreatedPlayerCannotUnblockPlaybackOrUpdates() {
        val windows = PipPlaybackWindows()
        val old = Any()
        val replacement = Any()
        windows.update(old, true)
        windows.update(replacement, true)
        windows.update(old, false)
        assertTrue(windows.active.value)
        windows.update(replacement, false)
        assertFalse(windows.active.value)
    }
}
