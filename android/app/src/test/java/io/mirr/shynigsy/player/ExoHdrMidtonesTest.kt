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
            pq.buildUpon().setCodecs("dvhe.08.06").build(),
            pq.buildUpon().setCodecs("hdr10+").build(),
            pq.buildUpon().setColorInfo(color.buildUpon().setColorTransfer(C.COLOR_TRANSFER_HLG).build()).build(),
            pq.buildUpon().setColorInfo(color.buildUpon().setColorSpace(C.COLOR_SPACE_BT709).build()).build(),
            pq.buildUpon().setColorInfo(color.buildUpon().setColorRange(C.COLOR_RANGE_FULL).build()).build(),
            pq.buildUpon().setColorInfo(color.buildUpon().setLumaBitdepth(8).build()).build(),
        )
        for (format in unsupported) {
            assertFalse(exoMidtoneFormat(format))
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

    @Test fun exoUsesLinearHdrAndPreservesAlphaInOneSample() {
        val shader = exoMidtoneFragmentShader()
        assertTrue(shader.contains(HdrMidtones.linearUniformGlsl()))
        assertTrue(shader.contains("uniform highp float uMidtoneLogGain;"))
        assertTrue(Regex("uMidtoneLogGain").findAll(shader).count() >= 2)
        assertTrue(shader.contains("vec4(liftLinearMidtones(source.rgb), source.a)"))
        assertEquals(1, Regex("texture2D").findAll(shader).count())
    }
}
