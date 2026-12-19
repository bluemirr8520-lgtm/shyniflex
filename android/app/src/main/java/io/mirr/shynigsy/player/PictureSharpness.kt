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
