package io.mirr.shynigsy.player

// Both renderers supply the four axial samples from the sharpening kernel.
// Use the largest channel difference to preserve edges even at equal luminance.
// Rejected taps contribute the center color. With strength <= 1 this is a
// convex blend, so it cannot overshoot the local HDR range or generate halos.
internal const val HDR_DENOISE_GLSL = """
vec3 hdrNoiseTap(vec3 difference, float threshold) {
    vec3 d = abs(difference);
    float distanceRgb = max(max(d.r, d.g), d.b);
    return difference * (1.0 - smoothstep(threshold * 0.30, threshold, distanceRgb));
}
vec3 denoiseHdr(vec3 center, vec3 north, vec3 south, vec3 west, vec3 east,
                float strength, float threshold) {
    vec3 residual = hdrNoiseTap(north - center, threshold) +
                    hdrNoiseTap(south - center, threshold) +
                    hdrNoiseTap(west - center, threshold) +
                    hdrNoiseTap(east - center, threshold);
    return center + residual * (strength * 0.20);
}
"""
