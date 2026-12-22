package io.mirr.shynigsy.player

import org.junit.Assert.*
import org.junit.Test

class HdrPictureControlsTest {
    private val legacy = PicturePresetStoreTest.MemoryPreferences()
    private val hdr = PicturePresetStoreTest.MemoryPreferences()
    private fun reopen() = HdrPictureStore(hdr, legacy)

    @Test fun importOldSlidersOnceEvenWhenDisabled() {
        legacy.edit().putBoolean("mpv_hdr_enabled", false).putInt("mpv_hdr_brightness", 8)
            .putInt("mpv_hdr_contrast", -9).putInt("mpv_hdr_saturation", 20).apply()
        assertEquals(HdrPictureSettings(false, 8, -9, 20), reopen().read())
        val custom = HdrPictureSettings(true, 50, -50, -100, 50, 2, "plezy/quality_detail")
        reopen().write(custom)
        assertEquals(custom, reopen().read())
        reopen().write(custom.copy(enabled = false))
        assertFalse(reopen().read().active)
        assertEquals(custom, reopen().read().copy(enabled = true))
        assertEquals(8, legacy.getInt("mpv_hdr_brightness", 0))
    }

    @Test fun sdrAndHdrKeepIndependentPresetsAndShaderSelections() {
        val sdr = PicturePresetStore(legacy)
        val base = PictureSettings(brightness = 3, sharpness = 7, libraryShaderId = "plezy/quality_upscale")
        sdr.writeCurrent(base)
        val original = sdr.save("영화관", base)
        assertTrue(sdr.selectAppliedPreset(original.id, base))
        legacy.edit().putBoolean("mpv_hdr_enabled", true).putInt("mpv_hdr_brightness", -8).apply()
        val store = reopen()
        assertEquals(HdrPictureSettings(true, -8), store.read())
        val look = PictureSettings(-38, 40, 80, sharpness = 31, darkNoise = 1, libraryShaderId = "plezy/quality_deband")
        store.write(look.asHdr(true))
        val saved = store.presets.save("영화관", look)
        assertEquals(look.colorsOnly(), saved.settings)
        assertTrue(store.presets.selectAppliedPreset(saved.id, look))
        store.write(look.asHdr(false))
        assertEquals(saved, reopen().presets.currentPreset())
        assertEquals(look, reopen().read().picture())
        reopen().presets.delete(saved.id)
        assertTrue(reopen().presets.list().isEmpty())
        assertEquals(original, sdr.currentPreset())
        assertEquals(base, sdr.readCurrent())
    }

    @Test fun spatialControlsWorkAloneAndIgnoreInvalidOrSdrOnlyFields() {
        assertTrue(HdrPictureSettings(true, sharpness = 1).active)
        assertTrue(HdrPictureSettings(true, darkNoise = 2).active)
        assertTrue(HdrPictureSettings(true, libraryShaderId = "plezy/quality_upscale").active)
        val invalid = PictureSettings(-60, 87, 123, sharpness = 90, darkNoise = -1,
            libraryShaderId = "removed", redTone = 16, colorMatching = true)
        assertEquals(PictureSettings(-50, 50, 100, sharpness = 50), invalid.asHdr(true).picture())
        assertFalse(HdrPictureSettings(true, libraryShaderId = "removed").normalized().active)
    }
}
