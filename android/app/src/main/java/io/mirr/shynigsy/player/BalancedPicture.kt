package io.mirr.shynigsy.player

/** Shared by MPV MAIN and Media3's default SDR (gamma-encoded) working space.
 * No temporal buffers, resizing, channel-specific cast or HDR tone mapping.
 * Luma detail is gated against noise and strong edges, bounded to the local range,
 * then a small endpoint-preserving midtone lift is applied. One RGB gain preserves
 * channel ratios; headroom limits it without clipping a saturated channel.
 */
internal const val BALANCED_SDR_GLSL = """
float balancedLuma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
vec3 balancedSdr(vec3 c, vec3 left, vec3 right, vec3 up, vec3 down) {
    if (any(lessThan(c, vec3(0.0))) || any(greaterThan(c, vec3(1.0)))) return c;
    float y = balancedLuma(c);
    if (y <= 0.00001 || y >= 0.99999) return c;
    vec4 neighbors = vec4(balancedLuma(left), balancedLuma(right), balancedLuma(up), balancedLuma(down));
    float detail = y - dot(neighbors, vec4(0.25));
    float amount = smoothstep(0.01, 0.04, abs(detail)) * (1.0 - smoothstep(0.16, 0.30, abs(detail)));
    amount *= smoothstep(0.03, 0.12, y) * (1.0 - smoothstep(0.85, 0.98, y));
    float lo = min(y, min(min(neighbors.x, neighbors.y), min(neighbors.z, neighbors.w)));
    float hi = max(y, max(max(neighbors.x, neighbors.y), max(neighbors.z, neighbors.w)));
    float sharpened = clamp(y + clamp(detail * amount * 0.16, -0.008, 0.008), lo, hi);
    float lift = 0.08 * sharpened * (1.0 - sharpened) * (1.0 - sharpened);
    float peak = max(c.r, max(c.g, c.b));
    float gain = min((sharpened + lift) / y, 1.0 / peak);
    return c * gain;
}
"""
