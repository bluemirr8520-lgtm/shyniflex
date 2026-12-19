package io.mirr.shynigsy.player

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PicturePresetStoreTest {

    @Test fun sharpnessIdentifiesTheSavedLookEvenAfterRestartAndChangingOnlySharpnessReleasesIt() {
        val prefs = MemoryPreferences()
        val store = PicturePresetStore(prefs)
        val first = PictureSettings(5, 11, 3, darkNoise = 1, sharpness = 18)
        val custom = store.save("따뜻하게", first)
        store.writeCurrent(first)
        assertTrue(store.selectAppliedPreset(custom.id, first))
        val reopened = PicturePresetStore(prefs)
        assertEquals(custom, reopened.currentPreset())
        assertEquals(18, reopened.readCurrent().sharpness)
        reopened.writeCurrent(first.copy(sharpness = 19))
        assertNull(reopened.currentPreset())
        assertEquals(first.colorsOnly(), reopened.list().single().settings)
        val replacement = reopened.save(custom.name, reopened.readCurrent(), custom.id)
        assertEquals(19, replacement.settings.sharpness)
        assertEquals(11, replacement.settings.contrast)
        assertEquals(0, replacement.settings.darkNoise)
    }

    @Test fun smoothPlaybackMigrationChangesOnlyCurrentBooleanAndKeepsRawPresetData() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        val original = PictureSettings(4, 3, -2, libraryShaderId = "plezy/nvscaler", redTone = 9,
            darkNoise = 2, shaderRealtime = false)
        val saved = store.save("유지할 설정", original)
        val raw = JSONObject(encodePictureSettings(original)).put("balanced", true)
            .put("futureField", JSONObject("""{"enabled":true,"values":[1,"keep",null]}""")).toString()
        val rawPresets = JSONObject(preferences.getString("picture_presets_v1", null)!!)
            .put("futurePresetField", "keep").toString()
        preferences.edit().putString("picture_settings_v1", raw).putString("picture_presets_v1", rawPresets)
            .putString("picture_selected_preset_v1", saved.id).putString("playback_engine", "mpv")
            .putInt("resize_mode", 4).putBoolean("picture_plezy_default_migrated_v1", false).apply()
        val before = preferences.all.toMap()
        store.migrateSmoothPlaybackOnce()
        val expectedRaw = JSONObject(raw).put("shaderRealtime", true).toString()
        assertEquals(before + mapOf("picture_settings_v1" to expectedRaw,
            "picture_smooth_playback_migrated_v1" to true), preferences.all)
        assertEquals(original.copy(shaderRealtime = true), store.readCurrent())
        assertEquals(saved, store.currentPreset())
        assertEquals(listOf(saved), store.list())
    }

    @Test fun retiredShaderSelectionIsRemovedWithoutRewritingOtherPreferences() {
        val removed = listOf("c4f16", "c4f32").flatMap { model ->
            listOf("neutral", "dn", "ds").map { variant -> "plezy/artcnn_${model}_$variant" }
        }
        for (id in removed + listOf("plezy/anime4k_hq_modeCA", 12)) {
            val preferences = MemoryPreferences()
            val original = PictureSettings(4, 3, -2, darkNoise = 1, shaderRealtime = false)
            val stored = org.json.JSONObject(encodePictureSettings(original))
                .put("libraryShaderId", id).put("futureSetting", "preserved")
            preferences.edit().putString("picture_settings_v1", stored.toString()).apply()
            val store = PicturePresetStore(preferences)
            store.applyPlezyDefaultsOnce()
            store.migrateSmoothPlaybackOnce()
            assertEquals(original, store.readCurrent())
            assertEquals(original, store.readCurrent())
            val migrated = org.json.JSONObject(preferences.getString("picture_settings_v1", null)!!)
            assertFalse(migrated.has("libraryShaderId"))
            assertEquals("preserved", migrated.getString("futureSetting"))
        }
    }

    @Test fun smoothPlaybackMigrationDoesNotOverrideALaterOriginalShaderChoice() {
        val preferences = MemoryPreferences()
        val original = PictureSettings(4, 3, -2, libraryShaderId = "plezy/nvscaler",
            shaderRealtime = false)
        val store = PicturePresetStore(preferences)
        store.writeCurrent(original)
        store.migrateSmoothPlaybackOnce()
        assertEquals(original.copy(shaderRealtime = true), store.readCurrent())
        store.writeCurrent(original)
        val beforeReopen = preferences.all
        repeat(2) {
            val reopened = PicturePresetStore(preferences)
            reopened.migrateSmoothPlaybackOnce()
            assertEquals(original, reopened.readCurrent())
            assertEquals(beforeReopen, preferences.all)
        }
    }

    @Test fun smoothPlaybackMigrationKeepsFreshAndAlreadyEnabledStorageUnchanged() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        store.migrateSmoothPlaybackOnce()
        assertEquals(mapOf("picture_smooth_playback_migrated_v1" to true), preferences.all)
        assertTrue(store.readCurrent().shaderRealtime)
        for (value in listOf(true, null, "false", 0, JSONObject.NULL)) {
            val other = MemoryPreferences()
            val raw = JSONObject(encodePictureSettings(PictureSettings(brightness = 3))).apply {
                if (value == null) remove("shaderRealtime") else put("shaderRealtime", value)
            }.toString() + " "
            other.edit().putString("picture_settings_v1", raw).apply()
            PicturePresetStore(other).migrateSmoothPlaybackOnce()
            assertEquals(raw, other.getString("picture_settings_v1", null))
            assertTrue(other.getBoolean("picture_smooth_playback_migrated_v1", false))
        }
    }

    @Test fun smoothPlaybackMigrationConsumesDamagedStorageWithoutOverwritingIt() {
        for (raw in listOf("", "{broken", "[]", "null", """{"shaderRealtime":false""")) {
            val preferences = MemoryPreferences()
            preferences.edit().putString("picture_settings_v1", raw).apply()
            val store = PicturePresetStore(preferences)
            store.migrateSmoothPlaybackOnce()
            assertEquals(raw, preferences.getString("picture_settings_v1", null))
            assertTrue(preferences.getBoolean("picture_smooth_playback_migrated_v1", false))
            store.writeCurrent(PictureSettings(shaderRealtime = false))
            PicturePresetStore(preferences).migrateSmoothPlaybackOnce()
            assertFalse(store.readCurrent().shaderRealtime)
        }
        val wrongType = MemoryPreferences()
        wrongType.edit().putBoolean("picture_settings_v1", false).apply()
        PicturePresetStore(wrongType).migrateSmoothPlaybackOnce()
        assertEquals(false, wrongType.all["picture_settings_v1"])
        assertTrue(wrongType.getBoolean("picture_smooth_playback_migrated_v1", false))
    }

    @Test fun enablingRealtimeCannotTurnLegacyManualValuesIntoMigratableDefaults() {
        val preferences = MemoryPreferences()
        val original = PictureSettings(brightness = 8, redTone = -8, darkNoise = 1, shaderRealtime = false)
        preferences.edit().putString("picture_settings_v1", encodePictureSettings(original)).apply()
        val store = PicturePresetStore(preferences)
        store.migrateSmoothPlaybackOnce()
        assertEquals(original.copy(shaderRealtime = true), store.readCurrent())
        assertEquals(original.copy(shaderRealtime = true), PicturePresetStore(preferences).readCurrent())
    }

    @Test fun presetIdentityIgnoresLegacyRedWithoutChangingSavedPresetData() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        val saved = store.save("기존 설정", PictureSettings(4, 3, -2, redTone = -8))
        val savedJson = preferences.getString("picture_presets_v1", null)
        val active = PictureSettings(4, 3, -2, libraryShaderId = "plezy/nvscaler", redTone = 9)
        store.writeCurrent(active)
        assertTrue(store.selectAppliedPreset(saved.id, active))
        assertEquals(saved, PicturePresetStore(preferences).currentPreset())
        store.writeCurrent(active.copy(redTone = 12))
        assertEquals(saved, PicturePresetStore(preferences).currentPreset())
        assertEquals(savedJson, preferences.getString("picture_presets_v1", null))
        assertEquals(-8, store.list().single().settings.redTone)
        store.writeCurrent(active.copy(brightness = 5))
        assertNull(store.currentPreset())
    }

    @Test fun builtinIdentityIgnoresLegacyRedButStillChecksOtherAxes() {
        val store = PicturePresetStore(MemoryPreferences())
        assertEquals("builtin_original", store.currentPreset(PictureSettings(redTone = -8))?.id)
        assertNull(store.currentPreset(PictureSettings(brightness = 1, redTone = -8)))
    }

    @Test fun migrationChangesOnlyOldUnselectedDefaultsOnceAndKeepsPresets() {
        for (old in listOf(PictureSettings(brightness = 8, redTone = -8, darkNoise = 1))) {
            val preferences = MemoryPreferences()
            val store = PicturePresetStore(preferences)
            val saved = store.save("보관", PictureSettings(4, 3, -2, redTone = 9))
            store.writeCurrent(old)
            store.applyPlezyDefaultsOnce()
            assertEquals(PictureSettings(), store.readCurrent())
            assertEquals(listOf(saved), store.list())
            store.writeCurrent(old)
            PicturePresetStore(preferences).applyPlezyDefaultsOnce()
            assertEquals(old.normalized(), store.readCurrent())
        }
    }

    @Test fun migrationPreservesExplicitPresetAndOtherUserSettings() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        val old = PictureSettings(balanced = true)
        val saved = store.save("선택", old)
        store.writeCurrent(old)
        assertTrue(store.selectAppliedPreset(saved.id, old))
        store.applyPlezyDefaultsOnce()
        assertEquals(old.normalized(), store.readCurrent())
        assertEquals(saved, store.currentPreset())

        for (custom in listOf(PictureSettings(4, 3, -2, redTone = -8),
                PictureSettings(balanced = true, darkNoise = 2),
                PictureSettings(balanced = true, libraryShaderId = "plezy/nvscaler"))) {
            val other = PicturePresetStore(MemoryPreferences())
            other.writeCurrent(custom)
            other.applyPlezyDefaultsOnce()
            assertEquals(custom.normalized(), other.readCurrent())
        }
    }

    @Test fun originalShaderModeSurvivesReopenWithoutChangingColorPresetIdentity() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        val original = PictureSettings(4, 3, -2, libraryShaderId = "plezy/nvscaler", shaderRealtime = false)
        val saved = store.save("색상 설정", original)
        store.writeCurrent(original)
        assertTrue(store.selectAppliedPreset(saved.id, original))
        val reopened = PicturePresetStore(preferences)
        assertEquals(original, reopened.readCurrent())
        assertEquals(saved, reopened.currentPreset())
        reopened.writeCurrent(original.copy(shaderRealtime = true))
        assertEquals(saved, reopened.currentPreset())
        assertEquals(listOf(saved), reopened.list())
    }

    @Test fun onlyFreshStorageUsesNeutralDefaultsWithoutWritingPreferences() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        assertEquals(PictureSettings(), store.readCurrent())
        assertTrue(preferences.all.isEmpty())
        assertEquals(0, store.readCurrent().darkNoise)
    }

    @Test fun persistedManualSettingsRemainSavedAndRetiredBalancedFlagStaysOff() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        for (original in listOf(PictureSettings(), PictureSettings(brightness = 5),
                PictureSettings(brightness = 8, redTone = -8, darkNoise = 1),
                PictureSettings(-12, 3, -22, libraryShaderId = "plezy/nvscaler", redTone = 9, darkNoise = 2),
                PictureSettings(2, 4, 6, balanced = true))) {
            store.writeCurrent(original)
            val before = preferences.all
            assertEquals(original.normalized(), PicturePresetStore(preferences).readCurrent())
            assertEquals(before, preferences.all)
        }
    }

    @Test fun legacyMissingFieldsDoNotEnableEffectsOrUpgradeMatchingOldDefaults() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        for (brightness in listOf(0, 5, 8)) {
            val legacy = """{"schema":1,"brightness":$brightness,"contrast":0,"saturation":0,"hdrStyle":true}"""
            preferences.edit().putString("picture_settings_v1", legacy).apply()
            val before = preferences.all
            assertEquals(PictureSettings(brightness = brightness), store.readCurrent())
            assertEquals(before, preferences.all)
        }
    }

    @Test fun oldMigrationFlagsCannotResetCurrentSettingsOrSavedPresetIdentity() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        val original = PictureSettings(-12, 3, -22, libraryShaderId = "plezy/nvscaler", redTone = 9, darkNoise = 2)
        val saved = store.save("기존 설정", original)
        store.writeCurrent(original)
        assertTrue(store.selectAppliedPreset(saved.id, original))
        for (migrated in listOf(false, true)) {
            preferences.edit().putBoolean("picture_default_113_migrated_v1", migrated).apply()
            val before = preferences.all
            val reopened = PicturePresetStore(preferences)
            assertEquals(original, reopened.readCurrent())
            assertEquals(saved, reopened.currentPreset())
            assertEquals(listOf(saved), reopened.list())
            assertEquals(before, preferences.all)
        }
    }

    @Test fun legacyBalancedFlagCannotTurnManualSettingsIntoMigratableDefaults() {
        val previous = PictureSettings(brightness = 8, redTone = -8, darkNoise = 1)
        val saved = PicturePreset("custom_00000000-0000-0000-0000-000000000001", "기존 설정", previous.colorsOnly())
        for (flag in listOf(null, false, true, "false", "true", 0, 1, JSONObject.NULL)) {
            for (migrated in listOf(false, true)) {
                for (selected in listOf(false, true)) {
                    val preferences = MemoryPreferences()
                    val raw = JSONObject(encodePictureSettings(previous)).apply {
                        if (flag == null) remove("balanced") else put("balanced", flag)
                    }.toString()
                    preferences.edit().putString("picture_settings_v1", raw)
                        .putString("picture_presets_v1", encodePicturePresets(listOf(saved)))
                        .putBoolean("picture_plezy_default_migrated_v1", migrated).apply {
                            if (selected) putString("picture_selected_preset_v1", saved.id)
                        }.apply()
                    val store = PicturePresetStore(preferences)
                    store.applyPlezyDefaultsOnce()
                    val shouldMigrate = !migrated && !selected && (flag == null || flag == false)
                    val expected = if (shouldMigrate) PictureSettings() else previous
                    assertEquals(expected, store.readCurrent())
                    assertEquals(expected, PicturePresetStore(preferences).readCurrent())
                    assertEquals(listOf(saved), store.list())
                    if (selected) assertEquals(saved, store.currentPreset())
                    if (!shouldMigrate) assertEquals(raw, preferences.getString("picture_settings_v1", null))
                }
            }
        }
    }

    @Test fun legacyBalancedSettingsAndPresetsStayDisabledAcrossReopenAndSelection() {
        for (migrated in listOf(false, true)) {
            val preferences = MemoryPreferences()
            val active = PictureSettings(4, 2, -3, libraryShaderId = "plezy/nvscaler", darkNoise = 2,
                shaderRealtime = false)
            val saved = PicturePreset("custom_00000000-0000-0000-0000-000000000001", "균형 설정", active.colorsOnly())
            val legacyCurrent = JSONObject(encodePictureSettings(active)).put("balanced", true).toString()
            val legacyPresets = JSONObject(encodePicturePresets(listOf(saved))).apply {
                getJSONArray("presets").getJSONObject(0).getJSONObject("settings").put("balanced", true)
            }.toString()
            preferences.edit().putString("picture_settings_v1", legacyCurrent)
                .putString("picture_presets_v1", legacyPresets).putString("picture_selected_preset_v1", saved.id)
                .putBoolean("picture_plezy_default_migrated_v1", migrated).apply()
            val before = preferences.all
            val store = PicturePresetStore(preferences)
            assertEquals(active, store.readCurrent())
            assertEquals(listOf(saved), store.list())
            assertEquals(saved, store.currentPreset())
            assertEquals(before, preferences.all)
            assertTrue(store.selectAppliedPreset(saved.id, active.copy(balanced = true)))
            store.writeCurrent(active.copy(balanced = true))
            assertFalse(JSONObject(preferences.getString("picture_settings_v1", null)!!).getBoolean("balanced"))
            assertEquals(active, PicturePresetStore(preferences).readCurrent())
            assertEquals(saved, PicturePresetStore(preferences).currentPreset())
            val rewritten = store.save(saved.name, saved.settings.copy(balanced = true), saved.id)
            assertEquals(saved, rewritten)
            assertFalse(JSONObject(preferences.getString("picture_presets_v1", null)!!)
                .getJSONArray("presets").getJSONObject(0).getJSONObject("settings").getBoolean("balanced"))
            assertEquals(listOf(saved), PicturePresetStore(preferences).list())
        }
    }

    @Test fun previousBalancedOnlyDefaultIsNeutralForEveryMigrationState() {
        for (migrated in listOf(false, true)) {
            val preferences = MemoryPreferences()
            val legacy = JSONObject(encodePictureSettings(PictureSettings())).put("balanced", true).toString()
            preferences.edit().putString("picture_settings_v1", legacy)
                .putBoolean("picture_plezy_default_migrated_v1", migrated).apply()
            assertEquals(PictureSettings(), PicturePresetStore(preferences).readCurrent())
            assertEquals("builtin_original", PicturePresetStore(preferences).currentPreset()?.id)
        }
    }

    @Test fun explicitOptimizedDefaultAndOriginalResetKeepNamedPresets() {
        val store = PicturePresetStore(MemoryPreferences())
        val saved = store.save("보관할 설정", PictureSettings(-4, 5, 6, balanced = true))
        store.writeCurrent(PictureSettings(20, 10, 30, libraryShaderId = "plezy/nvscaler", darkNoise = 2))
        store.writeCurrent(defaultAndroidPicture)
        assertEquals(PictureSettings(), store.readCurrent())
        store.writeCurrent(PictureSettings())
        assertEquals(PictureSettings(), store.readCurrent())
        assertEquals("builtin_original", store.currentPreset()?.id)
        assertEquals(listOf(saved), store.list())
    }

    @Test fun currentVideoSettingsSurviveANewStoreWithoutTouchingPlaybackOrSubtitleSettings() {
        val preferences = MemoryPreferences()
        preferences.edit().putString("subtitle_font", "system").putFloat("playback_speed", 1.5f)
            .putInt("resize_mode", 4).putString("playback_engine", "exo").apply()
        val expected = PictureSettings(14, -12, 25)
        PicturePresetStore(preferences).writeCurrent(expected)
        assertEquals(expected, PicturePresetStore(preferences).readCurrent())
        assertEquals("system", preferences.getString("subtitle_font", null))
        assertEquals(1.5f, preferences.getFloat("playback_speed", 0f), 0f)
        assertEquals(4, preferences.getInt("resize_mode", -1))
        assertEquals("exo", preferences.getString("playback_engine", null))
        assertEquals(5, preferences.all.size)
    }

    @Test fun selectedColorPresetKeepsItsIdentityAcrossShaderTogglesAndStoreReopen() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        val active = PictureSettings(8, 2, -1, libraryShaderId = "plezy/quality_detail")
        val saved = store.save("테스트", active)
        assertEquals(PictureSettings(8, 2, -1), saved.settings)
        store.writeCurrent(active)
        assertTrue(store.selectAppliedPreset(saved.id, active))
        val reopened = PicturePresetStore(preferences)
        assertEquals(active, reopened.readCurrent())
        assertEquals(saved, reopened.currentPreset())
        for (id in listOf("plezy/nvscaler", null)) {
            val changed = active.copy(libraryShaderId = id)
            reopened.writeCurrent(changed)
            assertEquals(saved, reopened.currentPreset())
            assertEquals(changed, PicturePresetStore(preferences).readCurrent())
        }
    }

    @Test fun customSaveReplaceAndDeletePersistAcrossStoreInstances() {
        val preferences = MemoryPreferences()
        val first = PicturePresetStore(preferences).save("밤 감상", PictureSettings(2, 5, -8))
        val second = PicturePresetStore(preferences).save("스포츠", PictureSettings(8, 10, 30))
        assertTrue(first.id.startsWith("custom_"))
        assertNotEquals(first.id, second.id)
        val reopened = PicturePresetStore(preferences)
        assertEquals(listOf(first, second), reopened.list())
        val replaced = reopened.save("밤 감상", PictureSettings(4, -3, -8), first.id)
        assertEquals(first.id, replaced.id)
        assertEquals(listOf(replaced, second), PicturePresetStore(preferences).list())
        PicturePresetStore(preferences).delete(second.id)
        assertEquals(listOf(replaced), PicturePresetStore(preferences).list())
        PicturePresetStore(preferences).delete("builtin_original")
        assertEquals(listOf(replaced), PicturePresetStore(preferences).list())
    }

    @Test fun failedSaveLeavesCurrentSettingsAndAllExistingPresetsUntouched() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        store.writeCurrent(PictureSettings(5, 6, 7))
        val first = store.save("저장됨", PictureSettings(1, 2, 3))
        val before = preferences.all
        assertThrows(IllegalArgumentException::class.java) { store.save("저장됨", PictureSettings(40, 50, 60)) }
        assertThrows(IllegalArgumentException::class.java) { store.save(" ", PictureSettings()) }
        assertEquals(before, preferences.all)
        assertEquals(listOf(first), store.list())
        assertEquals(PictureSettings(5, 6, 7), store.readCurrent())
    }

    @Test fun WrongTypesAndDamagedStorageUseSafeDefaults() {
        val preferences = MemoryPreferences()
        preferences.edit().putBoolean("picture_settings_v1", true).putInt("picture_presets_v1", 99).apply()
        val store = PicturePresetStore(preferences)
        assertEquals(PictureSettings(), store.readCurrent())
        assertTrue(store.list().isEmpty())
        preferences.edit().putString("picture_settings_v1", "bad json").putString("picture_presets_v1", "bad json").apply()
        assertEquals(PictureSettings(), store.readCurrent())
        assertTrue(store.list().isEmpty())
        val saved = store.save("복구", PictureSettings(5, 2, -4))
        assertEquals(listOf(saved), PicturePresetStore(preferences).list())
    }

    @Test fun neutralLgPresetIdentitySurvivesSavingAndReopeningButExplicitResetClearsIt() {
        val preferences = MemoryPreferences()
        val store = PicturePresetStore(preferences)
        val filmmaker = lgInspiredPicturePresets().first { it.id == "lg_filmmaker" }
        store.writeCurrent(filmmaker.settings)
        assertTrue(store.selectAppliedPreset(filmmaker.id, filmmaker.settings))
        store.writeCurrent(filmmaker.settings)
        assertEquals(filmmaker, PicturePresetStore(preferences).currentPreset())
        store.clearSelectedPreset()
        store.writeCurrent(PictureSettings())
        assertEquals("builtin_original", PicturePresetStore(preferences).currentPreset()?.id)
        assertFalse(store.selectAppliedPreset("not_a_preset", PictureSettings()))
    }

    @Test fun selectedPresetNeverLabelsDifferentOrUnsavedValues() {
        val store = PicturePresetStore(MemoryPreferences())
        val vivid = lgInspiredPicturePresets().first { it.id == "lg_vivid" }
        assertFalse(store.selectAppliedPreset(vivid.id, vivid.settings))
        store.writeCurrent(vivid.settings)
        assertTrue(store.selectAppliedPreset(vivid.id, vivid.settings))
        store.writeCurrent(PictureSettings(1, 2, 3))
        assertNull(store.currentPreset())
        store.writeCurrent(vivid.settings)
        assertNull("A previously cleared ID cannot reappear just because values match", store.currentPreset())
    }

    @Test fun selectedCustomPresetTracksRenameAndDeletionWithoutDeletingColorSettings() {
        val store = PicturePresetStore(MemoryPreferences())
        val saved = store.save("내 영화", PictureSettings(7, -4, 9))
        store.writeCurrent(saved.settings)
        assertTrue(store.selectAppliedPreset(saved.id, saved.settings))
        val renamed = store.save("내 영화 새 이름", saved.settings, saved.id)
        assertEquals(renamed, store.currentPreset())
        store.delete(saved.id)
        assertNull(store.currentPreset())
        assertEquals(saved.settings, store.readCurrent())
    }

    /** In-memory SharedPreferences contract fixture; no Android storage or mocking library. */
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
