package io.mirr.shynigsy.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobilePipStateTest {
    private val playing = MobilePipState(supported = true, privateVideo = false, ready = true,
        playRequested = true, automatic = true, leavingForPicker = false)

    @Test fun onlyPlayingVideosAutoEnter() {
        assertTrue(playing.autoEnter)
        for (state in listOf(playing.copy(playRequested = false), playing.copy(automatic = false))) {
            assertTrue(state.canEnter)
            assertFalse(state.autoEnter)
        }
    }

    @Test fun privateAndUnsupportedAreNeverOffered() {
        for (state in listOf(playing.copy(privateVideo = true), playing.copy(supported = false))) {
            assertFalse(state.available)
            assertFalse(state.canEnter)
            assertFalse(state.autoEnter)
        }
    }

    @Test fun openingFilesAndWaitingForFirstFrameDoNotEnter() {
        for (state in listOf(playing.copy(leavingForPicker = true), playing.copy(ready = false))) {
            assertFalse(state.canEnter)
            assertFalse(state.autoEnter)
        }
    }

    @Test fun respectsVideoPixelsAndTrackFallback() {
        assertEquals(1778, pipAspectThousandths(1920, 1080, 1f, null))
        assertEquals(563, pipAspectThousandths(1080, 1920, 1f, null))
        assertEquals(1333, pipAspectThousandths(720, 576, 16f / 15f, null))
        assertEquals(1500, pipAspectThousandths(0, 0, 1f, 1.5f))
        assertEquals(1778, pipAspectThousandths(1, 2, Float.NaN, -2f))
    }

    @Test fun extremeRatiosAndUnknownValuesStayWithinAndroidBounds() {
        assertEquals(2390, pipAspectThousandths(6400, 360, 1f, null))
        assertEquals(419, pipAspectThousandths(180, 2000, 1f, null))
        assertEquals(1778, pipAspectThousandths(0, 0, 0f, Float.POSITIVE_INFINITY))
    }
}
