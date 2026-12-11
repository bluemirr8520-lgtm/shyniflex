// Generated from AndroidQualityShaders.kt; app-authored SDR math. Do not edit by hand.
//!DESC SHYNIFLEX Android quality detail
//!HOOK MAIN
//!BIND HOOKED

vec2 qualityStep() { return HOOKED_pt; }
vec4 qualitySample(vec2 p) {
    return HOOKED_tex(clamp(p, 0.5 * HOOKED_pt, vec2(1.0) - 0.5 * HOOKED_pt));
}
float qualityLuma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
vec4 qualityPixel(vec2 p) {
    vec2 stepSize = qualityStep();
    vec4 c = qualitySample(p);
    float y = qualityLuma(c.rgb);
    float l = qualityLuma(qualitySample(p - vec2(stepSize.x, 0.0)).rgb);
    float r = qualityLuma(qualitySample(p + vec2(stepSize.x, 0.0)).rgb);
    float u = qualityLuma(qualitySample(p - vec2(0.0, stepSize.y)).rgb);
    float d = qualityLuma(qualitySample(p + vec2(0.0, stepSize.y)).rgb);
    float range = max(max(max(l, r), max(u, d)), y) - min(min(min(l, r), min(u, d)), y);
    float highpass = y - 0.25 * (l + r + u + d);
    float detail = sign(highpass) * max(abs(highpass) - 0.0009765625, 0.0);
    float delta = clamp(0.22 * detail, -0.012, 0.012) * (1.0 - smoothstep(0.06, 0.20, range));
    return vec4(clamp(c.rgb + vec3(delta), 0.0, 1.0), c.a);
}
vec4 hook() { return qualityPixel(HOOKED_pos); }
