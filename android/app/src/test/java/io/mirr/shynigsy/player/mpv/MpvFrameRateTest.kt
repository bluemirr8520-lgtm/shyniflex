package io.mirr.shynigsy.player.mpv

import org.junit.Assert.*
import org.junit.Test

class MpvFrameRateTest {
    @Test fun keepFilmCadenceAndRespectPlaybackSpeed() {
        assertEquals(24f, mpvFrameRate(24.0, 1f), 0f)
        assertEquals(23.976f, mpvFrameRate(24000.0 / 1001, 1f), 0.0001f)
        assertEquals(36f, mpvFrameRate(24.0, 1.5f), 0f)
        assertEquals(12f, mpvFrameRate(24.0, 0.5f), 0f)
    }

    @Test fun invalidSourceAndSpeedClearTheHint() {
        for (value in listOf(null, 0.0, -24.0, Double.NaN, Double.POSITIVE_INFINITY, 1000.0)) {
            assertEquals(0f, mpvFrameRate(value, 1f), 0f)
        }
        assertEquals(0f, mpvFrameRate(24.0, Float.NaN), 0f)
        assertEquals(0f, mpvFrameRate(120.0, 4f), 0f)
    }

    @Test fun rendererMissesRemainVisibleWithZeroDecoderDrops() {
        assertEquals(17L, mpvDroppedFrames(0, 17))
        assertEquals(19L, mpvDroppedFrames(2, 17))
        assertEquals(3L, mpvDroppedFrames(3, null))
        assertEquals(7L, mpvDroppedFrames(null, 7))
        assertNull(mpvDroppedFrames(null, -1))
    }
}
