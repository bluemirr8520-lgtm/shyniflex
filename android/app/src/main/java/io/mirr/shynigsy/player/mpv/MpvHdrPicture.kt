package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.HdrPictureSettings
import io.mirr.shynigsy.player.PictureSettings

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

internal fun mpvEqualizer(sdr: PictureSettings, hdr: HdrPictureSettings, eligible: Boolean,
    property: (String) -> String?): MpvEqualizer {
    if (!eligible || !hdr.active || !mpvHdrPictureSupported(property)) {
        val saved = effectiveMpvPictureSettings(sdr, eligible, property)
        return MpvEqualizer(saved.brightness.toDouble(), saved.contrast.toDouble(),
            saved.saturation.toDouble(), sharpness = saved.sharpness)
    }

    val value = hdr.normalized()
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
        hdrRgbSaturation = if (needsRgb) value.saturation else 0,
    )
}

/** Single sample in encoded BT.2020, before mpv's HDR output conversion. */
internal fun mpvHdrSaturationShaderSource(saturation: Int): String {
    val gain = 100 + saturation.coerceIn(-20, 20)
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
