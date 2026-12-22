package io.mirr.shynigsy.player.subtitles

import org.junit.Assert.assertEquals
import org.junit.Test

class PipSubtitleOverlayScaleTest {
    @Test fun pipScalesByTheShortSideAtAnyDensity() {
        assertEquals(0.25f, subtitleOverlayScale(true, 480, 270, 3f), 0.0001f)
        assertEquals(0.25f, subtitleOverlayScale(true, 180, 320, 2f), 0.0001f)
        assertEquals(0.5f, subtitleOverlayScale(true, 960, 540, 3f), 0.0001f)
    }

    @Test fun restoreAndLargeWindowsKeepOriginalSpacing() {
        assertEquals(1f, subtitleOverlayScale(false, 480, 270, 3f), 0f)
        assertEquals(1f, subtitleOverlayScale(true, 1920, 1080, 2f), 0f)
        assertEquals(1f, subtitleOverlayScale(true, 0, 0, 3f), 0f)
    }
}
