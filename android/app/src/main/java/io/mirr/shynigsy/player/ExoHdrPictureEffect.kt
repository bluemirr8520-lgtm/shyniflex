package io.mirr.shynigsy.player

import kotlin.math.pow

/** Immutable slider snapshot shared with the GL thread. No device calibration or SDR presets here. */
internal data class ExoHdrControls(val exposure: Float, val contrast: Float, val saturation: Float,
    val sharpness: Float, val denoise: Float = 0f) {
    val adjusted get() = exposure != 1f || contrast != 0f || saturation != 1f || sharpness != 0f || denoise != 0f
}

internal fun exoHdrControls(settings: PictureSettings) = ExoHdrControls(
    exposure = 2f.pow(settings.brightness.coerceIn(-50, 50) / 50f),
    contrast = settings.contrast.coerceIn(CONTRAST_RANGE) / 100f,
    saturation = 1f + settings.saturation.coerceIn(-100, 100) / 100f,
    sharpness = settings.sharpness.coerceIn(SHARPNESS_RANGE) / SHARPNESS_RANGE.last.toFloat(),
    denoise = when (settings.darkNoise.coerceIn(0, 2)) {
        1 -> 0.45f
        2 -> 0.8f
        else -> 0f
    },
)

// Media3's HDR working texture is linear BT.2020. PQ has ten times HLG's peak headroom.
// Keep the existing automatic midtone lift independent of manual controls.
internal fun exoHdrCorrectionGlsl(hlg: Boolean) = """
uniform vec2 uStep;
uniform float uExposure;
uniform float uContrast;
uniform float uSaturation;
uniform float uSharpness;
uniform float uDenoise;
const vec3 LUMA = vec3(0.2627, 0.6780, 0.0593);
const float PIVOT = ${if (hlg) "0.18" else "0.05"};
const float PEAK = ${if (hlg) "1.0" else "10.0"};
// Approximate a small code-value difference in linear light. HLG has a steeper
// transfer curve in the midrange and needs a narrower relative threshold.
const float NOISE_SLOPE = ${if (hlg) "0.14" else "0.22"};
${HDR_DENOISE_GLSL}
vec3 adjustHdrPicture(vec3 source) {
    if (uExposure == 1.0 && uContrast == 0.0 && uSaturation == 1.0 && uSharpness == 0.0 && uDenoise == 0.0) {
        return source;
    }
    vec3 rgb = max(source, vec3(0.0));
    float y = dot(rgb, LUMA);
    float sharpGain = 1.0;
    if (uSharpness > 0.0 || uDenoise > 0.0) {
        vec2 dx = vec2(uStep.x, 0.0);
        vec2 dy = vec2(0.0, uStep.y);
        vec3 north = texture2D(uTexSampler, vTexSamplingCoord + dy).rgb;
        vec3 south = texture2D(uTexSampler, vTexSamplingCoord - dy).rgb;
        vec3 west = texture2D(uTexSampler, vTexSamplingCoord - dx).rgb;
        vec3 east = texture2D(uTexSampler, vTexSamplingCoord + dx).rgb;
        float threshold = 0.0006 + NOISE_SLOPE * y;
        if (uDenoise > 0.0) {
            rgb = max(denoiseHdr(rgb, north, south, west, east, uDenoise, threshold), vec3(0.0));
            y = dot(rgb, LUMA);
        }
        if (uSharpness > 0.0) {
            float mean = 0.25 * dot(north + south + west + east, LUMA);
            float delta = y - mean;
            // Do not sharpen residual noise inside the denoiser's low-contrast band.
            float edge = uDenoise > 0.0 ? smoothstep(threshold, 2.0 * threshold, abs(delta)) : 1.0;
            float detail = delta / (0.004 + y + max(mean, 0.0));
            sharpGain += uSharpness * edge * clamp(detail, -0.15, 0.15)
                * (1.0 - smoothstep(0.2, 0.7, abs(detail)));
        }
    }
    float gain = uExposure * (1.0 + uContrast * (y - PIVOT) / (y + PIVOT)) * sharpGain;
    vec3 adjusted = rgb;
    if (uSaturation != 1.0) {
        // Keep colors in gamut at the dark end before Media3's fractional power transfer.
        float lowest = min(rgb.r, min(rgb.g, rgb.b));
        float sat = min(uSaturation, y / max(y - lowest, 0.0000001));
        adjusted = max(vec3(y) + (rgb - vec3(y)) * sat, vec3(0.0));
    }
    adjusted *= gain;
    float originalMax = max(rgb.r, max(rgb.g, rgb.b));
    float nextMax = max(adjusted.r, max(adjusted.g, adjusted.b));
    if (nextMax > originalMax) {
        float extra = nextMax - originalMax;
        float room = max(PEAK - originalMax, 0.0);
        float target = originalMax + extra * room / max(room + extra, 0.0000001);
        adjusted *= target / max(nextMax, 0.0000001);
    }
    return adjusted;
}
"""
