package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.HdrMidtones
import io.mirr.shynigsy.player.PictureSettings
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MpvHdrPictureTest {
    @get:Rule val folder = TemporaryFolder()
    private val pq = MpvPictureSignal.PQ
    private val hlg = MpvPictureSignal.HLG
    private val dv = MpvPictureSignal.DOLBY_VISION
    private val settings = PictureSettings(8, -9, 20, sharpness = 13)
    private val controls = checkNotNull(mpvHdrAdjustment(pq, settings, true))

    @Test fun decodedTransferWinsIncludingDolbyVisionBaseLayersAndDynamicHdr() {
        val props = mutableMapOf("video-params/colormatrix" to "dolbyvision",
            "current-tracks/video/dolby-vision-profile" to "8", "video-params/scene-avg" to "0.12")
        fun signal() = mpvPictureSignal(MpvPictureSignal.PENDING, props::get)
        assertEquals(dv, signal())
        props["video-params/gamma"] = "pq"
        assertEquals(pq, signal())
        props["video-params/gamma"] = "hlg"
        assertEquals(hlg, signal())
        props["video-params/colormatrix"] = "bt.2020-ncl"
        props["video-params/gamma"] = "pq"
        assertEquals(pq, signal())
        props["video-params/gamma"] = "bt.1886"
        assertEquals(MpvPictureSignal.SDR, signal())
    }

    @Test fun missingMetadataDuringGpuTransitionNeverEnablesSdrAndANewFileStartsNeutral() {
        for (signal in listOf(pq, hlg, dv)) {
            assertEquals(signal, mpvPictureSignal(signal) { null })
            assertEquals(signal, mpvPictureSignal(signal) { "unknown" })
            assertEquals(MpvPictureSignal.SDR, mpvPictureSignal(signal) { "bt.709" })
        }
        assertEquals(MpvPictureSignal.PENDING, mpvPictureSignal(MpvPictureSignal.PENDING) { null })
    }

    @Test fun neutralProtectedAndSdrNeverStartTheManualPass() {
        val extras = PictureSettings(redTone = -4, balanced = true, colorMatching = true,
            libraryShaderId = "plezy/quality_upscale")
        for (signal in listOf(pq, hlg, dv)) {
            assertNull(mpvHdrAdjustment(signal, extras, true))
            assertNull(mpvHdrAdjustment(signal, settings, false))
            assertEquals(MpvHdrAdjustment(signal, 50, -50, 100, 50), mpvHdrAdjustment(signal,
                extras.copy(brightness = 90, contrast = -95, saturation = 175, sharpness = 88), true))
        }
        assertNull(mpvHdrAdjustment(MpvPictureSignal.SDR, settings, true))
        assertNull(mpvHdrAdjustment(MpvPictureSignal.PENDING, settings, true))
    }

    @Test fun hdrNoiseAloneActivatesOnlyForEligibleHdrAndResetRemovesThePass() {
        val noise = PictureSettings(darkNoise = 1)
        for (signal in listOf(pq, hlg, dv)) {
            assertEquals(MpvHdrAdjustment(signal, 0, 0, 0, 0, 1), mpvHdrAdjustment(signal, noise, true))
            assertEquals(2, mpvHdrAdjustment(signal, noise.copy(darkNoise = 3), true)?.darkNoise)
            assertNull(mpvHdrAdjustment(signal, noise, false))
            assertNull(mpvHdrAdjustment(signal, noise.copy(darkNoise = 0), true))
        }
        assertNull(mpvHdrAdjustment(MpvPictureSignal.SDR, noise, true))
        assertNull(mpvHdrAdjustment(MpvPictureSignal.PENDING, noise, true))
    }

    @Test fun noiseAndSharpeningShareNeighboursAndAvoidRestoringFilteredNoise() {
        val lifted = HdrMidtones.Profile(24)
        for (signal in listOf(pq, hlg, dv)) {
            for ((level, strength, threshold) in listOf(Triple(1, "0.45", "0.035"), Triple(2, "0.8", "0.05"))) {
                val noisy = controls.copy(signal = signal, darkNoise = level)
                for (sharp in listOf(0, 32)) {
                    val source = mpvHdrShaderSource(noisy.copy(sharpness = sharp), lifted)
                    assertEquals(1, Regex("//!HOOK ").findAll(source).count())
                    assertEquals(4, Regex("HOOKED_texOff").findAll(source).count())
                    assertEquals(signal == pq, source.contains("liftPqMidtones(result)"))
                    val call = "rgb = denoiseHdr(rgb, north, south, west, east, $strength, $threshold);"
                    assertTrue(source.contains(call))
                    assertTrue(source.indexOf(call) < source.indexOf("float y = dot(rgb, weights)"))
                    assertEquals(sharp > 0, source.contains("float edge = y - dot(weights"))
                    assertEquals(sharp > 0, source.contains("detail *= smoothstep($threshold,"))
                }
            }
        }
    }

    @Test fun adjustmentUsesBt2020AndProtectsHighlightsWithoutExtraTapsForColourAlone() {
        val color = mpvHdrShaderSource(controls.copy(sharpness = 0))
        assertTrue(color.startsWith("//!HOOK MAIN"))
        assertTrue(color.contains("0.2627, 0.6780, 0.0593"))
        assertTrue(color.contains("clamp(delta, -0.22, 0.22)"))
        assertTrue(color.contains("4.0 * y * (1.0 - y)"))
        assertTrue(color.contains("1.0 - adjusted"))
        assertTrue(color.contains("result, color.a"))
        assertFalse(color.contains("HOOKED_texOff"))
        assertFalse(color.contains("denoiseHdr"))
        val sharp = mpvHdrShaderSource(controls)
        assertFalse(sharp.contains("denoiseHdr"))
        assertFalse(sharp.contains("detail *="))
        assertEquals(4, Regex("HOOKED_texOff").findAll(sharp).count())
        assertEquals(1, Regex("//!HOOK ").findAll(sharp).count())
        assertNotEquals(sharp, mpvHdrShaderSource(controls.copy(signal = hlg)))
        assertFalse(sharp.contains("liftPqMidtones"))
    }

    @Test fun verifiedHdr10UsesASingleOutputPassWithTheExistingMidtoneLift() {
        val profile = HdrMidtones.Profile(24)
        val lifted = mpvHdrShaderSource(controls, profile)
        assertTrue(lifted.startsWith("//!HOOK OUTPUT"))
        assertEquals(1, Regex("//!HOOK ").findAll(lifted).count())
        assertTrue(lifted.contains("liftPqMidtones(result)"))
        for (other in listOf(hlg, dv)) {
            val source = mpvHdrShaderSource(controls.copy(signal = other), profile)
            assertTrue(source.startsWith("//!HOOK MAIN"))
            assertFalse(source.contains("liftPqMidtones"))
        }
    }

    private val queue = LinkedBlockingQueue<() -> Unit>()
    private var applied = emptyList<String>()
    private var rejected = 0
    private fun next() = checkNotNull(queue.poll(5, TimeUnit.SECONDS))
    private fun chain() = MpvShaderChain(folder.root, { emptyList() }, { error("Unexpected asset") },
        { MpvShaderGpu() }, { queue.add(it) }, { files -> applied = files.map { it.readText() } },
        { error("Unexpected SDR fallback") }, hdrPictureUnavailable = { rejected++ })

    @Test fun noiseLevelsUseDistinctKeysAndRestoreTheRightCachedShader() {
        val chain = chain()
        try {
            for (level in listOf(0, 1, 2, 1, 0)) {
                val edited = controls.copy(darkNoise = level)
                chain.setHdrMidtones(null, edited)
                next()()
                assertEquals(mpvHdrShaderSource(edited), applied.single())
            }
            assertEquals(3, folder.root.walkTopDown().count { it.extension == "glsl" })
            assertEquals(0, rejected)
        } finally { chain.close() }
    }

    @Test fun staleEditsAreCancelledOnResetSignalChangeAndDetach() {
        val chain = chain()
        try {
            chain.setHdrMidtones(null, controls)
            val stale = next()
            chain.setHdrMidtones(null)
            stale()
            assertTrue(applied.isEmpty())
            chain.setHdrMidtones(null, controls)
            next()()
            assertTrue(chain.activeHdrPicture)
            assertFalse(chain.activeHdrMidtones)
            chain.setHdrMidtones(null, controls.copy(signal = hlg))
            assertTrue(applied.isEmpty())
            val pending = next()
            chain.setHdrMidtones(null)
            pending()
            assertTrue(applied.isEmpty())
            assertFalse(chain.activeHdrPicture)
            assertEquals(0, rejected)
        } finally { chain.close() }
    }

    @Test fun repeatedRemoteEditsKeepOnlyABoundedSetOfGeneratedFiles() {
        val chain = chain()
        try {
            for (level in 0..60) {
                chain.setHdrMidtones(if (level % 2 == 0) HdrMidtones.Profile(24) else null,
                    controls.copy(saturation = level))
                next()()
                assertEquals(1, applied.size)
            }
            val generated = folder.root.walkTopDown().filter { it.extension == "glsl" }.toList()
            assertEquals(MPV_DEVICE_COLOR_CACHE_LIMIT, generated.size)
            assertTrue(generated.any { it.readText() == applied.single() })
            assertEquals(0, rejected)
        } finally { chain.close() }
    }

    @Test fun hdrManualRendererFailureCanRestoreOriginalMidtonesWithoutTouchingSdr() {
        val chain = chain()
        val profile = HdrMidtones.Profile(20)
        try {
            chain.setHdrMidtones(profile, controls)
            next()()
            assertEquals(mpvHdrShaderSource(controls, profile), applied.single())
            assertTrue(chain.activeHdrPicture)
            assertTrue(chain.activeHdrMidtones)
            chain.rendererFailed()
            next()()
            assertFalse(chain.activeHdrPicture)
            assertTrue(applied.isEmpty())
            assertEquals(1, rejected)
            chain.setHdrMidtones(profile)
            next()()
            assertEquals(mpvMidtoneSource(profile), applied.single())
            assertTrue(chain.activeHdrMidtones)
            assertFalse(chain.activeHdrPicture)
        } finally { chain.close() }
    }
}
