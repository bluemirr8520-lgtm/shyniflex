package io.mirr.shynigsy.player

import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class VideoColorAnalysisTest {
    @Test fun liveWeakStandardAndOffReuseTheSameUncorrectedSamples() {
        for (initial in 1..2) {
            val pixels = ramp(.08, .37)
            val run = VideoColorNormalizer(initial)
            repeat(2) { run.offer(pixels, DeviceColorCalibration()) }
            assertNull(run.levels)
            assertTrue(run.offer(pixels, DeviceColorCalibration()))
            val measured = requireNotNull(run.levels)
            assertEquals(run.adjustment, measured.forLevel(initial))
            assertEquals(result(pixels, 1), measured.forLevel(1))
            assertEquals(result(pixels, 2), measured.forLevel(2))
            assertTrue(measured.standard.brightness > measured.weak.brightness)
            assertEquals(VideoColorAdjustment(), measured.forLevel(0))
            assertEquals(VideoColorAdjustment(), measured.forLevel(3))
            assertFalse(run.offer(ramp(.52, .91), DeviceColorCalibration()))
            assertSame(measured, run.levels)
            assertEquals(3, run.attempts)
        }
    }

    @Test fun rejectedLiveScenesNeverBecomeAReusableCorrection() {
        val run = VideoColorNormalizer(2)
        repeat(12) { run.offer(IntArray(128), DeviceColorCalibration()) }
        assertTrue(run.complete && run.insufficient)
        assertNull(run.levels)
        assertNull(VideoColorNormalizer(0).levels)
        assertNull(VideoColorNormalizer(1).levels)
    }

    private fun rgb(red: Double, green: Double = red, blue: Double = red): Int =
        (255 shl 24) or ((red.coerceIn(0.0, 1.0) * 255).roundToInt() shl 16) or
            ((green.coerceIn(0.0, 1.0) * 255).roundToInt() shl 8) or (blue.coerceIn(0.0, 1.0) * 255).roundToInt()

    private fun ramp(low: Double, high: Double): IntArray = IntArray(512) { i ->
        rgb(low + (high - low) * (i % 64) / 63.0)
    }

    private fun result(pixels: IntArray, level: Int = 2, device: DeviceColorCalibration = DeviceColorCalibration()): VideoColorAdjustment {
        val normalizer = VideoColorNormalizer(level)
        repeat(3) { normalizer.offer(pixels, device) }
        assertTrue(normalizer.complete)
        assertFalse(normalizer.insufficient)
        return normalizer.adjustment
    }

    @Test fun threeUsefulSamplesLockOneCorrectionAndLaterFramesCannotPumpItsColors() {
        val normalizer = VideoColorNormalizer(2)
        val pixels = ramp(.10, .50)
        assertFalse(normalizer.offer(pixels, DeviceColorCalibration()))
        assertFalse(normalizer.offer(pixels, DeviceColorCalibration()))
        assertEquals(VideoColorAdjustment(), normalizer.adjustment)
        assertTrue(normalizer.offer(pixels, DeviceColorCalibration()))
        assertEquals(3, normalizer.acceptedSamples)
        assertEquals(3, normalizer.attempts)
        val locked = normalizer.adjustment
        assertTrue(locked.brightness > 0)
        assertFalse(normalizer.offer(ramp(.5, .9), DeviceColorCalibration()))
        assertFalse(normalizer.failSample())
        assertEquals(locked, normalizer.adjustment)
        assertEquals(3, normalizer.attempts)
    }

    @Test fun lowAndHighExposureMoveTowardTheMiddleWithoutExceedingStrengthLimits() {
        val dark = ramp(.06, .36)
        val bright = ramp(.60, .94)
        for (level in 1..2) {
            val maxBrightness = if (level == 1) 3 else 6
            val maxSaturation = if (level == 1) 6 else 12
            val low = result(dark, level)
            val high = result(bright, level)
            assertTrue(low.brightness in 1..maxBrightness)
            assertTrue(high.brightness in -maxBrightness..-1)
            for (adjustment in listOf(low, high)) {
                assertEquals("Automatic matching must not use engine-specific contrast curves", 0, adjustment.contrast)
                assertTrue(abs(adjustment.saturation) <= maxSaturation)
                assertEquals("Gray material must not acquire saturation", 0, adjustment.saturation)
            }
        }
        assertTrue(result(dark, 2).brightness >= result(dark, 1).brightness)
        assertEquals(VideoColorAdjustment(), result(ramp(.2, .8)))
    }

    @Test fun blackBarsAndClippedPixelsDoNotDriveTheCorrection() {
        val source = ramp(.10, .50)
        val mixed = source + IntArray(64) { rgb(0.0) } + IntArray(64) { rgb(1.0) }
        assertEquals(result(source), result(mixed))
    }

    @Test fun blackWhiteFlatAndStronglyTintedScenesEndWithoutInventingACorrection() {
        val tinted = IntArray(512) { i ->
            val light = .20 + .50 * (i % 64) / 63.0
            rgb(light + .18, light * .55, light * .35)
        }
        for (pixels in listOf(IntArray(512) { rgb(0.0) }, IntArray(512) { rgb(1.0) },
                IntArray(512) { rgb(.4) }, tinted, IntArray(0), IntArray(16_385))) {
            val normalizer = VideoColorNormalizer(2)
            repeat(7) { assertFalse(normalizer.offer(pixels, DeviceColorCalibration())) }
            assertTrue(normalizer.offer(pixels, DeviceColorCalibration()))
            assertTrue(normalizer.complete)
            assertTrue(normalizer.insufficient)
            assertEquals(0, normalizer.acceptedSamples)
            assertEquals(8, normalizer.attempts)
            assertEquals(VideoColorAdjustment(), normalizer.adjustment)
        }
    }

    @Test fun missingFramesCountTowardTheLimitAndTwoSamplesAreNotEnough() {
        val normalizer = VideoColorNormalizer(1)
        repeat(2) { assertFalse(normalizer.offer(ramp(.1, .5), DeviceColorCalibration())) }
        repeat(5) { assertFalse(normalizer.failSample()) }
        assertTrue(normalizer.failSample())
        assertTrue(normalizer.insufficient)
        assertEquals(2, normalizer.acceptedSamples)
        assertEquals(VideoColorAdjustment(), normalizer.adjustment)
        assertFalse(normalizer.failSample())
        assertEquals(8, normalizer.attempts)
    }

    @Test fun deviceCompensationIsRemovedBeforeComputingVideoStatistics() {
        val original = ramp(.13, .53)
        val device = DeviceColorCalibration(2, 3, 6, 10, -4)
        val matrix = deviceColorMatrix(device)
        val displayed = original.map { pixel ->
            val transformed = applyColorMatrix(matrix, ((pixel ushr 16) and 255) / 255f,
                ((pixel ushr 8) and 255) / 255f, (pixel and 255) / 255f)
            rgb(transformed[0].toDouble(), transformed[1].toDouble(), transformed[2].toDouble())
        }.toIntArray()
        val expected = result(original)
        val actual = result(displayed, device = device)
        assertTrue(abs(expected.brightness - actual.brightness) <= 1)
        assertEquals(0, actual.contrast)
        assertEquals(expected.saturation, actual.saturation)
    }

    @Test fun saturationCorrectionIsBoundedAndNeverGuessesAWhiteBalance() {
        val rich = IntArray(768) { i ->
            val peak = .45 + .35 * (i % 64) / 63.0
            val low = peak * .35
            when ((i / 64) % 3) { 0 -> rgb(peak, low, low); 1 -> rgb(low, peak, low); else -> rgb(low, low, peak) }
        }
        val adjusted = result(rich)
        assertTrue(adjusted.saturation in -12..-1)
        assertTrue(abs(adjusted.brightness) <= 6)
        assertEquals(0, adjusted.contrast)
        val disabled = VideoColorNormalizer(0)
        assertTrue(disabled.complete)
        assertFalse(disabled.offer(rich, DeviceColorCalibration()))
        assertFalse(disabled.failSample())
        assertEquals(0, disabled.attempts)
        assertEquals(VideoColorAdjustment(), disabled.adjustment)
    }
}
