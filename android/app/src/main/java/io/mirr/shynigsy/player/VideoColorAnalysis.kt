package io.mirr.shynigsy.player

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A bounded, one-time video adjustment. No frame, title or account data is retained. */
internal data class VideoColorAdjustment(val brightness: Int = 0, val contrast: Int = 0,
    val saturation: Int = 0)

/** Only these two results are retained for the current video, never its sample pixels. */
internal data class VideoColorLevels(val weak: VideoColorAdjustment, val standard: VideoColorAdjustment) {
    fun forLevel(level: Int): VideoColorAdjustment = when (level) {
        1 -> weak
        2 -> standard
        else -> VideoColorAdjustment()
    }
}

/**
 * Consumes a few small SDR samples before its adjustment is applied, then locks the result.
 * The host owns timing/cropping and must never feed already auto-corrected frames back here.
 * This estimates broad brightness/chroma differences; it does not identify an artistic look
 * or guess a white point. Dominantly tinted and low-information samples are ignored.
 */
internal class VideoColorNormalizer(level: Int) {
    private val level = level.coerceIn(0, 2)
    private val samples = mutableListOf<VideoColorSample>()
    var levels: VideoColorLevels? = null
        private set
    var adjustment: VideoColorAdjustment = VideoColorAdjustment()
        private set
    var complete: Boolean = this.level == 0
        private set
    var attempts: Int = 0
        private set
    val acceptedSamples: Int get() = samples.size
    val insufficient: Boolean get() = complete && level > 0 && acceptedSamples < REQUIRED_SAMPLES

    /** Returns true only when this offer reaches the terminal state. RGB or ARGB input is accepted. */
    fun offer(pixels: IntArray, device: DeviceColorCalibration): Boolean {
        if (complete) return false
        attempts++
        val inverse = invertColorMatrix(deviceColorMatrix(device))
        if (inverse != null) analyzeVideoColorSample(pixels, inverse)?.let(samples::add)
        return finishIfReady()
    }

    /** Count a missing/invalid surface without waiting indefinitely for a useful frame. */
    fun failSample(): Boolean {
        if (complete) return false
        attempts++
        return finishIfReady()
    }

    private fun finishIfReady(): Boolean {
        if (samples.size >= REQUIRED_SAMPLES) {
            val measured = VideoColorLevels(deriveVideoColorAdjustment(samples, 1),
                deriveVideoColorAdjustment(samples, 2))
            levels = measured
            adjustment = measured.forLevel(level)
            complete = true
        } else if (attempts >= MAX_ATTEMPTS) {
            complete = true
            adjustment = VideoColorAdjustment()
        }
        return complete
    }

    private companion object {
        const val REQUIRED_SAMPLES = 3
        const val MAX_ATTEMPTS = 8
    }
}

private data class VideoColorSample(val midpoint: Double, val chroma: Double, val grayFraction: Double)

private fun analyzeVideoColorSample(pixels: IntArray, inverse: FloatArray): VideoColorSample? {
    if (pixels.size !in 32..16_384) return null
    val lumas = DoubleArray(pixels.size)
    var count = 0
    var redSum = 0.0; var greenSum = 0.0; var blueSum = 0.0
    var saturationSum = 0.0; var grayPixels = 0
    var redDominant = 0; var greenDominant = 0; var blueDominant = 0
    for (pixel in pixels) {
        val inputRed = ((pixel ushr 16) and 255) / 255.0
        val inputGreen = ((pixel ushr 8) and 255) / 255.0
        val inputBlue = (pixel and 255) / 255.0
        // A clipped output cannot be restored by the inverse display transform.
        if (max(inputRed, max(inputGreen, inputBlue)) >= .995 ||
            max(inputRed, max(inputGreen, inputBlue)) <= .025) continue
        val red = inverse[0] * inputRed + inverse[4] * inputGreen + inverse[8] * inputBlue + inverse[12]
        val green = inverse[1] * inputRed + inverse[5] * inputGreen + inverse[9] * inputBlue + inverse[13]
        val blue = inverse[2] * inputRed + inverse[6] * inputGreen + inverse[10] * inputBlue + inverse[14]
        if (!red.isFinite() || !green.isFinite() || !blue.isFinite() ||
            min(red, min(green, blue)) < 0.0 || max(red, max(green, blue)) > 1.0) continue
        val luma = .2126 * red + .7152 * green + .0722 * blue
        if (luma !in .035.. .965) continue
        val peak = max(red, max(green, blue))
        val low = min(red, min(green, blue))
        val saturation = (peak - low) / max(peak, .001)
        if (saturation < .08) grayPixels++
        if (saturation > .2) {
            if (red > green + .04 && red > blue + .04) redDominant++
            if (green > red + .04 && green > blue + .04) greenDominant++
            if (blue > red + .04 && blue > green + .04) blueDominant++
        }
        lumas[count++] = luma
        redSum += red; greenSum += green; blueSum += blue
        saturationSum += saturation
    }
    if (count < max(24, pixels.size / 3)) return null
    val mean = (.2126 * redSum + .7152 * greenSum + .0722 * blueSum) / count
    if (mean !in .12.. .86) return null
    var variance = 0.0
    for (index in 0 until count) variance += (lumas[index] - mean) * (lumas[index] - mean)
    if (sqrt(variance / count) < .04) return null
    // Avoid neutralizing sunsets, underwater shots, concert lighting and single-color cards.
    val channelMeanSpan = (max(redSum, max(greenSum, blueSum)) - min(redSum, min(greenSum, blueSum))) / count
    val dominantFraction = max(redDominant, max(greenDominant, blueDominant)).toDouble() / count
    if (channelMeanSpan > .15 || dominantFraction > .72) return null
    val sorted = lumas.copyOf(count).apply { sort() }
    fun percentile(fraction: Double): Double = sorted[((count - 1) * fraction).roundToInt()]
    val span = percentile(.9) - percentile(.1)
    if (span < .12) return null
    return VideoColorSample(percentile(.5), saturationSum / count, grayPixels.toDouble() / count)
}

private fun deriveVideoColorAdjustment(samples: List<VideoColorSample>, level: Int): VideoColorAdjustment {
    val midpoint = samples.map { it.midpoint }.average()
    val chroma = samples.map { it.chroma }.average()
    val gray = samples.map { it.grayFraction }.average()
    val maximumBrightness = if (level == 1) 3 else 6
    val maximumSaturation = if (level == 1) 6 else 12
    val strength = if (level == 1) .5 else 1.0
    // Broad dead bands leave already-balanced sources alone and keep intentional looks recognizable.
    val brightness = when {
        midpoint < .36 -> (.40 - midpoint) * 30.0 * strength
        midpoint > .56 -> (.52 - midpoint) * 30.0 * strength
        else -> 0.0
    }.roundToInt().coerceIn(-maximumBrightness, maximumBrightness)
    // MPV and Exo use different user-look contrast curves. Leave automatic contrast neutral;
    // explicit device calibration has its own identical affine matrix in both engines.
    // Grayscale material must remain grayscale; no auto white-balance or channel-specific gain.
    val saturation = when {
        gray > .65 || chroma < .035 -> 0.0
        chroma < .16 -> (.20 - chroma) * 60.0 * strength
        chroma > .40 -> (.34 - chroma) * 60.0 * strength
        else -> 0.0
    }.roundToInt().coerceIn(-maximumSaturation, maximumSaturation)
    return VideoColorAdjustment(brightness = brightness, contrast = 0, saturation = saturation)
}
