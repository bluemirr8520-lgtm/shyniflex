package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.AndroidQualityMode
import io.mirr.shynigsy.player.HdrPictureSettings
import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.SHARPNESS_RANGE
import io.mirr.shynigsy.player.androidQualityMode

/** Video EQ values in mpv units. A new source or a detached surface resets every channel. */
internal data class MpvEqualizer(
    val brightness: Double = 0.0,
    val contrast: Double = 0.0,
    val saturation: Double = 0.0,
    val gamma: Double = 0.0,
    val sharpness: Int = 0,
    val hdrRgbSaturation: Int = 0,
)

internal fun mpvHdrPictureSupported(property: (String) -> String?): Boolean {
    val transfer = property("video-params/gamma")
    if (transfer != "pq" && transfer != "hlg") return false
    val matrix = property("video-params/colormatrix")
    return !matrix.isNullOrBlank() && matrix != "dolbyvision"
}

internal fun effectiveMpvHdrPicture(hdr: HdrPictureSettings, eligible: Boolean,
    property: (String) -> String?): HdrPictureSettings? =
    hdr.takeIf { eligible && it.active && mpvHdrPictureSupported(property) }?.normalized()

internal fun deferMpvSharpness(previous: HdrPictureSettings, next: HdrPictureSettings,
    nowMs: Long, deadlineMs: Long): Boolean =
    nowMs < deadlineMs && next.enabled && previous.sharpness > 0 && next.sharpness > 0 &&
        next.sharpness != previous.sharpness && next == previous.copy(sharpness = next.sharpness)

internal fun mpvEqualizer(sdr: PictureSettings, hdr: HdrPictureSettings, eligible: Boolean,
    property: (String) -> String?): MpvEqualizer {
    val value = effectiveMpvHdrPicture(hdr, eligible, property)
    if (value == null) {
        val saved = effectiveMpvPictureSettings(sdr, eligible, property)
        return MpvEqualizer(saved.brightness.toDouble(), saved.contrast.toDouble(),
            saved.saturation.toDouble(), sharpness = saved.sharpness)
    }

    // Android's AImageReader feeds RGB textures to vo=gpu. mpv's saturation control
    // scales U/V only on conventional YUV inputs, so cover RGB in a separate hook.
    val needsRgb = value.saturation != 0 && (property("hwdec-current") == "mediacodec" ||
        property("video-params/colormatrix") !in setOf("bt.2020-ncl", "bt.709", "bt.601", "smpte-240m"))

    // A small midtone lift preserves black and peak white on the PQ/HLG curve.
    // mpv contrast is gain about black. Offset it to pivot at half signal level.
    return MpvEqualizer(
        brightness = -value.contrast * 0.125,
        contrast = value.contrast * 0.25,
        saturation = if (needsRgb) 0.0 else value.saturation.toDouble(),
        gamma = value.brightness * 0.25,
        sharpness = value.sharpness,
        hdrRgbSaturation = if (needsRgb) value.saturation else 0,
    )
}

/** Single sample in encoded BT.2020, before mpv's HDR output conversion. */
internal fun mpvHdrSaturationShaderSource(saturation: Int): String {
    val gain = 100 + saturation.coerceIn(-100, 100)
    return """//!HOOK MAIN
        |//!BIND HOOKED
        |//!DESC HDR RGB saturation
        |vec4 hook() {
        |    vec4 c = HOOKED_tex(HOOKED_pos);
        |    float y = dot(c.rgb, vec3(0.2627, 0.6780, 0.0593));
        |    vec3 d = c.rgb - vec3(y);
        |    float upper = (1.0 - y) / max(0.00001, max(max(d.r, d.g), d.b));
        |    float lower = y / max(0.00001, -min(min(d.r, d.g), d.b));
        |    float scale = min($gain.0 / 100.0, max(1.0, min(upper, lower)));
        |    return vec4(vec3(y) + d * scale, c.a);
        |}
    """.trimMargin()
}

/** A single source-resolution pass for PQ/HLG. Work on the encoded signal before
 * output conversion. Filtering uses all three channels to protect colour edges,
 * while detail adds only a small achromatic delta. No SDR gamma or tone curve. */
internal fun mpvHdrSpatialShaderSource(level: Int, sharpness: Int, shaderId: String?): String {
    val mode = androidQualityMode(shaderId)
    val noise = when (level) { 2 -> "0.70"; 1 -> "0.40"; else -> "0.0" }
    val detail = if (mode == AndroidQualityMode.DETAIL) "0.22" else "0.0"
    val strength = sharpness.coerceIn(SHARPNESS_RANGE)
    val deband = if (mode != AndroidQualityMode.DEBAND) "" else """
        |    // Dither only in shallow gradients, with stable sub-code noise at 10 bits.
        |    float weight = smoothstep(0.0, 1.0 / 1023.0, edge)
        |                 * (1.0 - smoothstep(5.0 / 1023.0, 14.0 / 1023.0, edge));
        |    vec2 pixel = floor(HOOKED_pos * HOOKED_size);
        |    float dither = fract(52.982 * fract(dot(pixel, vec2(0.06711056, 0.00583715)))) - 0.5;
        |    filtered = mix(filtered, mean + vec3(dither / 1023.0), weight);
    """.trimMargin()
    return """//!HOOK MAIN
        |//!BIND HOOKED
        |//!DESC HDR spatial detail and noise reduction
        |float hdrEdge(vec3 delta) {
        |    vec3 v = abs(delta);
        |    return max(max(v.r, v.g), v.b);
        |}
        |vec4 hook() {
        |    vec4 c = HOOKED_tex(HOOKED_pos);
        |    vec3 l = HOOKED_texOff(vec2(-1.0, 0.0)).rgb;
        |    vec3 r = HOOKED_texOff(vec2(1.0, 0.0)).rgb;
        |    vec3 u = HOOKED_texOff(vec2(0.0, -1.0)).rgb;
        |    vec3 d = HOOKED_texOff(vec2(0.0, 1.0)).rgb;
        |    vec3 mean = 0.25 * (l + r + u + d);
        |    float edge = max(max(hdrEdge(c.rgb - l), hdrEdge(c.rgb - r)),
        |                     max(hdrEdge(c.rgb - u), hdrEdge(c.rgb - d)));
        |    vec3 luma = vec3(0.2627, 0.6780, 0.0593);
        |    float dark = 1.0 - smoothstep(0.08, 0.32, dot(c.rgb, luma));
        |    float soften = $noise * dark * (1.0 - smoothstep(0.012, 0.055, edge));
        |    vec3 filtered = mix(c.rgb, mean, soften);
        |$deband
        |    float highpass = dot(filtered - mean, luma);
        |    float gain = $detail + 0.65 * $strength.0 / ${SHARPNESS_RANGE.last}.0;
        |    float change = sign(highpass) * max(abs(highpass) - 1.0 / 1023.0, 0.0);
        |    float delta = clamp(gain * change, -0.009, 0.009) * (1.0 - smoothstep(0.05, 0.16, edge));
        |    return vec4(clamp(filtered + vec3(delta), 0.0, 1.0), c.a);
        |}
    """.trimMargin()
}
