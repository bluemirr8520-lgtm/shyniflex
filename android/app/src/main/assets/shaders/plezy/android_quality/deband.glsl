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
vec4 qualityBandNeighbor(vec3 c, vec3 n) {
    float weight = 1.0 - smoothstep(0.004, 0.012, qualityDifference(c, n));
    return vec4(n * weight, weight);
}
// A fixed 4x4 ordered pattern: zero temporal state, less than a quarter of one 8-bit step.
float qualityDither(vec2 pixel) {
    vec2 low = mod(pixel, 2.0);
    vec2 high = mod(floor(pixel * 0.5), 2.0);
    float b0 = 2.0 * low.x + 3.0 * low.y - 4.0 * low.x * low.y;
    float b1 = 2.0 * high.x + 3.0 * high.y - 4.0 * high.x * high.y;
    return ((4.0 * b0 + b1 + 0.5) / 16.0 - 0.5) * (0.5 / 255.0);
}
vec4 qualityPixel(vec2 p) {
    vec2 stepSize = qualityStep();
    vec4 c = qualitySample(p);
    vec3 l = qualitySample(p - vec2(stepSize.x, 0.0)).rgb;
    vec3 r = qualitySample(p + vec2(stepSize.x, 0.0)).rgb;
    vec3 u = qualitySample(p - vec2(0.0, stepSize.y)).rgb;
    vec3 d = qualitySample(p + vec2(0.0, stepSize.y)).rgb;
    float range = max(max(qualityDifference(c.rgb, l), qualityDifference(c.rgb, r)),
                      max(qualityDifference(c.rgb, u), qualityDifference(c.rgb, d)));
    vec4 sum = vec4(c.rgb * 2.0, 2.0) + qualityBandNeighbor(c.rgb, l) + qualityBandNeighbor(c.rgb, r)
             + qualityBandNeighbor(c.rgb, u) + qualityBandNeighbor(c.rgb, d);
    float edgeGuard = 1.0 - smoothstep(0.012, 0.025, range);
    float activity = smoothstep(0.0005, 0.0039215686, range) * edgeGuard;
    vec3 result = mix(c.rgb, sum.rgb / sum.a, 0.65 * edgeGuard);
    result += vec3(qualityDither(floor(p / stepSize)) * activity);
    return vec4(clamp(result, 0.0, 1.0), c.a);
}
vec4 hook() { return qualityPixel(HOOKED_pos); }
