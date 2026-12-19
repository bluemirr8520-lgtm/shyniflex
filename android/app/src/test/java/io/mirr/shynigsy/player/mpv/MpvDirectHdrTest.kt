package io.mirr.shynigsy.player.mpv

import org.junit.Assert.*
import org.junit.Test

class MpvDirectHdrTest {
    @Test fun missingNativeTimeOrASingleFrameDuringPauseDoesNotDisarmRecovery() {
        val change = MpvHdrTransition()
        change.begin(7_000)
        assertNull(change.recoveryPosition(0, 7_042, false, false, 4_000))
        assertNull(change.recoveryPosition(9_000, null, false, true, 4_000))
        assertTrue(change.pending)
        assertEquals(7_000L, change.recoveryPosition(15_000, 7_042, false, true, 4_000))
        assertFalse(change.pending)
    }

    @Test fun stalledDecoderReopensOnceAtTheOriginalPositionAfterSixBufferedSeconds() {
        val change = MpvHdrTransition()
        change.begin(91_250)
        assertNull(change.recoveryPosition(100, 91_250, true, true, 13_300))
        assertNull(change.recoveryPosition(6_099, 91_250, true, true, 13_300))
        assertEquals(91_250L, change.recoveryPosition(6_100, 91_250, true, true, 13_300))
        assertTrue(change.rejected)
        assertNull(change.recoveryPosition(20_000, 91_250, true, true, 13_300))
        change.newSource()
        assertFalse(change.rejected)
    }

    @Test fun pauseStarvationAndAUserSeekCannotReplayAnOldPosition() {
        val change = MpvHdrTransition()
        change.begin(19_000)
        assertNull(change.recoveryPosition(0, 19_000, true, true, 5_000))
        assertNull(change.recoveryPosition(9_000, 19_000, true, false, 5_000))
        assertNull(change.recoveryPosition(19_000, 19_000, true, true, 5_000))
        assertNull(change.recoveryPosition(25_000, 19_000, true, true, 850))
        assertNull(change.recoveryPosition(35_000, 19_000, true, true, 5_000))
        change.cancel()
        assertNull(change.recoveryPosition(41_000, 32_000, true, true, 5_000))
        assertFalse(change.rejected)
    }

    @Test fun aRunningClockDisarmsRecoveryEvenIfAnotherSeekHappensLater() {
        val change = MpvHdrTransition()
        change.begin(0)
        assertNull(change.recoveryPosition(0, 0, true, true, 5_000))
        assertNull(change.recoveryPosition(1_000, 400, false, true, 5_000))
        assertNull(change.recoveryPosition(10_000, 400, true, true, 5_000))
        assertFalse(change.rejected)
    }

    @Test fun fitWaitsForTheMeasuredSurfaceRatherThanStretchingTheVideo() {
        assertEquals(MpvDirectHdr.Layout.WAIT_FOR_FIT, MpvDirectHdr.layout(true, 3840, 1608, 1920, 1080))
        assertEquals(MpvDirectHdr.Layout.DIRECT, MpvDirectHdr.layout(true, 3840, 1608, 1920, 804))
        assertEquals(MpvDirectHdr.Layout.WAIT_FOR_FIT, MpvDirectHdr.layout(true, 1920, 1080, 2400, 1080))
        assertEquals(MpvDirectHdr.Layout.DIRECT, MpvDirectHdr.layout(true, 1920, 1080, 1920, 1080))
        assertEquals(MpvDirectHdr.Layout.WAIT_FOR_FIT, MpvDirectHdr.layout(true, 1920, 1080, 1080, 1920))
        assertEquals(MpvDirectHdr.Layout.DIRECT, MpvDirectHdr.layout(true, 1920, 1080, 1080, 607))
        assertEquals(MpvDirectHdr.Layout.WAIT_FOR_FIT, MpvDirectHdr.layout(true, 1920, 1080, 0, 0))
        assertEquals(MpvDirectHdr.Layout.GPU, MpvDirectHdr.layout(true, 0, 0, 1920, 1080))
    }

    @Test fun hostFitIsReleasedForIneligibleSourcesAndAcceptsMedia3Rounding() {
        assertEquals(MpvDirectHdr.Layout.GPU, MpvDirectHdr.layout(false, 3840, 1608, 1920, 804))
        assertEquals(MpvDirectHdr.Layout.DIRECT, MpvDirectHdr.layout(true, 3840, 1608, 1280, 536))
        assertEquals(MpvDirectHdr.Layout.DIRECT, MpvDirectHdr.layout(true, 1920, 1080, 1934, 1080))
    }

    @Test fun nativeOrUnknownSubtitleNeedsGpuCompositing() {
        assertTrue(MpvDirectHdr.allowsCaption(emptyList(), true))
        assertTrue(MpvDirectHdr.allowsCaption(listOf("subrip"), false))
        assertFalse(MpvDirectHdr.allowsCaption(listOf("hdmv_pgs_subtitle"), true))
        assertFalse(MpvDirectHdr.allowsCaption(listOf("newcodec"), false))
    }

    @Test fun failureRestoresCopyDecoderAndGpuOnlyOnceForThisMovie() {
        val events = mutableListOf<String>()
        val output = MpvDirectHdrOutput("mediacodec-copy", { key, value -> events += "$key=$value" }, { events += "reset-egl" })
        output.enter()
        output.enter()
        output.leave(attached = true, failed = true)
        output.enter()
        assertEquals(listOf("vo=null", "reset-egl", "hwdec=mediacodec", "vo=mediacodec_embed",
            "vo=null", "hwdec=mediacodec-copy", "vo=gpu"), events)
        assertFalse(output.active)
        assertTrue(output.rejected)
        output.newSource()
        output.enter()
        assertTrue(output.active)
        events.clear()
        output.leave(attached = false, failed = false)
        assertEquals(listOf("vo=null", "hwdec=mediacodec-copy"), events)
        assertFalse(output.rejected)
    }
}
