package io.mirr.shynigsy.player

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** App-authored, bounded SDR filters. These are independent of the imported shader library. */
internal enum class AndroidQualityMode { UPSCALE, DETAIL, DEBAND }

internal fun androidQualityMode(id: String?): AndroidQualityMode? = when (id) {
    "plezy/quality_upscale" -> AndroidQualityMode.UPSCALE
    "plezy/quality_detail" -> AndroidQualityMode.DETAIL
    "plezy/quality_deband" -> AndroidQualityMode.DEBAND
    else -> null
}

/** Fit a common scale to the actual output surface, without an arbitrary resolution or ratio cap. */
internal fun androidQualityOutputSize(mode: AndroidQualityMode, inputWidth: Int, inputHeight: Int,
    outputWidth: Int, outputHeight: Int): Pair<Int, Int> {
    if (mode != AndroidQualityMode.UPSCALE || inputWidth <= 0 || inputHeight <= 0 || outputWidth <= 0 || outputHeight <= 0)
        return inputWidth to inputHeight
    val scale = min(outputWidth.toDouble() / inputWidth, outputHeight.toDouble() / inputHeight)
    if (scale <= 1.0) return inputWidth to inputHeight
    return max(inputWidth, floor(inputWidth * scale + 1e-7).toInt()) to
        max(inputHeight, floor(inputHeight * scale + 1e-7).toInt())
}

/** Both backends insert precisely the same arithmetic between their sampling wrappers. */
internal fun androidQualityExoFragmentShader(mode: AndroidQualityMode): String = """
#version 100
precision highp float;
uniform highp sampler2D uTexSampler;
uniform vec2 uTexelSize;
varying highp vec2 vTexSamplingCoord;
vec2 qualityStep() { return uTexelSize; }
vec4 qualitySample(vec2 p) {
    return texture2D(uTexSampler, clamp(p, 0.5 * uTexelSize, vec2(1.0) - 0.5 * uTexelSize));
}
${androidQualityKernelGlsl(mode)}
void main() { gl_FragColor = qualityPixel(vTexSamplingCoord); }
""".trimIndent() + "\n"

internal fun androidQualityKernelGlsl(mode: AndroidQualityMode): String = when (mode) {
    AndroidQualityMode.UPSCALE -> upscaleKernel()
    AndroidQualityMode.DETAIL -> DETAIL_KERNEL
    AndroidQualityMode.DEBAND -> DEBAND_KERNEL
}.trimIndent()

private fun upscaleKernel(): String = buildString {
    append("""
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
""".trimIndent())
    append('\n')
    for (y in 0..3) for (x in 0..3) {
        append("    vec4 s${x}${y} = qualitySample((base + vec2(${x - 1}.0, ${y - 1}.0) + 0.5) * stepSize);\n")
    }
    append("    vec3 result = vec3(0.0);\n")
    val components = listOf("x", "y", "z", "w")
    for (y in 0..3) for (x in 0..3) {
        append("    result += s${x}${y}.rgb * wx.${components[x]} * wy.${components[y]};\n")
    }
    append("""
    vec3 low = min(min(s11.rgb, s21.rgb), min(s12.rgb, s22.rgb));
    vec3 high = max(max(s11.rgb, s21.rgb), max(s12.rgb, s22.rgb));
    float alpha = mix(mix(s11.a, s21.a, fraction.x), mix(s12.a, s22.a, fraction.x), fraction.y);
    return vec4(clamp(result, low, high), alpha);
}
""".trimIndent())
}

private const val DETAIL_KERNEL = """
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
"""

private const val DEBAND_KERNEL = """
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
"""

private data class QualityMpvPass(val name: String, val condition: String? = null,
    val width: String? = null, val height: String? = null)

/**
 * MPV v0.40.0 supports only arithmetic/comparison RPN, at most 32 tokens per expression.
 * Native stays immutable while MAIN is replaced. Exactly one size case can run;
 * output surfaces that do not enlarge both axes skip reconstruction entirely.
 * Each size case shares one kernel; inactive cases do not allocate an output framebuffer.
 */
internal fun androidQualityMpvShader(mode: AndroidQualityMode): String {
    val passes = if (mode != AndroidQualityMode.UPSCALE) listOf(QualityMpvPass(mode.name.lowercase())) else {
        listOf(
            QualityMpvPass("output width", "OUTPUT.w NATIVE.w > OUTPUT.w NATIVE.h * OUTPUT.h NATIVE.w * > ! *",
                "OUTPUT.w", "NATIVE.h OUTPUT.w * NATIVE.w /"),
            QualityMpvPass("output height", "OUTPUT.h NATIVE.h > OUTPUT.w NATIVE.h * OUTPUT.h NATIVE.w * > *",
                "NATIVE.w OUTPUT.h * NATIVE.h /", "OUTPUT.h"),
        )
    }
    return "// Generated from AndroidQualityShaders.kt; app-authored SDR math. Do not edit by hand.\n" +
        passes.joinToString("\n") { pass ->
            buildString {
                append("//!DESC SHYNIFLEX Android quality ${pass.name}\n//!HOOK MAIN\n//!BIND HOOKED\n")
                if (mode == AndroidQualityMode.UPSCALE) append("//!BIND NATIVE\n")
                pass.condition?.let { append("//!WHEN $it\n") }
                // Floor the fractional axis explicitly: both backends choose identical raster sizes.
                fun floorSize(expression: String) = if ('/' in expression) "$expression $expression 1 % -" else expression
                pass.width?.let { append("//!WIDTH ${floorSize(it)}\n") }
                pass.height?.let { append("//!HEIGHT ${floorSize(it)}\n") }
                append("""

vec2 qualityStep() { return HOOKED_pt; }
vec4 qualitySample(vec2 p) {
    return HOOKED_tex(clamp(p, 0.5 * HOOKED_pt, vec2(1.0) - 0.5 * HOOKED_pt));
}
${androidQualityKernelGlsl(mode)}
vec4 hook() { return qualityPixel(HOOKED_pos); }
""".trimIndent())
                append('\n')
            }
        }
}
