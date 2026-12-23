package io.mirr.shynigsy.player

/**
 * Shared SDR unsharp mask. Reuse the spatial pass's four neighbours, after optional
 * denoising. Suppress sub-code-value noise and hard contours, and limit the luma
 * change to available RGB headroom so saturated colours retain their hue.
 * Both players map the slider to amount in 0..1. Alpha is handled by the caller.
 */
internal const val SHARPNESS_GLSL = """
vec3 sharpenSdr(vec3 center, vec3 left, vec3 right, vec3 up, vec3 down, float amount) {
    vec3 highpass = center - 0.25 * (left + right + up + down);
    float detail = dot(highpass, vec3(0.2126, 0.7152, 0.0722));
    float signal = max(abs(detail) - 0.004, 0.0);
    float edgeGuard = 1.0 - smoothstep(0.10, 0.25, abs(detail));
    float delta = amount * sign(detail) * min(signal, 0.045) * edgeGuard;
    float low = min(center.r, min(center.g, center.b));
    float high = max(center.r, max(center.g, center.b));
    return center + vec3(clamp(delta, -max(0.0, low), max(0.0, 1.0 - high)));
}
"""

/** Three-tap SDR path. Treat the two unsampled vertical neighbours as the center.
 * Keep weights bounded, preserve alpha at the call site and never sample in this helper. */
internal const val LIGHT_SPATIAL_GLSL = """
vec3 lightSpatialSdr(vec3 center, vec3 left, vec3 right, float noise, float sharpness) {
    vec3 luma = vec3(0.2126, 0.7152, 0.0722);
    float y = dot(center, luma);
    float edge = max(abs(dot(left, luma) - y), abs(dot(right, luma) - y));
    vec3 mean = (left + right) * 0.5;
    vec3 result = center;
    if (noise > 0.0) {
        float dark = 1.0 - smoothstep(0.10, 0.38, y);
        float weight = 1.0 - smoothstep(0.015, 0.09, edge);
        result = mix(center, mean, noise * dark * weight / 3.0);
    }
    if (sharpness > 0.0) {
        float detail = 0.5 * dot(result - mean, luma);
        float gain = sharpness * (1.0 - smoothstep(0.10, 0.25, edge));
        float delta = gain * sign(detail) * clamp(abs(detail) - 0.004, 0.0, 0.045);
        float low = min(result.r, min(result.g, result.b));
        float high = max(result.r, max(result.g, result.b));
        result += vec3(clamp(delta, -max(0.0, low), max(0.0, 1.0 - high)));
    }
    return result;
}
"""
