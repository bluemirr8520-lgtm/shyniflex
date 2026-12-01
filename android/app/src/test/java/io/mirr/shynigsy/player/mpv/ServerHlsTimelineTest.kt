package io.mirr.shynigsy.player.mpv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerHlsTimelineTest {
    @Test fun sourceClockAndBufferRetainTheFixedServerOrigin() {
        val timeline = ServerHlsTimeline(100_000, 30_000)
        assertEquals(30_000L, timeline.sourcePosition(0))
        assertEquals(35_000L, timeline.sourcePosition(5_000))
        assertEquals(47_000L, timeline.bufferedPosition(5_000, 12_000))
        assertEquals(100_000L, timeline.duration())
        assertEquals(30_000L, timeline.streamStartPositionMs)
    }

    @Test fun growingPlaylistCannotSupplyAFalseMovieDuration() {
        val timeline = ServerHlsTimeline(0, 30_000)
        assertNull(timeline.duration())
        assertEquals(35_000L, timeline.sourcePosition(5_000))
    }

    @Test fun sourceBoundsAndOverflowDoNotInventCompletionBeforeTheSourceEnd() {
        val timeline = ServerHlsTimeline(100_000, 30_000)
        assertEquals(0L, timeline.clamp(-1))
        assertEquals(100_000L, timeline.clamp(Long.MAX_VALUE))
        assertEquals(100_000L, timeline.sourcePosition(70_000))
        assertEquals(100_000L, timeline.bufferedPosition(50_000, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, ServerHlsTimeline(0, Long.MAX_VALUE - 1).sourcePosition(20))
    }

    @Test fun earlyPlaylistEndCannotMarkTheUnplayedSourceTailCompleted() {
        val timeline = ServerHlsTimeline(100_000, 30_000)
        assertFalse(timeline.acceptsEof(35_000))
        assertFalse(timeline.acceptsEof(95_000))
        assertTrue(timeline.acceptsEof(99_500))
    }
}
