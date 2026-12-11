package io.mirr.shynigsy.player

import android.content.SharedPreferences
import java.util.UUID
import org.json.JSONObject

/** Device-local video preferences. No media identity, playback engine or subtitle settings are stored here. */
private fun JSONObject.hasObsoleteShaderSelection(): Boolean {
    val id = opt("libraryShaderId")
    return id is Number || id is String && !validLibraryShaderId(id)
}

internal class PicturePresetStore(private val preferences: SharedPreferences) {
    /** Apply the chosen smooth-playback mode once, without rewriting any other saved fields. */
    fun migrateSmoothPlaybackOnce() = synchronized(lock) {
        if (preferences.all[SMOOTH_PLAYBACK_MIGRATED_KEY] == true) return@synchronized
        val stored = preferences.all[CURRENT_KEY] as? String
        val updated = stored?.let { raw -> runCatching {
            val json = JSONObject(raw)
            if (json.opt("shaderRealtime") == false && !json.hasObsoleteShaderSelection()) json.put("shaderRealtime", true).toString() else null
        }.getOrNull() }
        preferences.edit().apply {
            if (updated != null) putString(CURRENT_KEY, updated)
            // Consume this one-time choice even for missing/damaged data. A later repair or
            // an explicit switch back to original shaders must not be overridden on reopen.
            putBoolean(SMOOTH_PLAYBACK_MIGRATED_KEY, true)
        }.apply()
    }

    fun readCurrent(): PictureSettings = synchronized(lock) {
        val stored = preferences.all[CURRENT_KEY]
        if (stored == null) return@synchronized defaultAndroidPicture
        val raw = stored as? String
        val json = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (json != null && json.hasObsoleteShaderSelection()) {
            json.remove("libraryShaderId")
            val migrated = json.toString()
            preferences.edit().putString(CURRENT_KEY, migrated)
                .putBoolean(PLEZY_DEFAULT_MIGRATED_KEY, true).putBoolean(SMOOTH_PLAYBACK_MIGRATED_KEY, true).apply()
            return@synchronized decodePictureSettings(migrated)
        }
        val current = decodePictureSettings(raw)
        // Migrate only exact defaults from earlier releases. A selected preset
        // represents explicit user intent and must remain unchanged.
        // The former balanced-only default is neutralized by decoding for every saved selection.
        val oldDefaults = setOf(PictureSettings(brightness = 8, redTone = -8, darkNoise = 1))
        if (preferences.all[SMOOTH_PLAYBACK_MIGRATED_KEY] != true &&
            !preferences.getBoolean(PLEZY_DEFAULT_MIGRATED_KEY, false) &&
            preferences.all[SELECTED_KEY] == null && current in oldDefaults && legacyBalancedWasOff(stored as? String)) {
            preferences.edit().putString(CURRENT_KEY, encodePictureSettings(defaultAndroidPicture))
                .putBoolean(PLEZY_DEFAULT_MIGRATED_KEY, true).apply()
            return@synchronized defaultAndroidPicture
        }
        current
    }

    fun writeCurrent(value: PictureSettings) = synchronized(lock) {
        val normalized = value.normalized()
        val selected = selectedPreset(normalized)
        preferences.edit().putString(CURRENT_KEY, encodePictureSettings(normalized))
            .putBoolean(PLEZY_DEFAULT_MIGRATED_KEY, true).apply {
            if (selected == null) remove(SELECTED_KEY)
        }.apply()
    }

    /** Identity distinguishes neutral LG modes from Original without changing the color values. */
    fun currentPreset(value: PictureSettings = readCurrent()): PicturePreset? = synchronized(lock) {
        val colors = value.normalized().colorsOnly()
        selectedPreset(colors) ?: builtInPicturePresets().firstOrNull { it.settings == colors }
    }

    fun selectAppliedPreset(id: String, value: PictureSettings): Boolean = synchronized(lock) {
        val normalized = value.normalized()
        val colors = normalized.colorsOnly()
        val found = availablePresets().firstOrNull { it.id == id && it.settings.colorsOnly() == colors }
        if (found == null ||
            readCurrent().copy(deviceColor = DeviceColorCalibration(), colorMatching = false) !=
            normalized.copy(deviceColor = DeviceColorCalibration(), colorMatching = false)) return@synchronized false
        preferences.edit().putString(SELECTED_KEY, found.id).apply()
        true
    }

    fun clearSelectedPreset() { preferences.edit().remove(SELECTED_KEY).apply() }

    private fun availablePresets() = builtInPicturePresets() + lgInspiredPicturePresets() + list()

    private fun selectedPreset(value: PictureSettings): PicturePreset? {
        val id = preferences.all[SELECTED_KEY] as? String ?: return null
        val colors = value.colorsOnly()
        return availablePresets().firstOrNull { it.id == id && it.settings.colorsOnly() == colors }
    }

    fun list(): List<PicturePreset> = synchronized(lock) {
        decodePicturePresets(preferences.all[PRESETS_KEY] as? String)
    }

    fun save(name: String, settings: PictureSettings, replaceId: String? = null): PicturePreset = synchronized(lock) {
        val next = updatedPicturePresets(list(), name, settings, replaceId, "custom_${UUID.randomUUID()}")
        preferences.edit().putString(PRESETS_KEY, encodePicturePresets(next)).apply()
        next.first { it.id == (replaceId ?: next.last().id) }
    }

    fun delete(id: String) = synchronized(lock) {
        val previous = list()
        val next = previous.filterNot { it.id == id }
        if (next.size != previous.size) preferences.edit().putString(PRESETS_KEY, encodePicturePresets(next)).apply {
            if (preferences.all[SELECTED_KEY] == id) remove(SELECTED_KEY)
        }.apply()
    }

    // Match the original default before decoding removes the retired flag.
    private fun legacyBalancedWasOff(stored: String?): Boolean {
        if (stored == null) return false
        return runCatching {
            val json = JSONObject(stored)
            !json.has("balanced") || json.opt("balanced") == false
        }.getOrDefault(false)
    }

    private companion object {
        const val CURRENT_KEY = "picture_settings_v1"
        const val PRESETS_KEY = "picture_presets_v1"
        const val SELECTED_KEY = "picture_selected_preset_v1"
        const val PLEZY_DEFAULT_MIGRATED_KEY = "picture_plezy_default_migrated_v1"
        const val SMOOTH_PLAYBACK_MIGRATED_KEY = "picture_smooth_playback_migrated_v1"
        val lock = Any()
    }
}
