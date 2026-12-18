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

    @Test fun convertedOrMeteredSourcesKeepTheNormalStartupReserve() {
        val control = prepared()
        assertFalse(control.shouldStartPlayback(parameters(999_999)))
        assertTrue(control.shouldStartPlayback(parameters(1_000_000)))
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
