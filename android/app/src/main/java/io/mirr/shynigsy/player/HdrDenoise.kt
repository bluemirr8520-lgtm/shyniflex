package io.mirr.shynigsy.player

// Both renderers supply the four axial samples from the sharpening kernel.
// Use the largest channel difference to preserve edges even at equal luminance.
// Rejected taps contribute the center color. With strength <= 1 this is a
// convex blend, so it cannot overshoot the local HDR range or generate halos.
internal const val HDR_DENOISE_GLSL = """
vec3 hdrNoiseTap(vec3 difference, float threshold, inout float edgeMask) {
    vec3 d = abs(difference);
    float distanceRgb = max(max(d.r, d.g), d.b);
    float edge = smoothstep(threshold * 0.30, threshold, distanceRgb);
    edgeMask = max(edgeMask, edge);
    return difference * (1.0 - edge);
}
vec3 denoiseHdr(vec3 center, vec3 north, vec3 south, vec3 west, vec3 east,
                float strength, float threshold, out float edgeMask) {
    // A single edge may have a small mean deviation. Keep its full detail
    // weight even when three other samples match the center exactly.
    edgeMask = 0.0;
    vec3 residual = hdrNoiseTap(north - center, threshold, edgeMask);
    residual += hdrNoiseTap(south - center, threshold, edgeMask);
    residual += hdrNoiseTap(west - center, threshold, edgeMask);
    residual += hdrNoiseTap(east - center, threshold, edgeMask);
    return center + residual * (strength * 0.20);
}
"""
