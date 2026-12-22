package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.DeviceColorCalibration
import io.mirr.shynigsy.player.HdrPictureSettings
import io.mirr.shynigsy.player.HdrPictureStore
import io.mirr.shynigsy.player.PicturePresetStoreTest
import io.mirr.shynigsy.player.PictureSettings
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MpvHdrPictureTest {
    @get:Rule val folder = TemporaryFolder()
    private val sdr = PictureSettings(brightness = 4, contrast = 8, saturation = -3, sharpness = 16)
    private val hdr = HdrPictureSettings(enabled = true, brightness = 12, contrast = 8, saturation = -14)
    private val metadata = mutableMapOf(
        "video-params/gamma" to "pq", "video-params/colormatrix" to "bt.2020-ncl",
        "hwdec-current" to "mediacodec-copy",
    )

    @Test fun storedHdrSlidersAreIndependentAndOffUntilEnabled() {
        val preferences = PicturePresetStoreTest.MemoryPreferences()
        val hdrPreferences = PicturePresetStoreTest.MemoryPreferences()
        preferences.edit().putString("picture_settings_v1", "sdr-preset").apply()
        val store = HdrPictureStore(hdrPreferences, preferences)
        assertEquals(HdrPictureSettings(), store.read())
        assertFalse(store.read().active)
        assertFalse(HdrPictureSettings(enabled = true).active)
        store.write(HdrPictureSettings(true, 99, -200, 160, 60, 3, "plezy/quality_detail"))
        assertEquals(HdrPictureSettings(true, 50, -50, 100, 50, 2, "plezy/quality_detail"),
            HdrPictureStore(hdrPreferences, preferences).read())
        store.write(hdr.copy(enabled = false))
        val reopened = HdrPictureStore(hdrPreferences, preferences).read()
        assertFalse(reopened.active)
        assertEquals(hdr, reopened.copy(enabled = true))
        assertEquals("sdr-preset", preferences.getString("picture_settings_v1", null))
    }

    @Test fun hdrOnlyEffectsRespectOffDrmAndMetadataAndCoalesceOnlyRepeatedSharpnessSteps() {
        val first = HdrPictureSettings(enabled = true, sharpness = 1, darkNoise = 1,
            libraryShaderId = "plezy/quality_detail")
        assertTrue(first.active)
        val next = first.copy(sharpness = 50)
        assertTrue(deferMpvSharpness(first, next, 125, 200))
        assertFalse(deferMpvSharpness(first, next.copy(enabled = false), 125, 200))
        assertFalse(deferMpvSharpness(first, first.copy(sharpness = 0), 125, 200))
        assertFalse(deferMpvSharpness(first, next.copy(darkNoise = 2), 125, 200))
        assertFalse(deferMpvSharpness(first, next, 200, 200))
        assertEquals(MpvEqualizer(sharpness = 50), mpvEqualizer(sdr, next, true, metadata::get))
        assertEquals(next, effectiveMpvHdrPicture(next, true, metadata::get))
        assertNull(effectiveMpvHdrPicture(next.copy(enabled = false), true, metadata::get))
        assertNull(effectiveMpvHdrPicture(next, false, metadata::get))
        metadata["video-params/gamma"] = "hlg"
        assertEquals(next, effectiveMpvHdrPicture(next, true, metadata::get))
        metadata["video-params/colormatrix"] = "dolbyvision"
        assertNull(effectiveMpvHdrPicture(next, true, metadata::get))
        metadata["video-params/colormatrix"] = "bt.709"
        metadata["video-params/gamma"] = "bt.1886"
        assertNull(effectiveMpvHdrPicture(next, true, metadata::get))
        metadata.remove("video-params/gamma")
        assertNull(effectiveMpvHdrPicture(next, true, metadata::get))
    }

    @Test fun fullHdrRangePreservesExistingGainAndAppliesRgbOrYuvSaturationOnce() {
        val extreme = HdrPictureSettings(true, -50, 50, -100)
        assertEquals(MpvEqualizer(-6.25, 12.5, -100.0, -12.5), mpvEqualizer(sdr, extreme, true, metadata::get))
        metadata["hwdec-current"] = "mediacodec"
        assertEquals(MpvEqualizer(-6.25, 12.5, 0.0, -12.5, hdrRgbSaturation = -100),
            mpvEqualizer(sdr, extreme, true, metadata::get))
        assertTrue("min(0.0 / 100.0," in mpvHdrSaturationShaderSource(-100))
        assertTrue("min(200.0 / 100.0," in mpvHdrSaturationShaderSource(100))
    }

    @Test fun spatialEffectsShareOnePassAndCannotLeakAcrossSdrOrRestoreAStaleHook() {
        val posted = LinkedBlockingQueue<() -> Unit>()
        fun next() = requireNotNull(posted.poll(5, TimeUnit.SECONDS))
        val applied = mutableListOf<List<File>>()
        val failed = mutableListOf<String>()
        val chain = MpvShaderChain(folder.root, { emptyList() }, { error("No assets expected") },
            { MpvShaderGpu() }, { posted.add(it) }, { applied.add(it) }, { fail() },
            noiseUnavailable = { fail() }, hdrShaderUnavailable = { failed.add(it) },
            hdrSpatialUnavailable = { failed.add("spatial") })
        try {
            val detail = HdrPictureSettings(enabled = true, sharpness = 34, darkNoise = 2,
                libraryShaderId = "plezy/quality_detail")
            chain.setSpatialEffects(2, sharpness = 34)
            next().invoke()
            assertTrue("SDR" in applied.last().single().readText())
            chain.setHdrEffects(detail, 0)
            assertTrue(applied.last().isEmpty())
            next().invoke()
            val shader = applied.last().single().readText()
            assertTrue("0.2627, 0.6780, 0.0593" in shader)
            assertTrue("0.70 * dark" in shader)
            assertTrue("0.22 + 0.65 * 34.0 / 50.0" in shader)
            assertFalse("SDR" in shader)
            chain.setHdrEffects(detail.copy(libraryShaderId = "plezy/quality_deband"), 0)
            next().invoke()
            assertTrue("dither / 1023.0" in applied.last().single().readText())
            chain.rendererFailed()
            next().invoke()
            assertEquals(listOf("plezy/quality_deband"), failed)
            assertTrue(applied.last().isEmpty())
            chain.setHdrEffects(detail.copy(libraryShaderId = null), 0)
            next().invoke()
            chain.rendererFailed()
            next().invoke()
            assertEquals(listOf("plezy/quality_deband", "spatial"), failed)
            chain.setHdrEffects(detail, 0)
            val stale = next()
            chain.select(null)
            chain.setSpatialEffects(1)
            next().invoke()
            stale()
            assertTrue("SDR" in applied.last().single().readText())
            chain.setHdrEffects(detail.copy(enabled = false), 0)
            assertTrue(applied.last().isEmpty())
        } finally {
            chain.close()
        }
    }

    @Test fun upscaleUsesOnlyGeometricAssetAndReportsFailuresToTheRightProfile() {
        val posted = LinkedBlockingQueue<() -> Unit>()
        fun next() = requireNotNull(posted.poll(5, TimeUnit.SECONDS))
        val applied = mutableListOf<List<File>>()
        val failed = mutableListOf<String>()
        val id = "plezy/quality_upscale"
        val chain = MpvShaderChain(folder.root, { listOf("shaders/plezy/fixture/upscale.glsl") },
            { "upscale".byteInputStream() }, { MpvShaderGpu() }, { posted.add(it) }, { applied.add(it) },
            { failed.add("SDR $it") }, hdrShaderUnavailable = { failed.add("HDR $it") },
            hdrSpatialUnavailable = { failed.add("spatial") })
        try {
            val upscale = HdrPictureSettings(enabled = true, libraryShaderId = id)
            chain.setHdrEffects(upscale, 0)
            next().invoke()
            assertEquals("upscale", applied.last().single().readText())
            chain.rendererFailed(MpvShaderFailure.TEXTURE_ALLOCATION)
            next().invoke()
            assertEquals(listOf("HDR $id"), failed)
            chain.select(id)
            next().invoke()
            chain.rendererFailed()
            next().invoke()
            assertEquals(listOf("HDR $id", "SDR $id"), failed)
            val spatial = HdrPictureSettings(enabled = true, sharpness = 17)
            chain.setHdrEffects(spatial, 0)
            next().invoke()
            chain.rendererFailed()
            next().invoke()
            assertEquals("spatial", failed.last())
            chain.setHdrEffects(spatial.copy(libraryShaderId = id), 0)
            next().invoke()
            assertEquals("upscale", applied.last().single().readText())
            chain.setHdrEffects(spatial, 0)
            assertTrue(applied.last().isEmpty())
            chain.setHdrEffects(HdrPictureSettings(), 0)
            chain.setHdrEffects(spatial, 0)
            next().invoke()
            assertTrue("HDR spatial" in applied.last().single().readText())
        } finally {
            chain.close()
        }
    }

    @Test fun hdrBindsOnlyOnSupportedSourcesAndClearsGammaForTheNextSdrItem() {
        fun eq(eligible: Boolean = true) = mpvEqualizer(sdr, hdr, eligible, metadata::get)
        assertEquals(MpvEqualizer(), mpvEqualizer(sdr, hdr.copy(enabled = false), true, metadata::get))
        assertEquals(MpvEqualizer(), mpvEqualizer(sdr, HdrPictureSettings(true), true, metadata::get))
        assertEquals(MpvEqualizer(-1.0, 2.0, -14.0, gamma = 3.0), eq())
        assertEquals(MpvEqualizer(), eq(false)) // detached, protected or new source
        metadata["video-params/gamma"] = "hlg"
        assertEquals(MpvEqualizer(-1.0, 2.0, -14.0, gamma = 3.0), eq())
        metadata.remove("video-params/colormatrix")
        assertEquals(MpvEqualizer(), eq())
        metadata["video-params/colormatrix"] = "dolbyvision"
        assertEquals(MpvEqualizer(), eq())
        metadata["video-params/gamma"] = "bt.1886"
        metadata["video-params/colormatrix"] = "bt.709"
        assertEquals(MpvEqualizer(4.0, 8.0, -3.0, gamma = 0.0, sharpness = 16), eq())
    }

    @Test fun androidRgbMappingUsesExactlyOneSaturationCorrection() {
        metadata["hwdec-current"] = "mediacodec"
        val rgb = mpvEqualizer(sdr, hdr, true, metadata::get)
        assertEquals(0.0, rgb.saturation, 0.0)
        assertEquals(-14, rgb.hdrRgbSaturation)
        assertEquals(0, mpvEqualizer(sdr, hdr.copy(saturation = 0), true, metadata::get).hdrRgbSaturation)
        metadata["hwdec-current"] = "mediacodec-copy"
        assertEquals(0, mpvEqualizer(sdr, hdr, true, metadata::get).hdrRgbSaturation)
        metadata["video-params/colormatrix"] = "rgb"
        assertEquals(rgb, mpvEqualizer(sdr, hdr, true, metadata::get))
    }

    @Test fun staleHdrHookNeverAppliesAfterReturningToSdrOrTurningItOff() {
        val posted = LinkedBlockingQueue<() -> Unit>()
        fun next() = requireNotNull(posted.poll(5, TimeUnit.SECONDS))
        val applied = mutableListOf<List<File>>()
        var failures = 0
        val chain = MpvShaderChain(folder.root, { emptyList() }, { error("No assets expected") },
            { MpvShaderGpu() }, { posted.add(it) }, { applied.add(it) }, { fail() },
            deviceColorUnavailable = { fail() }, hdrSaturationUnavailable = { failures++ })
        try {
            val neutral = DeviceColorCalibration()
            val sdrColor = DeviceColorCalibration(temperature = 4)
            chain.setDeviceColor(neutral, -100)
            next().invoke()
            assertTrue(applied.last().single().readText().contains("HDR RGB saturation"))
            assertTrue("min(0.0 / 100.0," in applied.last().single().readText())
            chain.setDeviceColor(neutral, -12)
            val delayedHdr = next()
            chain.setDeviceColor(sdrColor)
            assertTrue(applied.last().isEmpty())
            next().invoke()
            delayedHdr()
            assertTrue(chain.deviceColorReady(sdrColor))
            assertFalse(applied.last().single().readText().contains("HDR RGB saturation"))
            chain.setDeviceColor(neutral, -14)
            next().invoke()
            chain.rendererFailed()
            next().invoke()
            assertEquals(1, failures)
            assertTrue(applied.last().isEmpty())
            chain.setDeviceColor(neutral)
            assertTrue(chain.deviceColorReady(neutral))
        } finally {
            chain.close()
        }
    }
}
