package io.mirr.shynigsy.player

import android.os.Build
import android.view.Display
import java.util.Locale
import kotlin.math.ln

/** Exposure control for a verified HDR10 output. Never changes the display's brightness or mode. */
internal object HdrMidtones {
    val manualRange = 0..40

    data class Profile(val gainPercent: Int) {
        init { require(gainPercent in manualRange) }
        val logGain get() = ln(1.0 + gainPercent / 100.0)
    }

    fun withOverride(automatic: Profile, percent: Int?): Profile =
        percent?.takeIf { it in manualRange }?.let(::Profile) ?: automatic

    // Only a conservative strength hint. Android's desired peak is not a panel measurement.
    fun profile(hdr10: Boolean, desiredPeak: Float): Profile? = when {
        !hdr10 -> null
        !desiredPeak.isFinite() || desiredPeak !in 100f..10_000f -> Profile(24)
        desiredPeak <= 500f -> Profile(30)
        desiredPeak < 1000f -> Profile(24)
        else -> Profile(20)
    }

    @Suppress("DEPRECATION")
    fun forDisplay(display: Display?): Profile? {
        if (display == null) return null
        return try {
            if (!display.isValid) return null
            val caps = display.hdrCapabilities ?: return null
            val types = if (Build.VERSION.SDK_INT >= 34) display.mode.supportedHdrTypes
                else caps.supportedHdrTypes
            profile(Display.HdrCapabilities.HDR_TYPE_HDR10 in types, caps.desiredMaxLuminance)
        } catch (_: RuntimeException) {
            // HDMI disconnect or an invalidated presentation display.
            null
        }
    }

    // An optional server hint can veto processing. A positive decision always requires
    // the decoder's own PQ/BT.2020 metadata, a compatible surface and an unprotected stream.
    fun allowsCodec(codec: String?): Boolean {
        if (codec.isNullOrBlank()) return true
        val tag = codec.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() || it == '+' }
        return tag != "dv" && excluded.none { it in tag }
    }

    private val excluded = listOf("dolbyvision", "dovi", "dvhe", "dvh1", "dvav", "dva1", "dav1",
        "hdr10+", "hdr10plus", "smpte2094", "hlg", "hdrvivid")

    // The peak component determines ONE exposure for the pixel, including saturated colours.
    // ST 2084 code points for 0.1 / 8 / 80 / 350 nits. Leave blacks and highlights untouched.
    private fun exposure(gain: String) = """
        float hdrMidtoneExposure(float peakPq) {
            return $gain * smoothstep(0.06233687, 0.28239118, peakPq)
                * (1.0 - smoothstep(0.48585677, 0.63828548, peakPq));
        }
    """.trimIndent()

    // MPV OUTPUT receives nonlinear PQ. Approximate the ST 2084 exposure delta
    // without decoding/re-encoding all three channels with pow() per UHD pixel.
    // Fit through zero to (PQ(exp(.23)*EOTF(x))-x)/.23 on [0, PQ(350 nits)].
    // Tested against exact linear-light gain to within one 10-bit code value.
    fun pqGlsl(profile: Profile) = exposure(profile.logGain.toString()) + """

        vec3 liftPqMidtones(vec3 rgb) {
            float peak = max(rgb.r, max(rgb.g, rgb.b));
            float amount = hdrMidtoneExposure(peak);
            vec3 x = clamp(rgb, 0.0, 1.0);
            vec3 slope = x * (0.52341391 + x * (-1.6177004 + x * (3.83201831
                + x * (-5.11837418 + x * 2.69668414))));
            return rgb + amount * slope;
        }
    """.trimIndent()

    // Media3 uses linear BT.2020 with 1.0 at 10,000 nits. Only the maximum component
    // needs the forward PQ transform. Keep the RGB ratios and the full output range.
    fun linearUniformGlsl() = linearGlsl("uMidtoneLogGain")
    fun linearGlsl(profile: Profile) = linearGlsl(profile.logGain.toString())

    private fun linearGlsl(gain: String) = exposure(gain) + """

        vec3 liftLinearMidtones(vec3 rgb) {
            float peak = max(rgb.r, max(rgb.g, rgb.b));
            if (peak <= 0.000010 || peak >= 0.035) return rgb;
            float p = pow(peak, 0.1593017578125);
            float pq = pow((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p), 78.84375);
            return rgb * exp(hdrMidtoneExposure(pq));
        }
    """.trimIndent()
}
