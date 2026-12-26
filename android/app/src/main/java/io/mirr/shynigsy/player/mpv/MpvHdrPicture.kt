package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.HdrMidtones
import io.mirr.shynigsy.player.HDR_DENOISE_GLSL

internal enum class MpvPictureSignal {
    PENDING, SDR, PQ, HLG, DOLBY_VISION;
    val hdr: Boolean get() = this == PQ || this == HLG || this == DOLBY_VISION
}

/** Use the decoded transfer for HDR10(+), HLG and Dolby Vision base layers.
 * A Dolby Vision matrix is handled by mpv before MAIN. Never process raw IPT
 * planes or assume an ordinary SDR HEVC stream carries unreported metadata.
 * Keep the last HDR type while a direct/GPU transition hides video-params. */
internal fun mpvPictureSignal(previous: MpvPictureSignal, property: (String) -> String?): MpvPictureSignal {
    return when (val gamma = property("video-params/gamma")) {
        "pq" -> MpvPictureSignal.PQ
        "hlg" -> MpvPictureSignal.HLG
        else -> when {
            property("video-params/colormatrix") == "dolbyvision" -> MpvPictureSignal.DOLBY_VISION
            gamma.isNullOrBlank() || gamma == "unknown" -> if (previous.hdr) previous else MpvPictureSignal.PENDING
            else -> MpvPictureSignal.SDR
        }
    }
}

/** Only the manual HDR profile may affect HDR. This value also identifies the compiled shader. */
internal data class MpvHdrAdjustment(
    val signal: MpvPictureSignal, val brightness: Int, val contrast: Int,
    val saturation: Int, val sharpness: Int, val darkNoise: Int = 0,
)

internal fun mpvHdrAdjustment(signal: MpvPictureSignal, settings: PictureSettings,
    eligible: Boolean): MpvHdrAdjustment? {
    if (!eligible || !signal.hdr) return null
    val value = settings.hdrControls()
    if (value.isNeutral) return null
    return MpvHdrAdjustment(signal, value.brightness, value.contrast, value.saturation, value.sharpness,
        value.darkNoise)
}

/** MAIN receives nonlinear video RGB before mpv's HDR mapping and subtitle composition.
 * A bounded luma shift rolls off at black and white. Limit the chroma gain to remaining
 * channel headroom instead of clipping channels independently. Skip out-of-gamut samples.
 * Sharpening and denoising share four neighbour reads. Colour alone needs none. */
internal fun mpvHdrShaderSource(controls: MpvHdrAdjustment, profile: HdrMidtones.Profile? = null): String {
    // On a verified HDR10 surface share its OUTPUT hook. Never run a second
    // full-frame pass or apply the automatic lift twice while editing.
    val lift = profile?.takeIf { controls.signal == MpvPictureSignal.PQ }
    val stage = if (lift != null) "OUTPUT" else "MAIN"
    val shift = if (controls.signal == MpvPictureSignal.HLG) 0.118 else 0.068
    val brightness = (controls.brightness * shift / 50.0).toFloat()
    val contrast = (controls.contrast * 0.26 / 50.0).toFloat()
    val saturation = (1.0 + controls.saturation / 100.0).toFloat()
    val denoise = controls.darkNoise > 0
    val strength = if (controls.darkNoise == 2) "0.8" else "0.45"
    val threshold = if (controls.darkNoise == 2) "0.05" else "0.035"
    val samples = if (!denoise && controls.sharpness == 0) "" else """
        |    vec3 north = HOOKED_texOff(vec2(0.0, -1.0)).rgb;
        |    vec3 south = HOOKED_texOff(vec2(0.0, 1.0)).rgb;
        |    vec3 west = HOOKED_texOff(vec2(-1.0, 0.0)).rgb;
        |    vec3 east = HOOKED_texOff(vec2(1.0, 0.0)).rgb;
    """.trimMargin()
    val clean = if (!denoise) "" else
        "    rgb = denoiseHdr(rgb, north, south, west, east, $strength, $threshold);"
    // Don't sharpen residual differences within the noise filter's range.
    val edgeGate = if (!denoise) "" else
        "    detail *= smoothstep($threshold, 1.5 * $threshold, abs(edge));"
    val detail = if (controls.sharpness == 0) "" else """
        |    float edge = y - dot(weights, (north + south + west + east) * 0.25);
        |    float detail = min(max(abs(edge) - 0.002, 0.0), 0.018) * (1.0 - smoothstep(0.07, 0.20, abs(edge)));
        |$edgeGate
        |    delta += sign(edge) * detail * ${controls.sharpness}.0 / 50.0;
    """.trimMargin()
    return """//!HOOK $stage
        |//!BIND HOOKED
        |//!DESC HDR manual picture adjustment
        |${lift?.let(HdrMidtones::pqGlsl).orEmpty()}
        |${if (denoise) HDR_DENOISE_GLSL else ""}
        |vec4 hook() {
        |    vec4 color = HOOKED_tex(HOOKED_pos);
        |    vec3 rgb = color.rgb;
        |    if (any(lessThan(rgb, vec3(0.0))) || any(greaterThan(rgb, vec3(1.0)))) return color;
        |$samples
        |$clean
        |    float lo = min(rgb.r, min(rgb.g, rgb.b));
        |    float hi = max(rgb.r, max(rgb.g, rgb.b));
        |    const vec3 weights = vec3(0.2627, 0.6780, 0.0593);
        |    float y = dot(rgb, weights);
        |    float delta = ($brightness) + ($contrast) * (y - 0.4);
        |$detail
        |    float adjusted = y + clamp(delta, -0.22, 0.22) * (4.0 * y * (1.0 - y));
        |    float gain = min($saturation, min(adjusted / max(y - lo, 0.00001),
        |                                      (1.0 - adjusted) / max(hi - y, 0.00001)));
        |    vec3 result = vec3(adjusted) + (rgb - vec3(y)) * gain;
        |    return vec4(${if (lift == null) "result" else "liftPqMidtones(result)"}, color.a);
        |}
    """.trimMargin()
}
