package io.mirr.shynigsy.player

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ColorConsistencyTest {
    @Test fun defaultsKeepTheOriginalPipelineAndNeverWriteOtherPreferences() {
        val preferences = PicturePresetStoreTest.MemoryPreferences()
        preferences.edit().putString("picture_settings_v1", "existing picture settings")
            .putString("picture_presets_v1", "existing presets").putString("account", "unchanged").apply()
        val previous = HashMap(preferences.all)
        val store = ColorConsistencyStore(preferences)
        assertEquals(ColorConsistencySettings(), store.read())
        assertEquals(previous, preferences.all)
        val calibration = DeviceColorCalibration(2, -3, 4, 5, -6)
        val selected = ColorConsistencySettings(2, true, calibration)
        store.write(selected)
        assertEquals(selected, ColorConsistencyStore(preferences).read())
        previous.forEach { (key, value) -> assertEquals(value, preferences.all[key]) }
        store.write(selected.copy(deviceEnabled = false))
        assertEquals(calibration, store.read().device)
        assertEquals(DeviceColorCalibration(), store.read().effectiveDevice())
    }

    @Test fun rangesAreBoundedAndInvalidStorageCannotEnableCorrection() {
        val extreme = DeviceColorCalibration(Int.MAX_VALUE, Int.MIN_VALUE, 100, -100, 100)
        assertEquals(DeviceColorCalibration(10, -10, 20, -20, 20), extreme.normalized())
        val preferences = PicturePresetStoreTest.MemoryPreferences()
        val store = ColorConsistencyStore(preferences)
        store.write(ColorConsistencySettings(20, true, extreme))
        assertEquals(ColorConsistencySettings(2, true, extreme.normalized()), store.read())
        val good = requireNotNull(preferences.getString("color_consistency_v1", null))
        for (bad in listOf("invalid", "x".repeat(1_025), JSONObject(good).put("schema", 2).toString(),
                JSONObject(good).put("deviceEnabled", "true").toString(),
                JSONObject(good).put("autoLevel", .5).toString(),
                JSONObject(good).put("autoLevel", Long.MAX_VALUE).toString())) {
            preferences.edit().putString("color_consistency_v1", bad).apply()
            assertEquals(ColorConsistencySettings(), store.read())
        }
        preferences.edit().putBoolean("color_consistency_v1", true).apply()
        assertEquals(ColorConsistencySettings(), store.read())
    }

    @Test fun displayCalibrationIsAppliedAfterTheLookAndNeverToHdrOrAlpha() {
        val device = DeviceColorCalibration(3, -4, -6, 12, -8)
        val look = PictureSettings(8, 6, 10)
        val rgb = floatArrayOf(.24f, .43f, .62f)
        val beforeDevice = applyColorMatrix(exoPictureColorMatrix(look), rgb[0], rgb[1], rgb[2])
        val expected = applyColorMatrix(deviceColorMatrix(device), beforeDevice[0], beforeDevice[1], beforeDevice[2])
        val combined = exoPictureColorMatrix(look.copy(deviceColor = device))
        assertArrayEquals(expected, applyColorMatrix(combined, rgb[0], rgb[1], rgb[2]), .00001f)
        assertArrayEquals(identityColorMatrix(), exoPictureColorMatrix(look.copy(deviceColor = device), true), 0f)
        assertEquals(0f, combined[3], 0f); assertEquals(0f, combined[7], 0f)
        assertEquals(0f, combined[11], 0f); assertEquals(1f, combined[15], 0f)
    }

    @Test fun temperatureAndTintHaveSmallIndependentDirectionsAndInverseRestoresRgb() {
        val gray = floatArrayOf(.4f, .4f, .4f)
        val warm = applyColorMatrix(deviceColorMatrix(DeviceColorCalibration(temperature = 20)), .4f, .4f, .4f)
        assertTrue(warm[0] > gray[0]); assertTrue(warm[2] < gray[2]); assertEquals(gray[1], warm[1], .00001f)
        val magenta = applyColorMatrix(deviceColorMatrix(DeviceColorCalibration(tint = 20)), .4f, .4f, .4f)
        assertTrue(magenta[0] > gray[0]); assertTrue(magenta[1] < gray[1]); assertTrue(magenta[2] > gray[2])
        for (profile in listOf(DeviceColorCalibration(), DeviceColorCalibration(10, -10, 20, -20, 20),
                DeviceColorCalibration(-10, 10, -20, 20, -20))) {
            val matrix = deviceColorMatrix(profile)
            assertTrue(matrix.all(Float::isFinite))
            val inverse = requireNotNull(invertColorMatrix(matrix))
            assertArrayEquals(identityColorMatrix(), composeColorMatrices(inverse, matrix), .00001f)
            val sample = applyColorMatrix(matrix, .23f, .41f, .67f)
            assertArrayEquals(floatArrayOf(.23f, .41f, .67f), applyColorMatrix(inverse, sample[0], sample[1], sample[2]), .00001f)
        }
        assertNull(invertColorMatrix(FloatArray(16)))
        assertNull(invertColorMatrix(identityColorMatrix().apply { this[1] = Float.NaN }))
        assertNull(invertColorMatrix(FloatArray(3)))
    }

    @Test fun matchingInstallsOneLiveColorMatrixBeforeItsAdjustmentAndNeverLeaksIntoPresets() {
        val original = PictureSettings(brightness = 4, contrast = -3, saturation = 2)
        val active = original.copy(colorMatching = true, deviceColor = DeviceColorCalibration(temperature = 10))
        val pipeline = ExoPicturePipeline(active, exoPictureGraphPlan(active))
        assertEquals(ExoPictureGraphPlan.COLOR, pipeline.plan)
        assertEquals(1, pipeline.effects.size)
        val effect = requireNotNull(pipeline.color)
        val previous = effect.getMatrix(0, false)
        val previousCopy = previous.copyOf()
        effect.update(active.copy(brightness = 7))
        assertArrayEquals(previousCopy, previous, 0f)
        assertSame(effect, pipeline.effects.single())
        assertEquals(ExoPictureGraphPlan.COLOR, exoPictureGraphPlan(PictureSettings(colorMatching = true)))
        assertArrayEquals(identityColorMatrix(), exoPictureColorMatrix(PictureSettings(colorMatching = true)), 0f)
        assertEquals(original.colorsOnly(), active.colorsOnly())
        assertEquals(original, decodePictureSettings(encodePictureSettings(active)))
        val preferences = PicturePresetStoreTest.MemoryPreferences()
        val store = PicturePresetStore(preferences)
        val saved = store.save("화면 보기", active)
        assertEquals(original, saved.settings)
        store.writeCurrent(active)
        assertTrue(store.selectAppliedPreset(saved.id, active))
        assertEquals(saved, store.currentPreset(active))
    }
}
