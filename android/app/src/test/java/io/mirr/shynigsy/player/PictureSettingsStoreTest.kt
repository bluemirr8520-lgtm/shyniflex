package io.mirr.shynigsy.player

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PictureSettingsStoreTest {
    @Test fun manualHdrIsIndependentAcrossUpgradeAndReset() {
        val prefs = MemoryPreferences()
        val store = PictureSettingsStore(prefs)
        val sdr = PictureSettings(-1, 20, 9, darkNoise = 2, sharpness = 15)
        store.writeCurrent(sdr)
        store.writeMidtonePercent(19)
        assertTrue(store.readHdrPicture().isNeutral)
        store.writeHdrPicture(PictureSettings(13, -5, -32, redTone = -8, darkNoise = 2,
            sharpness = 24, colorMatching = true))
        removeRetiredVideoSettings(prefs, MemoryPreferences())
        val reopened = PictureSettingsStore(prefs)
        assertEquals(PictureSettings(13, -5, -32, darkNoise = 2, sharpness = 24), reopened.readHdrPicture())
        reopened.writeHdrPicture(PictureSettings())
        assertTrue(store.readHdrPicture().isNeutral)
        assertEquals(19, store.readMidtonePercent())
        assertEquals(sdr, store.readCurrent())
    }

    @Test fun badHdrPreferencesFailNeutralAndControlsStayBounded() {
        val prefs = MemoryPreferences()
        val store = PictureSettingsStore(prefs)
        prefs.edit().putString("picture_hdr_manual_v1", "invalid").apply()
        assertTrue(store.readHdrPicture().isNeutral)
        store.writeHdrPicture(PictureSettings(99, -99, 500, sharpness = 51))
        assertEquals(PictureSettings(50, -50, 100, sharpness = 50), store.readHdrPicture())
        assertTrue(PictureSettings(redTone = 10, colorMatching = true).hdrControls().isNeutral)
    }

    @Test fun hdrNoiseStartsOffAndRoundTripsIndependentlyOfSdr() {
        val prefs = MemoryPreferences()
        val store = PictureSettingsStore(prefs)
        store.writeCurrent(PictureSettings(darkNoise = 2))
        assertTrue(store.readHdrPicture().isNeutral)
        for (level in listOf(1, 2, 0)) {
            store.writeHdrPicture(PictureSettings(darkNoise = level))
            val reopened = PictureSettingsStore(prefs)
            assertEquals(PictureSettings(darkNoise = level), reopened.readHdrPicture())
            assertEquals(level == 0, reopened.readHdrPicture().isNeutral)
            assertEquals(2, reopened.readCurrent().darkNoise)
        }
    }

    @Test fun hdrNoiseDefaultsToOffForOldProfileAndClampsInvalidLevels() {
        val prefs = MemoryPreferences()
        val old = JSONObject(encodePictureSettings(PictureSettings(brightness = 12)))
        old.remove("darkNoise")
        prefs.edit().putString("picture_hdr_manual_v1", old.toString()).apply()
        assertEquals(PictureSettings(brightness = 12), PictureSettingsStore(prefs).readHdrPicture())
        assertEquals(2, PictureSettings(darkNoise = 99).hdrControls().darkNoise)
        assertTrue(PictureSettings(darkNoise = -1).hdrControls().isNeutral)
    }

    @Test fun hdrMidtonePreferenceIsIndependentOfSdrAndSurvivesZero() {
        val prefs = MemoryPreferences()
        val store = PictureSettingsStore(prefs)
        val sdr = PictureSettings(brightness = -6, contrast = 7, saturation = 10, sharpness = 5)
        store.writeCurrent(sdr)
        assertNull(store.readMidtonePercent())
        for (gain in listOf(0, 40, 21)) {
            store.writeMidtonePercent(gain)
            removeRetiredVideoSettings(prefs, MemoryPreferences())
            assertEquals(gain, PictureSettingsStore(prefs).readMidtonePercent())
            assertEquals(sdr, store.readCurrent())
        }
        store.writeMidtonePercent(null)
        assertNull(store.readMidtonePercent())
        prefs.edit().putString("hdr10_midtone_lift_v1", "legacy").apply()
        assertNull(store.readMidtonePercent())
        prefs.edit().putInt("hdr10_midtone_lift_v1", 999).apply()
        assertNull(store.readMidtonePercent())
        assertEquals(sdr, store.readCurrent())
    }


    @Test fun retiredShaderSelectionIsRemovedWithoutRewritingOtherPreferences() {
        val removed = listOf("c4f16", "c4f32").flatMap { model ->
            listOf("neutral", "dn", "ds").map { variant -> "plezy/artcnn_${model}_$variant" }
        }
        for (id in removed + listOf("plezy/nvscaler", "plezy/anime4k_hq_modeCA", 12)) {
            val preferences = MemoryPreferences()
            val original = PictureSettings(4, 3, -2, darkNoise = 1)
            val stored = JSONObject(encodePictureSettings(original))
                .put("libraryShaderId", id).put("futureSetting", "preserved")
            preferences.edit().putString("picture_settings_v1", stored.toString()).apply()
            val store = PictureSettingsStore(preferences)
            assertEquals(original, store.readCurrent())
            assertEquals(original, store.readCurrent())
            val migrated = JSONObject(preferences.getString("picture_settings_v1", null)!!)
            assertFalse(migrated.has("libraryShaderId"))
            assertEquals("preserved", migrated.getString("futureSetting"))
        }
    }

    @Test fun legacyShaderModeIsRemovedWithoutLosingSupportedShadersOrManualSettings() {
        for (id in listOf(null, "plezy/quality_upscale", "plezy/quality_detail", "plezy/quality_deband")) {
            val original = PictureSettings(4, 3, -2, libraryShaderId = id, darkNoise = 2)
            for (mode in listOf(true, false, "false", 0, JSONObject.NULL)) {
                val preferences = MemoryPreferences()
                val raw = JSONObject(encodePictureSettings(original)).put("shaderRealtime", mode)
                preferences.edit().putString("picture_settings_v1", raw.toString()).apply()
                val store = PictureSettingsStore(preferences)
                assertEquals(original, store.readCurrent())
                assertFalse(JSONObject(preferences.getString("picture_settings_v1", null)!!).has("shaderRealtime"))
                val beforeReopen = preferences.all
                assertEquals(original, PictureSettingsStore(preferences).readCurrent())
                assertEquals(beforeReopen, preferences.all)
            }
        }
    }

    @Test fun retiredShaderCannotTurnManualValuesIntoMigratableDefaults() {
        val manual = PictureSettings(brightness = 8, redTone = -8, darkNoise = 1)
        for (migrated in listOf(false, true)) {
            val preferences = MemoryPreferences()
            val raw = JSONObject(encodePictureSettings(manual))
                .put("libraryShaderId", "plezy/nvscaler").put("shaderRealtime", true)
            preferences.edit().putString("picture_settings_v1", raw.toString())
                .putBoolean("picture_smooth_playback_migrated_v1", migrated).apply()
            val store = PictureSettingsStore(preferences)
            assertEquals(manual, store.readCurrent())
            assertEquals(manual, PictureSettingsStore(preferences).readCurrent())
        }
    }

    @Test fun clearingRetiredShaderPreferencesDoesNotOverwriteDamagedStorage() {
        for (raw in listOf("", "{broken", "[]", "null", """{"shaderRealtime":false""")) {
            val preferences = MemoryPreferences()
            preferences.edit().putString("picture_settings_v1", raw).apply()
            assertEquals(PictureSettings(), PictureSettingsStore(preferences).readCurrent())
            assertEquals(raw, preferences.getString("picture_settings_v1", null))
        }
    }

    @Test fun explicitLegacyModeWithNoShaderProtectsManualSettingsThatMatchOldDefaults() {
        val manual = PictureSettings(brightness = 8, redTone = -8, darkNoise = 1)
        val preferences = MemoryPreferences()
        val raw = JSONObject(encodePictureSettings(manual)).put("shaderRealtime", false)
        preferences.edit().putString("picture_settings_v1", raw.toString()).apply()
        val store = PictureSettingsStore(preferences)
        assertEquals(manual, store.readCurrent())
        assertEquals(manual, PictureSettingsStore(preferences).readCurrent())
    }

    @Test fun freshStorageUsesPlezyDefaultsWithoutWritingPreferences() {
        val preferences = MemoryPreferences()
        val store = PictureSettingsStore(preferences)
        assertEquals(PictureSettings(), store.readCurrent())
        assertTrue(preferences.all.isEmpty())
        assertEquals(0, store.readCurrent().darkNoise)
    }

    @Test fun previousDefaultMigratesOnceAndExplicitChoicesRemain() {
        val oldDefaults = listOf(PictureSettings(brightness = 8, redTone = -8, darkNoise = 1))
        for (oldDefault in oldDefaults) {
            val preferences = MemoryPreferences()
            preferences.edit().putString("picture_settings_v1", encodePictureSettings(oldDefault)).apply()
            val store = PictureSettingsStore(preferences)
            assertEquals(PictureSettings(), store.readCurrent())
            assertEquals(PictureSettings(), PictureSettingsStore(preferences).readCurrent())
            store.writeCurrent(oldDefault)
            assertEquals(oldDefault.normalized(), PictureSettingsStore(preferences).readCurrent())
        }

        val customPrefs = MemoryPreferences()
        for (custom in listOf(PictureSettings(brightness = 2, balanced = true),
                PictureSettings(brightness = 8, redTone = -7, darkNoise = 1),
                PictureSettings(brightness = 8, redTone = -8, darkNoise = 2),
                PictureSettings(brightness = 8, redTone = -8, darkNoise = 1, libraryShaderId = "plezy/quality_detail"))) {
            customPrefs.edit().putString("picture_settings_v1", encodePictureSettings(custom)).apply()
            assertEquals(custom.normalized(), PictureSettingsStore(customPrefs).readCurrent())
        }
    }

    @Test fun persistedManualSettingsRemainSavedAndRetiredBalancedFlagStaysOff() {
        val preferences = MemoryPreferences()
        val store = PictureSettingsStore(preferences)
        for (original in listOf(PictureSettings(), PictureSettings(brightness = 5),
                PictureSettings(brightness = 8, redTone = -8, darkNoise = 1),
                PictureSettings(-12, 3, -22, libraryShaderId = "plezy/quality_detail", redTone = 9, darkNoise = 2),
                PictureSettings(2, 4, 6, balanced = true))) {
            store.writeCurrent(original)
            val before = preferences.all
            assertEquals(original.normalized(), PictureSettingsStore(preferences).readCurrent())
            assertEquals(before, preferences.all)
        }
    }

    @Test fun legacyMissingFieldsDoNotEnableEffectsOrUpgradeMatchingOldDefaults() {
        val preferences = MemoryPreferences()
        val store = PictureSettingsStore(preferences)
        for (brightness in listOf(0, 5, 8)) {
            val legacy = """{"schema":1,"brightness":$brightness,"contrast":0,"saturation":0,"hdrStyle":true}"""
            preferences.edit().putString("picture_settings_v1", legacy).apply()
            val before = preferences.all
            assertEquals(PictureSettings(brightness = brightness), store.readCurrent())
            assertEquals(before, preferences.all)
        }
    }

    @Test fun previousBalancedOnlyDefaultIsNeutralForEveryMigrationState() {
        for (migrated in listOf(false, true)) {
            val preferences = MemoryPreferences()
            val legacy = JSONObject(encodePictureSettings(PictureSettings())).put("balanced", true).toString()
            preferences.edit().putString("picture_settings_v1", legacy)
                .putBoolean("picture_plezy_default_migrated_v1", migrated).apply()
            assertEquals(PictureSettings(), PictureSettingsStore(preferences).readCurrent())
        }
    }

    @Test fun currentVideoSettingsSurviveANewStoreWithoutTouchingPlaybackOrSubtitleSettings() {
        val preferences = MemoryPreferences()
        preferences.edit().putString("subtitle_font", "system").putFloat("playback_speed", 1.5f)
            .putInt("resize_mode", 4).putString("playback_engine", "exo").apply()
        val expected = PictureSettings(14, -12, 25)
        PictureSettingsStore(preferences).writeCurrent(expected)
        assertEquals(expected, PictureSettingsStore(preferences).readCurrent())
        assertEquals("system", preferences.getString("subtitle_font", null))
        assertEquals(1.5f, preferences.getFloat("playback_speed", 0f), 0f)
        assertEquals(4, preferences.getInt("resize_mode", -1))
        assertEquals("exo", preferences.getString("playback_engine", null))
        assertEquals(6, preferences.all.size)
    }

    @Test fun upgradeClearsHdrRefreshAndSavedLooksWithoutTouchingActiveSdrOrPlayback() {
        val settings = MemoryPreferences()
        val hdr = MemoryPreferences()
        val active = PictureSettings(11, -4, 5, sharpness = 12, darkNoise = 1, libraryShaderId = "plezy/quality_detail")
        val encoded = encodePictureSettings(active)
        settings.edit().putString("picture_settings_v1", encoded).putBoolean("continuous_playback", true)
            .putString("subtitle_language", "ko").putString("account", "keep").apply()
        val expected = settings.all
        settings.edit().putBoolean("mpv_match_tv_refresh", true).putBoolean("mpv_hdr_enabled", true)
            .putInt("mpv_hdr_brightness", -2).putInt("mpv_hdr_contrast", 8).putInt("mpv_hdr_saturation", 10)
            .putString("picture_presets_v1", "old").putString("picture_selected_preset_v1", "custom").apply()
        hdr.edit().putBoolean("mpv_hdr_enabled", true).putString("picture_settings_v1", encoded)
            .putString("picture_presets_v1", "hdr").putString("picture_selected_preset_v1", "hdr-selected").apply()
        repeat(2) {
            removeRetiredVideoSettings(settings, hdr)
            assertTrue(hdr.all.isEmpty())
            assertEquals(expected + ("picture_plezy_default_migrated_v1" to true), settings.all)
            assertEquals(active, PictureSettingsStore(settings).readCurrent())
        }
        val adjusted = active.copy(brightness = -2)
        PictureSettingsStore(settings).writeCurrent(adjusted)
        removeRetiredVideoSettings(settings, hdr)
        assertEquals(adjusted, PictureSettingsStore(settings).readCurrent())
    }

    @Test fun removingSelectionPreservesExplicitSdrEvenWhenItMatchesOldDefaults() {
        val settings = MemoryPreferences()
        val chosen = PictureSettings(brightness = 8, redTone = -8, darkNoise = 1)
        settings.edit().putString("picture_settings_v1", encodePictureSettings(chosen))
            .putString("picture_selected_preset_v1", "old-selection").apply()
        removeRetiredVideoSettings(settings, MemoryPreferences())
        val store = PictureSettingsStore(settings)
        assertEquals(chosen, store.readCurrent())
    }

    @Test fun damagedRetiredStorageCannotBlockStartupOrAffectManualValues() {
        val settings = MemoryPreferences()
        val hdr = MemoryPreferences()
        removeRetiredVideoSettings(settings, hdr)
        assertTrue(settings.all.isEmpty())
        settings.edit().putBoolean("picture_settings_v1", true).putInt("picture_presets_v1", 99)
            .putString("mpv_match_tv_refresh", "invalid").apply()
        hdr.edit().putInt("mpv_hdr_enabled", 12).apply()
        removeRetiredVideoSettings(settings, hdr)
        assertTrue(hdr.all.isEmpty())
        assertEquals(mapOf("picture_settings_v1" to true), settings.all)
        val store = PictureSettingsStore(settings)
        assertEquals(PictureSettings(), store.readCurrent())
        settings.edit().putString("picture_settings_v1", "bad json").apply()
        assertEquals(PictureSettings(), store.readCurrent())
        val manual = PictureSettings(5, 2, -4, sharpness = 15)
        store.writeCurrent(manual)
        assertEquals(manual, PictureSettingsStore(settings).readCurrent())
    }

    internal class MemoryPreferences : SharedPreferences {
        private val values = linkedMapOf<String, Any>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") ((values[key] as? Set<String>)?.toMutableSet() ?: defValues)
        override fun getInt(key: String?, defValue: Int) = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long) = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float) = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = values[key] as? Boolean ?: defValue
        override fun contains(key: String?) = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearing = false
            private fun put(key: String?, value: Any?): SharedPreferences.Editor = apply { pending[requireNotNull(key)] = value }
            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values?.toSet())
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?) = put(key, null)
            override fun clear(): SharedPreferences.Editor = apply { clearing = true }
            override fun commit(): Boolean {
                if (clearing) this@MemoryPreferences.values.clear()
                pending.forEach { (key, value) -> if (value == null) this@MemoryPreferences.values.remove(key)
                    else this@MemoryPreferences.values[key] = value }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
