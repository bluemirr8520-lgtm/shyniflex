// Generated from AndroidQualityShaders.kt; app-authored SDR math. Do not edit by hand.
//!DESC SHYNIFLEX Android quality deband
//!HOOK MAIN
//!BIND HOOKED

vec2 qualityStep() { return HOOKED_pt; }
vec4 qualitySample(vec2 p) {
    return HOOKED_tex(clamp(p, 0.5 * HOOKED_pt, vec2(1.0) - 0.5 * HOOKED_pt));
}
float qualityDifference(vec3 a, vec3 b) {
    vec3 diff = abs(a - b);
    return max(max(diff.r, diff.g), diff.b);
}
// Stable, achromatic stochastic rounding. No frame counter, lookup texture or repeating tile.
float qualityDither(vec2 pixel) {
    vec3 h = fract(pixel.xyx * vec3(0.1031, 0.11369, 0.13787));
    h += dot(h, h.yzx + 19.19);
    return (fract((h.x + h.y) * h.z) - 0.5) / 255.0;
}
// Only peers on the same side of a high-contrast contour can suppress compression
// ringing around burned-in text. Use the same nine samples as the gradient filter.
vec4 qualityPeer(vec3 c, vec3 n) {
    float w = 1.0 - smoothstep(6.0 / 255.0, 18.0 / 255.0, qualityDifference(c, n));
    return vec4((n - c) * w, w);
}
vec4 qualityPixel(vec2 p) {
    vec2 stepSize = qualityStep();
    vec4 c = qualitySample(p);
    vec2 dx = vec2(stepSize.x, 0.0);
    vec2 dy = vec2(0.0, stepSize.y);
    vec3 l = qualitySample(p - dx).rgb;
    vec3 r = qualitySample(p + dx).rgb;
    vec3 u = qualitySample(p - dy).rgb;
    vec3 d = qualitySample(p + dy).rgb;
    float nearRange = max(max(qualityDifference(c.rgb, l), qualityDifference(c.rgb, r)),
                          max(qualityDifference(c.rgb, u), qualityDifference(c.rgb, d)));
    // Rotated, opposing pairs cross codec block borders at two more distances.
    // Never average across a contour, even when the luma on either side is equal.
    vec2 a = 4.0 * dx + 2.0 * dy;
    vec2 b = 4.0 * dy - 2.0 * dx;
    vec3 nw = qualitySample(p - a).rgb;
    vec3 se = qualitySample(p + a).rgb;
    vec3 ne = qualitySample(p - b).rgb;
    vec3 sw = qualitySample(p + b).rgb;
    float farRange = max(max(qualityDifference(c.rgb, nw), qualityDifference(c.rgb, se)),
                         max(qualityDifference(c.rgb, ne), qualityDifference(c.rgb, sw)));
    float range = max(nearRange, farRange);
    if (range > 0.10) {
        vec4 peers = 2.0 * (qualityPeer(c.rgb, l) + qualityPeer(c.rgb, r)
                          + qualityPeer(c.rgb, u) + qualityPeer(c.rgb, d))
                   + qualityPeer(c.rgb, nw) + qualityPeer(c.rgb, se)
                   + qualityPeer(c.rgb, ne) + qualityPeer(c.rgb, sw);
        float support = smoothstep(2.5, 7.0, peers.a);
        float strength = 0.78 * support * smoothstep(0.10, 0.30, range);
        vec3 delta = peers.rgb * (strength / max(1.0, peers.a));
        return vec4(c.rgb + clamp(delta, -4.0 / 255.0, 4.0 / 255.0), c.a);
    }
    float weight = smoothstep(0.0, 1.0 / 255.0, range)
                 * (1.0 - smoothstep(4.0 / 255.0, 10.0 / 255.0, range));
    vec3 mean = (2.0 * c.rgb + l + r + u + d + 1.5 * (nw + se + ne + sw)) / 12.0;
    vec3 result = mix(c.rgb, mean, weight);
    result += vec3(qualityDither(floor(p / stepSize)) * weight);
    return vec4(clamp(result, 0.0, 1.0), c.a);
}
vec4 hook() { return qualityPixel(HOOKED_pos); }
