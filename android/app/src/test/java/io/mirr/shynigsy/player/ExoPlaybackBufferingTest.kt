package io.mirr.shynigsy.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import org.junit.Assert.*
import org.junit.Test

class ExoPlaybackBufferingTest {
    @Test fun directStreamingCanStartAtHalfASecondWithoutReducingRecoveryOrReadAhead() {
        val control = exoPlaybackLoadControl(fastOriginal = true).also { it.onPrepared(PlayerId.UNSET) }
        assertFalse(control.shouldStartPlayback(parameters(499_999)))
        assertTrue(control.shouldStartPlayback(parameters(500_000)))
        assertFalse(control.shouldStartPlayback(parameters(999_998, speed = 2f)))
        assertTrue(control.shouldStartPlayback(parameters(1_000_000, speed = 2f)))
        assertFalse(control.shouldStartPlayback(parameters(1_999_999, rebuffering = true)))
        assertTrue(control.shouldStartPlayback(parameters(2_000_000, rebuffering = true)))
        assertTrue(control.shouldContinueLoading(parameters(49_999_999)))
    }

    @Test fun startsAt750MillisecondsWithoutWaitingForTheOldOneSecondThreshold() {
        val control = prepared()
        assertFalse(control.shouldStartPlayback(parameters(749_999)))
        assertTrue(control.shouldStartPlayback(parameters(750_000)))
        val defaults = DefaultLoadControl.Builder().build().also { it.onPrepared(PlayerId.UNSET) }
        assertFalse(defaults.shouldStartPlayback(parameters(750_000)))
        assertTrue(defaults.shouldStartPlayback(parameters(1_000_000)))
    }

    @Test fun starvationStillRequiresTwoSecondsRatherThanTheStartupThreshold() {
        val control = prepared()
        assertFalse(control.shouldStartPlayback(parameters(750_000, rebuffering = true)))
        assertFalse(control.shouldStartPlayback(parameters(1_999_999, rebuffering = true)))
        assertTrue(control.shouldStartPlayback(parameters(2_000_000, rebuffering = true)))
    }

    @Test fun speedUsesPlayoutTimeForBothStartupAndRecovery() {
        val control = prepared()
        assertFalse(control.shouldStartPlayback(parameters(1_499_998, speed = 2f)))
        assertTrue(control.shouldStartPlayback(parameters(1_500_000, speed = 2f)))
        assertFalse(control.shouldStartPlayback(parameters(3_999_998, speed = 2f, rebuffering = true)))
        assertTrue(control.shouldStartPlayback(parameters(4_000_000, speed = 2f, rebuffering = true)))
        assertTrue(control.shouldStartPlayback(parameters(375_000, speed = .5f)))
    }

    @Test fun loadingContinuesAfterStartupUntilTheExistingFiftySecondHeadroom() {
        val control = prepared()
        assertTrue(control.shouldContinueLoading(parameters(750_000)))
        assertTrue(control.shouldContinueLoading(parameters(49_999_999)))
        assertFalse(control.shouldContinueLoading(parameters(50_000_000)))
        assertTrue(control.shouldContinueLoading(parameters(49_000_000)))
    }

    @Test fun byteLimitStillStopsLoadingAndPermitsPlaybackWithoutRequiringMoreBytes() {
        val control = prepared()
        assertFalse(control.shouldStartPlayback(parameters(600_000)))
        val allocator = control.getAllocator(PlayerId.UNSET)
        val count = (DefaultLoadControl.DEFAULT_MIN_BUFFER_SIZE + allocator.individualAllocationLength - 1) /
            allocator.individualAllocationLength
        val allocations = List(count) { allocator.allocate() }
        try {
            assertTrue(control.shouldStartPlayback(parameters(600_000)))
            assertFalse(control.shouldContinueLoading(parameters(600_000)))
        } finally {
            allocations.forEach(allocator::release)
            control.onReleased(PlayerId.UNSET)
        }
    }

    @Test fun liveOffsetCapIsStillHandledByMedia3() {
        val control = prepared()
        assertFalse(control.shouldStartPlayback(parameters(499_999, liveOffsetUs = 1_000_000)))
        assertTrue(control.shouldStartPlayback(parameters(500_000, liveOffsetUs = 1_000_000)))
    }

    private fun prepared() = exoPlaybackLoadControl().also { it.onPrepared(PlayerId.UNSET) }

    private fun parameters(bufferUs: Long, speed: Float = 1f, rebuffering: Boolean = false,
        liveOffsetUs: Long = C.TIME_UNSET) = LoadControl.Parameters(
        PlayerId.UNSET, streamingTimeline, MediaPeriodId("period"), 0, bufferUs,
        speed, true, rebuffering, liveOffsetUs, C.TIME_UNSET,
    )

    // A metadata-only media item is classified as streaming by the real LoadControl.
    // It avoids Android Uri/TextUtils stubs while exercising Media3's actual decisions.
    private val streamingTimeline = object : Timeline() {
        override fun getWindowCount() = 1
        override fun getPeriodCount() = 1
        override fun getIndexOfPeriod(uid: Any) = if (uid == "period") 0 else C.INDEX_UNSET
        override fun getUidOfPeriod(periodIndex: Int): Any = "period"
        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window =
            window.set("window", MediaItem.EMPTY, null, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET,
                true, false, null, 0, 60_000_000, 0, 0, 0)
        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
            period.set("period", "period", 0, 60_000_000, 0)
    }
}
