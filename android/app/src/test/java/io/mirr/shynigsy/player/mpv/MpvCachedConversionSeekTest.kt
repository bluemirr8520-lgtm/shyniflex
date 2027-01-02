package io.mirr.shynigsy.player.mpv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MpvCachedConversionSeekTest {
    private val timeline = ServerConversionTimeline(130_000).apply {
        reopen("https://example.test/video/:/transcode/universal/start.mkv", 60_000)
    }
    private val state = """{"underrun":false,"seekable-ranges":[{"start":1.5,"end":35},{"start":40,"end":70}]}"""

    private fun plan(target: Long, current: Double? = 15.0, snapshot: String? = state) =
        MpvCachedConversionSeek.plan(timeline, target, current, snapshot)

    @Test fun convertsBothDirectionsUsingTheStreamOrigin() {
        assertEquals(MpvCachedConversionSeek(85_000, 25_000), plan(85_000))
        assertEquals(MpvCachedConversionSeek(65_000, 5_000), plan(65_000))
        assertEquals(MpvCachedConversionSeek(115_000, 55_000), plan(115_000, 50.0))
    }

    @Test fun refusesGapsOtherRangesEvictedKeysAndStreamEdges() {
        for (target in listOf(59_000L, 63_499L, 93_001L, 97_000L, 110_000L)) assertNull(plan(target))
        assertNull(plan(72_000, 37.0))
        assertNull(plan(128_000, 50.0))
        assertNull(plan(130_000, 50.0))
        assertNull(MpvCachedConversionSeek.plan(ServerConversionTimeline(0), 85_000, 15.0, state))
    }

    @Test fun missingOrUncertainCacheStateUsesTheServerInstead() {
        for (snapshot in listOf(null, "", "{", "{}", state.replace("false", "true"),
            state.replace("1.5", "null"), state.replace("35", "\"35\""),
            """{"underrun":false,"cache-duration":45}""")) assertNull(plan(85_000, snapshot = snapshot))
        for (clock in listOf(null, Double.NaN, Double.POSITIVE_INFINITY, -1.0)) assertNull(plan(85_000, clock))
    }

    @Test fun checksRestartAgainstTheNativeClockNotTheMovieClock() {
        val pending = requireNotNull(plan(85_000))
        assertTrue(pending.landed(25.02))
        assertFalse(pending.landed(85.0))
        assertFalse(pending.landed(15.0))
        assertFalse(pending.landed(null))
        assertFalse(pending.landed(Double.NaN))
    }
}
