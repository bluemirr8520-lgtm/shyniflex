package io.mirr.shynigsy.player

import kotlin.math.pow

/** Immutable slider snapshot shared with the GL thread. No device calibration or SDR presets here. */
internal data class ExoHdrControls(val exposure: Float, val contrast: Float, val saturation: Float, val sharpness: Float) {
    val adjusted get() = exposure != 1f || contrast != 0f || saturation != 1f || sharpness != 0f
}

internal fun exoHdrControls(settings: PictureSettings) = ExoHdrControls(
    exposure = 2f.pow(settings.brightness.coerceIn(-50, 50) / 50f),
    contrast = settings.contrast.coerceIn(CONTRAST_RANGE) / 100f,
    saturation = 1f + settings.saturation.coerceIn(-100, 100) / 100f,
    sharpness = settings.sharpness.coerceIn(SHARPNESS_RANGE) / SHARPNESS_RANGE.last.toFloat(),
)

// Media3's HDR working texture is linear BT.2020. PQ has ten times HLG's peak headroom.
// Keep the existing automatic midtone lift independent of the four manual controls.
internal fun exoHdrCorrectionGlsl(hlg: Boolean) = """
uniform vec2 uStep;
uniform float uExposure;
uniform float uContrast;
uniform float uSaturation;
uniform float uSharpness;
const vec3 LUMA = vec3(0.2627, 0.6780, 0.0593);
const float PIVOT = ${if (hlg) "0.18" else "0.05"};
const float PEAK = ${if (hlg) "1.0" else "10.0"};
float lumaAt(vec2 offset) {
    return dot(texture2D(uTexSampler, vTexSamplingCoord + offset).rgb, LUMA);
}
vec3 adjustHdrPicture(vec3 source) {
    if (uExposure == 1.0 && uContrast == 0.0 && uSaturation == 1.0 && uSharpness == 0.0) {
        return source;
    }
    vec3 rgb = max(source, vec3(0.0));
    float y = dot(rgb, LUMA);
    float gain = uExposure;
    gain *= 1.0 + uContrast * (y - PIVOT) / (y + PIVOT);
    if (uSharpness > 0.0) {
        vec2 dx = vec2(uStep.x, 0.0);
        vec2 dy = vec2(0.0, uStep.y);
        float mean = 0.25 * (lumaAt(dx) + lumaAt(-dx) + lumaAt(dy) + lumaAt(-dy));
        // Bound local gain and suppress halos at strong edges and noise near black.
        float detail = (y - mean) / (0.004 + y + max(mean, 0.0));
        gain *= 1.0 + uSharpness * clamp(detail, -0.15, 0.15) * (1.0 - smoothstep(0.2, 0.7, abs(detail)));
    }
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
