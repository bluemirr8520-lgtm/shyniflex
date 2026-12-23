package io.mirr.shynigsy.player

import org.junit.Assert.*
import org.junit.Test
import io.mirr.shynigsy.player.SpatialLoadMode.*

class SpatialLoadPolicyTest {
    @Test fun estimatesDeviceCapacityAndHandlesMissingInformation() {
        assertEquals(SpatialCapacity.LIMITED, SpatialCapacity.estimate(true, 8192, 8, 34))
        assertEquals(SpatialCapacity.LIMITED, SpatialCapacity.estimate(false, 2048, 4, 0))
        assertEquals(SpatialCapacity.LIMITED, SpatialCapacity.estimate(false, 8192, 2, 0))
        assertEquals(SpatialCapacity.STANDARD, SpatialCapacity.estimate(false, 0, 0, 0))
        assertEquals(SpatialCapacity.STANDARD, SpatialCapacity.estimate(false, 2900, 4, 0))
        assertEquals(SpatialCapacity.HIGH, SpatialCapacity.estimate(false, 4096, 8, 31))
        assertEquals(SpatialCapacity.HIGH, SpatialCapacity.estimate(false, 8192, 8, 0))
    }

    @Test fun spatialBudgetAccountsForResolutionFpsAndSpeed() {
        fun start(capacity: SpatialCapacity, width: Int, height: Int, fps: Double?, speed: Float = 1f) =
            SpatialLoadPolicy(capacity).apply { observe(0, width, height, fps, speed, null) }.mode
        assertEquals(FULL, start(SpatialCapacity.LIMITED, 1280, 720, null))
        assertEquals(LIGHT, start(SpatialCapacity.LIMITED, 1920, 1080, 24.0))
        assertEquals(FULL, start(SpatialCapacity.STANDARD, 1920, 1080, 30.0))
        assertEquals(LIGHT, start(SpatialCapacity.STANDARD, 1920, 1080, 30.0, 2f))
        assertEquals(LIGHT, start(SpatialCapacity.STANDARD, 1080, 1920, 60.0))
        assertEquals(FULL, start(SpatialCapacity.HIGH, 1920, 1080, 60.0))
        assertEquals(LIGHT, start(SpatialCapacity.HIGH, 3840, 2160, 23.976))
        assertEquals(LIGHT, start(SpatialCapacity.STANDARD, 3840, 2160, Double.NaN))
        assertEquals(LIGHT, start(SpatialCapacity.STANDARD, 3840, 2160, -1.0, Float.NaN))
    }

    private val policy = SpatialLoadPolicy(SpatialCapacity.STANDARD)

    @Test fun mpvFirstHookAlreadyMatchesPlaybackBudget() {
        for ((width, height) in listOf(1920 to 1080, 3840 to 2160)) {
            val expected = if (width == 3840) LIGHT else FULL
            assertEquals(expected, policy.initialMode(width, height, 24.0, 1f))
            policy.observe(0, width, height, 24.0, 1f, 0)
            assertEquals(expected, policy.mode)
            assertEquals(expected, policy.initialMode(width, height, null, 1f))
        }
        assertEquals(LIGHT, policy.initialMode(1920, 1080, 30.0, 2f))
        assertEquals(LIGHT, policy.mode)
    }
    private fun sample(seconds: Int, dropped: Long?, scale: Int = 1): SpatialLoadMode {
        policy.observe(seconds * 1000L, 1920 * scale, 1080 * scale, 30.0, 1f, dropped)
        return policy.mode
    }

    @Test fun sustainedDropsBackOffAndRecoverOneStepAtATime() {
        assertEquals(FULL, sample(0, 0))
        assertFalse(policy.due(1999))
        assertTrue(policy.due(2000))
        assertEquals(FULL, sample(2, 4))
        assertEquals(LIGHT, sample(4, 8))
        assertEquals(LIGHT, sample(6, 12))
        assertEquals(BYPASS, sample(8, 16))
        for (s in 10..22 step 2) assertEquals(BYPASS, sample(s, 16))
        for (s in 24..38 step 2) assertEquals(LIGHT, sample(s, 16))
        assertEquals(FULL, sample(40, 16))
    }

    @Test fun seekPauseAndCounterResetsDoNotCountAsSustainedPressure() {
        sample(0, 0)
        sample(2, 4)
        policy.interrupt()
        assertTrue(policy.due(2010))
        assertEquals(FULL, sample(4, 100))
        assertEquals(FULL, sample(6, 104))
        assertEquals(FULL, sample(8, 0))
        assertEquals(FULL, sample(10, 4))
        assertEquals(FULL, sample(12, null))
        assertEquals(FULL, sample(14, 100))
        assertEquals(FULL, sample(16, 104))
        assertEquals(FULL, sample(24, 200))
        assertEquals(FULL, sample(26, 204))
        assertEquals(FULL, sample(28, 205))
        assertEquals(FULL, sample(30, 209))
    }

    @Test fun uhdRecoversOnlyToItsBudgetAndNewFormatStartsFresh() {
        assertEquals(LIGHT, sample(0, 0, 2))
        sample(2, 4, 2)
        assertEquals(BYPASS, sample(4, 8, 2))
        policy.interrupt()
        assertEquals(BYPASS, sample(6, 10, 2))
        for (s in 8..20 step 2) assertEquals(BYPASS, sample(s, 10, 2))
        for (s in 22..50 step 2) assertEquals(LIGHT, sample(s, 10, 2))
        assertEquals(FULL, sample(52, 10))
        assertEquals(LIGHT, sample(54, 10, 2))
        policy.observe(56_000, 0, 0, null, 1f, null)
        assertEquals(FULL, policy.mode)
    }
}
