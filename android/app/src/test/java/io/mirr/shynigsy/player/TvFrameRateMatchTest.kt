package io.mirr.shynigsy.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TvFrameRateMatchTest {
    private val normal = TvRateMode(16, 3840, 2160, 59.94006f)
    private val ntsc = normal.copy(id = 2, hz = 23.976025f)
    private val film = normal.copy(id = 9, hz = 24.000002f)
    private val pal = normal.copy(id = 8, hz = 25f)
    private val sixty = normal.copy(id = 14, hz = 60f)
    private val modes = listOf(normal, film, ntsc, sixty, pal)

    @Test fun fractionalFilmAndIntegerFilmUseDifferentModesWithoutChangingResolution() {
        assertEquals(ntsc, selectTvRateMode(normal, modes, 24000.0 / 1001, 1f))
        assertEquals(ntsc, selectTvRateMode(normal, modes, 23.98, 1f))
        assertEquals(film, selectTvRateMode(normal, modes, 24.0, 1f))
        assertEquals(pal, selectTvRateMode(normal, modes, 25.0, 1f))
        assertNull(selectTvRateMode(normal, listOf(film, ntsc.copy(width = 1920, height = 1080)), 23.976, 1f))
        assertNull(selectTvRateMode(normal, listOf(ntsc), 24.0, 1f))
    }

    @Test fun prefersAlreadyEvenCadenceAndHandlesPlaybackSpeedAndMultiples() {
        val high = normal.copy(id = 21, hz = 120f)
        assertEquals(high, selectTvRateMode(high, modes, 24.0, 1f))
        assertEquals(normal, selectTvRateMode(normal, modes, 30000.0 / 1001, 1f))
        assertEquals(sixty, selectTvRateMode(normal, modes, 30.0, 1f))
        assertEquals(sixty, selectTvRateMode(normal, modes, 24.0, 1.25f))
        assertEquals(film, selectTvRateMode(normal, modes + high, 24.0, 1f))
        assertEquals(high, selectTvRateMode(normal, listOf(high), 24.0, 1f))
        assertNull(selectTvRateMode(normal, modes, 24.0, 1.5f))
        for (rate in listOf(null, 0.0, -24.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertNull(selectTvRateMode(normal, modes, rate, 1f))
        }
    }

    @Test fun requiresStableSamplesAndNeverClaimsSuccessIfAndroidIgnoredAMode() {
        val policy = TvRatePolicy()
        assertNull(policy.sample(0, 0, normal, ntsc))
        assertNull(policy.sample(500, 0, normal, film))
        policy.interrupt()
        assertNull(policy.sample(1_000, 0, normal, ntsc))
        assertNull(policy.sample(1_499, 0, normal, ntsc))
        assertEquals(ntsc.id, policy.sample(1_500, 0, normal, ntsc))
        assertNull(policy.sample(7_000, ntsc.id, normal, ntsc))
        assertNull(policy.matchedHz)
        assertEquals(0, policy.clear(ntsc.id))
        assertNull(policy.clear(0))
    }

    @Test fun holdsThroughPauseBufferingAndEpisodeGapsThenSwitchesDirectlyOrRestores() {
        val policy = TvRatePolicy()
        assertNull(policy.sample(0, normal.id, normal, ntsc))
        assertEquals(ntsc.id, policy.sample(500, normal.id, normal, ntsc))
        assertNull(policy.sample(1_000, ntsc.id, ntsc, ntsc))
        assertEquals(ntsc.hz, policy.matchedHz)
        policy.interrupt()
        assertNull(policy.sample(4_000, ntsc.id, ntsc, ntsc))
        policy.interrupt(changingSource = true)
        assertNull(policy.matchedHz)
        assertNull(policy.sample(6_000, ntsc.id, ntsc, ntsc))
        assertEquals(ntsc.hz, policy.matchedHz)
        policy.interrupt(changingSource = true)
        assertNull(policy.sample(8_000, ntsc.id, ntsc, pal))
        assertEquals(pal.id, policy.sample(8_500, ntsc.id, ntsc, pal))
        assertNull(policy.sample(9_000, pal.id, pal, pal))
        assertEquals(pal.hz, policy.matchedHz)
        assertNull(policy.sample(12_000, pal.id, pal, null))
        assertEquals(normal.id, policy.sample(12_500, pal.id, pal, null))
        assertNull(policy.clear(normal.id))
    }

    @Test fun leavingPlaybackRestoresPreviousPreferenceOnlyWhenStillOwned() {
        val policy = TvRatePolicy()
        assertNull(policy.sample(0, sixty.id, normal, film))
        assertEquals(film.id, policy.sample(500, sixty.id, normal, film))
        assertEquals(sixty.id, policy.clear(film.id))
        assertNull(policy.sample(1_000, 0, normal, ntsc))
        assertEquals(ntsc.id, policy.sample(1_500, 0, normal, ntsc))
        assertNull(policy.clear(pal.id))
        assertNull(policy.sample(2_000, pal.id, pal, pal))
        assertNull(policy.clear(pal.id))
    }
}
