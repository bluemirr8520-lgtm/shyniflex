package io.mirr.shynigsy.player

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test

class HdrMidtonesTest {
    @Test fun manualZeroIsDistinctFromAutoAndCannotPromoteAnUnsupportedScreen() {
        val auto = HdrMidtones.Profile(24)
        assertSame(auto, HdrMidtones.withOverride(auto, null))
        assertSame(auto, HdrMidtones.withOverride(auto, -1))
        assertSame(auto, HdrMidtones.withOverride(auto, 41))
        assertEquals(0.0, HdrMidtones.withOverride(auto, 0).logGain, 0.0)
        assertEquals(40, HdrMidtones.withOverride(auto, 40).gainPercent)
        assertNull(HdrMidtones.profile(false, 500f)?.let { HdrMidtones.withOverride(it, 25) })
        assertEquals(HdrMidtones.linearGlsl(auto),
            HdrMidtones.linearUniformGlsl().replace("uMidtoneLogGain", auto.logGain.toString()))
    }

    @Test fun onlyHdr10DisplaysReceiveBoundedGainAndMissingPeakIsSafe() {
        assertNull(HdrMidtones.profile(false, 500f))
        assertNull(HdrMidtones.forDisplay(null))
        for (invalid in listOf(-1f, 0f, 10_001f, Float.POSITIVE_INFINITY, Float.NaN)) {
            assertEquals(24, HdrMidtones.profile(true, invalid)?.gainPercent)
        }
        assertEquals(30, HdrMidtones.profile(true, 400f)?.gainPercent)
        assertEquals(24, HdrMidtones.profile(true, 700f)?.gainPercent)
        assertEquals(20, HdrMidtones.profile(true, 1000f)?.gainPercent)
    }

    @Test fun dynamicFormatsCanVetoButNeverOptInByCodecName() {
        for (name in listOf("DV", "DoVi", "dvh1.05", "dav1.10", "DVHE", "dva1", "dvav", "Dolby Vision",
            "HEVC HDR10+", "hdr10_plus", "HLG", "SMPTE 2094-40", "HDR Vivid")) {
            assertFalse(name, HdrMidtones.allowsCodec(name))
        }
        for (name in listOf(null, "hevc", "hvc1", "av01", "video/avc", "hevc HDR10"))
            assertTrue(HdrMidtones.allowsCodec(name))
    }

    // Independent ST 2084 reference in normalized linear BT.2020 (1.0 = 10000 nits).
    private fun linear(pq: Double): Double {
        val p = pq.pow(32.0 / 2523)
        return (max(0.0, p - 3424.0 / 4096) / (2413.0 / 128 - 2392.0 / 128 * p)).pow(16384.0 / 2610)
    }

    private fun encode(linear: Double): Double {
        val p = linear.pow(2610.0 / 16384)
        return ((3424.0 / 4096 + 2413.0 / 128 * p) / (1.0 + 2392.0 / 128 * p)).pow(2523.0 / 32)
    }

    private fun smooth(a: Double, b: Double, value: Double): Double {
        val x = ((value - a) / (b - a)).coerceIn(0.0, 1.0)
        return x * x * (3.0 - 2.0 * x)
    }

    @Test fun pqAndLinearCurvesPreserveBlacksHighlightsAndColorWithinOneCode() {
        for (gain in HdrMidtones.manualRange) {
            val profile = HdrMidtones.Profile(gain)
            val pq = HdrMidtones.pqGlsl(profile)
            val linearShader = HdrMidtones.linearGlsl(profile)
            assertEquals(pq.substringBefore("vec3 lift"), linearShader.substringBefore("vec3 lift"))
            assertTrue(linearShader.contains("rgb * exp(hdrMidtoneExposure(pq))"))
            val coefficients = Regex("-?[0-9]+[.][0-9]+")
                .findAll(pq.substringAfter("vec3 slope =").substringBefore(";"))
                .map { it.value.toDouble() }.toList()
            assertEquals(5, coefficients.size)
            var previous = -1.0
            for (code in 0..1023) {
                val peak = code / 1023.0
                val amount = profile.logGain * smooth(0.06233687, 0.28239118, peak) *
                    (1.0 - smooth(0.48585677, 0.63828548, peak))
                // Include dim colour components under saturated highlights.
                for (ratio in listOf(1.0, 0.7, 0.25, 0.01, 0.0)) {
                    val x = peak * ratio
                    val slope = coefficients.foldRight(0.0) { c, previousTerm -> (c + previousTerm) * x }
                    val actual = x + amount * slope
                    val expected = encode(linear(x) * exp(amount))
                    assertTrue(abs(actual - expected) < 1.0 / 1023)
                    assertTrue(actual in x..1.0)
                    if (code <= 63 || code >= 653 || x == 0.0) assertEquals(x, actual, 0.0)
                    if (ratio == 1.0) {
                        assertTrue(actual > previous)
                        previous = actual
                        if (code == 400) assertEquals(1.0 + gain / 100.0, linear(actual) / linear(x), 0.01)
                    }
                }
            }
        }
    }
}
