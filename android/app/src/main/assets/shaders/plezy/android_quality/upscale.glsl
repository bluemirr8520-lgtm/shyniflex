// Generated from AndroidQualityShaders.kt; app-authored SDR math. Do not edit by hand.
//!DESC SHYNIFLEX Android quality output width
//!HOOK MAIN
//!BIND HOOKED
//!BIND NATIVE
//!WHEN OUTPUT.w NATIVE.w > OUTPUT.w NATIVE.h * OUTPUT.h NATIVE.w * > ! *
//!WIDTH OUTPUT.w
//!HEIGHT NATIVE.h OUTPUT.w * NATIVE.w / NATIVE.h OUTPUT.w * NATIVE.w / 1 % -

vec2 qualityStep() { return HOOKED_pt; }
vec4 qualitySample(vec2 p) {
    return HOOKED_tex(clamp(p, 0.5 * HOOKED_pt, vec2(1.0) - 0.5 * HOOKED_pt));
}
// Catmull-Rom reconstruction; clamp ringing to the four central source samples.
vec4 qualityCubic(float t) {
    float t2 = t * t;
    float t3 = t2 * t;
    return vec4(-0.5*t + t2 - 0.5*t3, 1.0 - 2.5*t2 + 1.5*t3,
                0.5*t + 2.0*t2 - 1.5*t3, -0.5*t2 + 0.5*t3);
}
vec4 qualityPixel(vec2 p) {
    vec2 stepSize = qualityStep();
    vec2 pixel = p / stepSize - 0.5;
    vec2 base = floor(pixel);
    vec2 fraction = pixel - base;
    vec4 wx = qualityCubic(fraction.x);
    vec4 wy = qualityCubic(fraction.y);
    vec4 s00 = qualitySample((base + vec2(-1.0, -1.0) + 0.5) * stepSize);
    vec4 s10 = qualitySample((base + vec2(0.0, -1.0) + 0.5) * stepSize);
    vec4 s20 = qualitySample((base + vec2(1.0, -1.0) + 0.5) * stepSize);
    vec4 s30 = qualitySample((base + vec2(2.0, -1.0) + 0.5) * stepSize);
    vec4 s01 = qualitySample((base + vec2(-1.0, 0.0) + 0.5) * stepSize);
    vec4 s11 = qualitySample((base + vec2(0.0, 0.0) + 0.5) * stepSize);
    vec4 s21 = qualitySample((base + vec2(1.0, 0.0) + 0.5) * stepSize);
    vec4 s31 = qualitySample((base + vec2(2.0, 0.0) + 0.5) * stepSize);
    vec4 s02 = qualitySample((base + vec2(-1.0, 1.0) + 0.5) * stepSize);
    vec4 s12 = qualitySample((base + vec2(0.0, 1.0) + 0.5) * stepSize);
    vec4 s22 = qualitySample((base + vec2(1.0, 1.0) + 0.5) * stepSize);
    vec4 s32 = qualitySample((base + vec2(2.0, 1.0) + 0.5) * stepSize);
    vec4 s03 = qualitySample((base + vec2(-1.0, 2.0) + 0.5) * stepSize);
    vec4 s13 = qualitySample((base + vec2(0.0, 2.0) + 0.5) * stepSize);
    vec4 s23 = qualitySample((base + vec2(1.0, 2.0) + 0.5) * stepSize);
    vec4 s33 = qualitySample((base + vec2(2.0, 2.0) + 0.5) * stepSize);
    vec3 result = vec3(0.0);
    result += s00.rgb * wx.x * wy.x;
    result += s10.rgb * wx.y * wy.x;
    result += s20.rgb * wx.z * wy.x;
    result += s30.rgb * wx.w * wy.x;
    result += s01.rgb * wx.x * wy.y;
    result += s11.rgb * wx.y * wy.y;
    result += s21.rgb * wx.z * wy.y;
    result += s31.rgb * wx.w * wy.y;
    result += s02.rgb * wx.x * wy.z;
    result += s12.rgb * wx.y * wy.z;
    result += s22.rgb * wx.z * wy.z;
    result += s32.rgb * wx.w * wy.z;
    result += s03.rgb * wx.x * wy.w;
    result += s13.rgb * wx.y * wy.w;
    result += s23.rgb * wx.z * wy.w;
    result += s33.rgb * wx.w * wy.w;
    vec3 low = min(min(s11.rgb, s21.rgb), min(s12.rgb, s22.rgb));
    vec3 high = max(max(s11.rgb, s21.rgb), max(s12.rgb, s22.rgb));
    float alpha = mix(mix(s11.a, s21.a, fraction.x), mix(s12.a, s22.a, fraction.x), fraction.y);
    return vec4(clamp(result, low, high), alpha);
}
vec4 hook() { return qualityPixel(HOOKED_pos); }

//!DESC SHYNIFLEX Android quality output height
//!HOOK MAIN
//!BIND HOOKED
//!BIND NATIVE
//!WHEN OUTPUT.h NATIVE.h > OUTPUT.w NATIVE.h * OUTPUT.h NATIVE.w * > *
//!WIDTH NATIVE.w OUTPUT.h * NATIVE.h / NATIVE.w OUTPUT.h * NATIVE.h / 1 % -
//!HEIGHT OUTPUT.h

vec2 qualityStep() { return HOOKED_pt; }
vec4 qualitySample(vec2 p) {
    return HOOKED_tex(clamp(p, 0.5 * HOOKED_pt, vec2(1.0) - 0.5 * HOOKED_pt));
}
// Catmull-Rom reconstruction; clamp ringing to the four central source samples.
vec4 qualityCubic(float t) {
    float t2 = t * t;
    float t3 = t2 * t;
    return vec4(-0.5*t + t2 - 0.5*t3, 1.0 - 2.5*t2 + 1.5*t3,
                0.5*t + 2.0*t2 - 1.5*t3, -0.5*t2 + 0.5*t3);
}
vec4 qualityPixel(vec2 p) {
    vec2 stepSize = qualityStep();
    vec2 pixel = p / stepSize - 0.5;
    vec2 base = floor(pixel);
    vec2 fraction = pixel - base;
    vec4 wx = qualityCubic(fraction.x);
    vec4 wy = qualityCubic(fraction.y);
    vec4 s00 = qualitySample((base + vec2(-1.0, -1.0) + 0.5) * stepSize);
    vec4 s10 = qualitySample((base + vec2(0.0, -1.0) + 0.5) * stepSize);
    vec4 s20 = qualitySample((base + vec2(1.0, -1.0) + 0.5) * stepSize);
    vec4 s30 = qualitySample((base + vec2(2.0, -1.0) + 0.5) * stepSize);
    vec4 s01 = qualitySample((base + vec2(-1.0, 0.0) + 0.5) * stepSize);
    vec4 s11 = qualitySample((base + vec2(0.0, 0.0) + 0.5) * stepSize);
    vec4 s21 = qualitySample((base + vec2(1.0, 0.0) + 0.5) * stepSize);
    vec4 s31 = qualitySample((base + vec2(2.0, 0.0) + 0.5) * stepSize);
    vec4 s02 = qualitySample((base + vec2(-1.0, 1.0) + 0.5) * stepSize);
    vec4 s12 = qualitySample((base + vec2(0.0, 1.0) + 0.5) * stepSize);
    vec4 s22 = qualitySample((base + vec2(1.0, 1.0) + 0.5) * stepSize);
    vec4 s32 = qualitySample((base + vec2(2.0, 1.0) + 0.5) * stepSize);
    vec4 s03 = qualitySample((base + vec2(-1.0, 2.0) + 0.5) * stepSize);
    vec4 s13 = qualitySample((base + vec2(0.0, 2.0) + 0.5) * stepSize);
    vec4 s23 = qualitySample((base + vec2(1.0, 2.0) + 0.5) * stepSize);
    vec4 s33 = qualitySample((base + vec2(2.0, 2.0) + 0.5) * stepSize);
    vec3 result = vec3(0.0);
    result += s00.rgb * wx.x * wy.x;
    result += s10.rgb * wx.y * wy.x;
    result += s20.rgb * wx.z * wy.x;
    result += s30.rgb * wx.w * wy.x;
    result += s01.rgb * wx.x * wy.y;
    result += s11.rgb * wx.y * wy.y;
    result += s21.rgb * wx.z * wy.y;
    result += s31.rgb * wx.w * wy.y;
    result += s02.rgb * wx.x * wy.z;
    result += s12.rgb * wx.y * wy.z;
    result += s22.rgb * wx.z * wy.z;
    result += s32.rgb * wx.w * wy.z;
    result += s03.rgb * wx.x * wy.w;
    result += s13.rgb * wx.y * wy.w;
    result += s23.rgb * wx.z * wy.w;
    result += s33.rgb * wx.w * wy.w;
    vec3 low = min(min(s11.rgb, s21.rgb), min(s12.rgb, s22.rgb));
    vec3 high = max(max(s11.rgb, s21.rgb), max(s12.rgb, s22.rgb));
    float alpha = mix(mix(s11.a, s21.a, fraction.x), mix(s12.a, s22.a, fraction.x), fraction.y);
    return vec4(clamp(result, low, high), alpha);
}
vec4 hook() { return qualityPixel(HOOKED_pos); }
