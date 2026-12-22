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
        preferences.edit().putString("picture_settings_v1", "sdr-preset").apply()
        val store = HdrPictureStore(preferences)
        assertEquals(HdrPictureSettings(), store.read())
        assertFalse(store.read().active)
        assertFalse(HdrPictureSettings(enabled = true).active)
        store.write(HdrPictureSettings(true, 99, -200, 60))
        assertEquals(HdrPictureSettings(true, 20, -20, 20), HdrPictureStore(preferences).read())
        store.write(hdr.copy(enabled = false))
        val reopened = HdrPictureStore(preferences).read()
        assertFalse(reopened.active)
        assertEquals(hdr, reopened.copy(enabled = true))
        assertEquals("sdr-preset", preferences.getString("picture_settings_v1", null))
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
            chain.setDeviceColor(neutral, -10)
            next().invoke()
            assertTrue(applied.last().single().readText().contains("HDR RGB saturation"))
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
