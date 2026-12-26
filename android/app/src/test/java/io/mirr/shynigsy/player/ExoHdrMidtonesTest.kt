package io.mirr.shynigsy.player

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.VideoFrameProcessor
import org.junit.Assert.*
import org.junit.Test

class ExoHdrMidtonesTest {
    private val profile = HdrMidtones.Profile(24)
    private val color = ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020).setColorRange(C.COLOR_RANGE_LIMITED)
        .setColorTransfer(C.COLOR_TRANSFER_ST2084).build()
    private val pq = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).setColorInfo(color).build()
    private val sdr = pq.buildUpon().setColorInfo(ColorInfo.SDR_BT709_LIMITED).build()
    private val hlg = pq.buildUpon().setColorInfo(color.buildUpon().setColorTransfer(C.COLOR_TRANSFER_HLG).build()).build()
    private val dv8 = pq.buildUpon().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dvhe.08.06").build()

    private fun exoOutputRoute(formats: Array<out Format>, tunneling: Boolean, sdk: Int,
        output: HdrMidtones.Profile?, glReady: () -> Boolean) =
        exoHdrOutput(formats, tunneling, sdk, output, adjusted = false) { glReady() }.route

    @Test fun outputChangeRequiresStableEvidenceAndIgnoresTransientDisconnects() {
        val route = ExoHdrMidtoneRoute(profile)
        assertFalse(route.displayChanged(0) { null })
        assertFalse(route.displayChanged(950) { error("probed twice in a second") })
        assertFalse(route.displayChanged(1000) { profile })
        assertFalse(route.displayChanged(2000) { null })
        assertTrue(route.displayChanged(3000) { null })
        assertFalse(route.displayChanged(4000) { HdrMidtones.Profile(20) })
        assertTrue(route.displayChanged(5000) { HdrMidtones.Profile(20) })
        assertFalse(ExoHdrMidtoneRoute(null).displayChanged(0) { error("no HDR output") })
    }

    @Test fun hdr10RequiresAllSelectedVariantsAndARealPqOutput() {
        val variants = arrayOf(pq, pq.buildUpon().setWidth(1920).setHeight(1080)
            .setColorInfo(color.buildUpon().setLumaBitdepth(10).setChromaBitdepth(10).build()).build())
        assertEquals(ExoOutputRoute.MIDTONES, exoOutputRoute(variants, false, 33, profile) { true })
        assertEquals(ExoOutputRoute.DIRECT, exoOutputRoute(variants, false, 36, profile) { false })
        assertEquals(ExoOutputRoute.DIRECT, exoOutputRoute(variants, false, 36, null) { error("no display") })
        assertEquals(ExoOutputRoute.DIRECT, exoOutputRoute(variants, true, 36, profile) { error("tunneling") })
        for (sdk in listOf(26, 30, 32)) {
            assertEquals(ExoOutputRoute.DIRECT, exoOutputRoute(variants, false, sdk, profile) { error("SDR conversion") })
        }
    }

    @Test fun protectedDynamicAndUncertainHdrStayDirect() {
        val encrypted = pq.buildUpon().setCryptoType(C.CRYPTO_TYPE_FRAMEWORK).build()
        assertEquals(ExoPictureUnsupportedReason.DRM, exoPictureUnsupportedReason(encrypted))
        val unsupported = listOf(
            encrypted,
            pq.buildUpon().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).build(),
            pq.buildUpon().setCodecs("dvhe.05.06").build(),
            dv8.buildUpon().setCodecs("dvh1.07.06").build(),
            dv8.buildUpon().setColorInfo(ColorInfo.SDR_BT709_LIMITED).build(),
            dv8.buildUpon().setCryptoType(C.CRYPTO_TYPE_FRAMEWORK).build(),
            hlg.buildUpon().setCryptoType(C.CRYPTO_TYPE_FRAMEWORK).build(),
            pq.buildUpon().setCodecs("hdr10+").build(),
            pq.buildUpon().setColorInfo(color.buildUpon().setColorSpace(C.COLOR_SPACE_BT709).build()).build(),
            pq.buildUpon().setColorInfo(color.buildUpon().setColorRange(C.COLOR_RANGE_FULL).build()).build(),
            pq.buildUpon().setColorInfo(color.buildUpon().setLumaBitdepth(8).build()).build(),
        )
        for (format in unsupported) {
            assertFalse(exoHdrPictureSupported(format))
            assertFalse(exoHdrOutput(arrayOf(format), false, 36, profile, true) { error("probe") }.canEditHdr)
            assertEquals(ExoOutputRoute.DIRECT, exoOutputRoute(arrayOf(format), false, 36, profile) { error("probe") })
            assertEquals(ExoOutputRoute.DIRECT, exoOutputRoute(arrayOf(pq, format), false, 36, profile) { error("probe") })
        }
        assertEquals(ExoOutputRoute.DIRECT, exoOutputRoute(arrayOf(pq, sdr), false, 36, profile) { error("mixed") })
    }

    @Test fun sdrNeverTriggersHdrProbingAndRetainsItsManualGraph() {
        assertEquals(ExoOutputRoute.SDR, exoOutputRoute(arrayOf(sdr), false, 36, profile) { error("SDR") })
        assertEquals(ExoPictureGraphPlan.NONE, exoPictureGraphPlan(PictureSettings()))
        assertEquals(ExoPictureGraphPlan.SPATIAL, exoPictureGraphPlan(PictureSettings(sharpness = 10)))
        val hdr = ExoPictureGraphIdentity(ExoPictureGraphPlan.HDR_MIDTONES, null)
        assertTrue(exoPictureGraphRequiresRestart(hdr, exoPictureGraphIdentity(PictureSettings(), true)))
    }

    @Test fun liveHdrGainKeepsTheAutomaticProfileAndNeverActivatesADirectRoute() {
        val route = ExoHdrMidtoneRoute(profile)
        val unsupported = ExoHdrMidtoneRoute(null)
        for (percent in listOf(0, 1, 24, 40, 8, null)) {
            route.setHdrMidtonePercent(percent)
            assertEquals(HdrMidtones.Profile(percent ?: profile.gainPercent).logGain.toFloat(), route.midtoneLogGain, 0f)
            assertEquals(profile, route.automaticHdrMidtones)
            assertFalse(route.active)
            unsupported.setHdrMidtonePercent(percent)
            assertEquals(0f, unsupported.midtoneLogGain, 0f)
            assertNull(unsupported.automaticHdrMidtones)
            assertFalse(unsupported.active)
        }
    }

    @Test fun onlyTheRedrawMarkerPassesThroughTheActiveHdrEffectGraph() {
        val redraw = VideoFrameProcessor.REDRAW
        val color = listOf(ExoPictureEffect(PictureSettings(brightness = 1)))
        assertTrue(exoEffectMessageAllowed(ExoOutputRoute.MIDTONES, redraw))
        assertFalse(exoEffectMessageAllowed(ExoOutputRoute.MIDTONES, color))
        assertFalse(exoEffectMessageAllowed(ExoOutputRoute.MIDTONES, emptyList<Any>()))
        assertFalse(exoEffectMessageAllowed(ExoOutputRoute.DIRECT, redraw))
        assertFalse(exoEffectMessageAllowed(ExoOutputRoute.DIRECT, color))
        assertTrue(exoEffectMessageAllowed(ExoOutputRoute.SDR, color))
        assertTrue(exoEffectMessageAllowed(ExoOutputRoute.SDR, redraw))
    }

    @Test fun manualFormatsRemainDirectUnlessAdjustedAndVerified() {
        for (format in listOf(hlg, dv8, dv8.buildUpon().setCodecs("dvh1.08.04").setColorInfo(hlg.colorInfo).build())) {
            assertTrue(exoHdrPictureSupported(format))
            val transferHlg = format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG
            val neutral = exoHdrOutput(arrayOf(format), false, 36, profile, false) { it == transferHlg }
            assertEquals(ExoHdrOutput(ExoOutputRoute.DIRECT, true, transferHlg, true), neutral)
            val live = exoHdrOutput(arrayOf(format), false, 36, profile, true) { it == transferHlg }
            assertEquals(neutral.copy(route = ExoOutputRoute.MIDTONES), live)
            val unsupported = exoHdrOutput(arrayOf(format), false, 36, profile, true) { false }
            assertEquals(neutral.copy(canEditHdr = false), unsupported)
            for (mixed in listOf(arrayOf(pq, format), arrayOf(sdr, format))) {
                val direct = exoHdrOutput(mixed, false, 36, profile, true) { error("mixed") }
                assertEquals(ExoOutputRoute.DIRECT, direct.route)
                assertFalse(direct.canEditHdr)
            }
        }
        for (codec in listOf(null, "HEVC", "DOVI", "HLG", "Dolby Vision", "dvhe.08.06"))
            assertTrue(exoHdrSourceAllowed(codec))
        for (codec in listOf("AV1 HDR10+", "HDR10 plus", "SMPTE-2094", "HDR Vivid", "dvhe.05.06", "DOVI P7"))
            assertFalse(exoHdrSourceAllowed(codec))
        assertFalse(exoHdrOutput(arrayOf(pq), false, 36, profile, true, "Dolby Vision Profile 5") {
            error("incompatible source")
        }.canEditHdr)
        val base = exoHdrOutput(arrayOf(pq), false, 36, profile, false, "DOVI") { true }
        assertEquals(ExoHdrOutput(ExoOutputRoute.DIRECT, manualOnly = true, canEditHdr = true), base)
    }

    @Test fun fourManualControlsAreBoundedAndIndependentOfSdrAdjustmentsAndLiveMidtones() {
        val route = ExoHdrMidtoneRoute(profile)
        val idle = route.picture
        assertEquals(ExoHdrControls(1f, 0f, 1f, 0f), idle)
        assertFalse(idle.adjusted)
        route.setPictureSettings(PictureSettings(redTone = 5, libraryShaderId = "test", colorMatching = true))
        assertEquals(idle, route.picture)
        route.setPictureSettings(PictureSettings(brightness = -90, contrast = -80, saturation = -200, sharpness = -5))
        assertEquals(ExoHdrControls(.5f, -.5f, 0f, 0f), route.picture)
        route.setPictureSettings(PictureSettings(brightness = 80, contrast = 80, saturation = 200, sharpness = 90))
        assertEquals(ExoHdrControls(2f, .5f, 2f, 1f), route.picture)
        assertTrue(route.picture.adjusted)
        assertEquals(profile.logGain.toFloat(), route.midtoneLogGain, 0f)
        route.setHdrMidtonePercent(0)
        assertTrue(route.picture.adjusted)
        route.setPictureSettings(PictureSettings())
        assertEquals(idle, route.picture)
        assertFalse(route.canEditHdr)
    }

    @Test fun denoiseAloneEnablesManualHdrAndSwitchesBackToDirectWhenOff() {
        val route = ExoHdrMidtoneRoute(profile)
        val idle = route.picture
        for ((level, expected) in listOf(0 to 0f, 1 to 0.45f, 2 to 0.8f, 5 to 0.8f, -1 to 0f, 0 to 0f)) {
            route.setPictureSettings(PictureSettings(darkNoise = level))
            assertEquals(idle.copy(denoise = expected), route.picture)
            assertEquals(expected > 0f, route.picture.adjusted)
            assertEquals(profile.logGain.toFloat(), route.midtoneLogGain, 0f)
            for (format in listOf(hlg, dv8)) {
                val target = exoHdrOutput(arrayOf(format), false, 36, profile, route.picture.adjusted) { true }
                assertEquals(if (expected > 0f) ExoOutputRoute.MIDTONES else ExoOutputRoute.DIRECT, target.route)
            }
        }
    }

    @Test fun denoiseAndSharpenShareFourNeighborsAndLeaveSmoothRegionsUnsharpened() {
        for (hlg in listOf(false, true)) {
            val shader = exoMidtoneFragmentShader(hlg)
            assertTrue(shader.contains(HDR_DENOISE_GLSL))
            assertTrue(shader.contains("if (uSharpness > 0.0 || uDenoise > 0.0)"))
            assertEquals(5, Regex("texture2D").findAll(shader).count())
            assertTrue(shader.contains("denoiseHdr(rgb, north, south, west, east, uDenoise, threshold, edgeMask)"))
            assertTrue(shader.contains("edgeMask = max(edgeMask, edge)"))
            assertTrue(shader.contains("sharpGain += uSharpness * edgeMask *"))
            assertTrue(shader.contains(if (hlg) "NOISE_SLOPE = 0.14;" else "NOISE_SLOPE = 0.22;"))
        }
    }

    @Test fun exoUsesLinearHdrAndPreservesAlphaWithOptionalSharpeningInOnePass() {
        val shader = exoMidtoneFragmentShader()
        assertTrue(shader.contains(HdrMidtones.linearUniformGlsl()))
        assertTrue(shader.contains("uniform highp float uMidtoneLogGain;"))
        assertTrue(Regex("uMidtoneLogGain").findAll(shader).count() >= 2)
        assertTrue(shader.contains("vec4(adjusted, source.a)"))
        assertTrue(shader.contains("vec3(0.2627, 0.6780, 0.0593)"))
        assertTrue(shader.contains("if (uSharpness > 0.0)"))
        assertTrue(shader.contains("const float PEAK = 10.0;"))
        assertTrue(exoMidtoneFragmentShader(hlg = true).contains("const float PEAK = 1.0;"))
        assertEquals(1, Regex("texture2D").findAll(shader.substringAfter("void main()")).count())
    }
}
