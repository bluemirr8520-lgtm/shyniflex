package io.mirr.shynigsy.player

import android.content.SharedPreferences
import java.util.UUID

/** Device-local video preferences. No media identity, playback engine or subtitle settings are stored here. */
internal class PicturePresetStore(private val preferences: SharedPreferences) {
    fun readCurrent(): PictureSettings {
        val stored = preferences.all[CURRENT_KEY]
        return if (stored == null) defaultAndroidPicture.copy(hdrStyle = true)
        else decodePictureSettings(stored as? String, upgradeOldDefault = !preferences.contains(SELECTED_KEY),
            enableNoiseWhenMissing = true)
    }

    /** Apply the requested 1.0.113 color defaults once, without resetting effects or saved presets. */
    fun apply113ColorDefaultsOnce() = synchronized(lock) {
        if (preferences.all[DEFAULT_113_MIGRATION_KEY] == true) return@synchronized
        val previous = readCurrent()
        val updated = defaultAndroidPicture.copy(libraryShaderId = previous.libraryShaderId,
            darkNoise = previous.darkNoise, hdrStyle = true)
        preferences.edit().putString(CURRENT_KEY, encodePictureSettings(updated))
            .putBoolean(DEFAULT_113_MIGRATION_KEY, true).apply {
                if (previous.colorsOnly() != updated.colorsOnly()) remove(SELECTED_KEY)
            }.apply()
    }

    fun writeCurrent(value: PictureSettings) = synchronized(lock) {
        val normalized = value.normalized()
        val selected = selectedPreset(normalized)
        preferences.edit().putString(CURRENT_KEY, encodePictureSettings(normalized)).apply {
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
        val found = availablePresets().firstOrNull { it.id == id && it.settings == colors }
        if (found == null || readCurrent() != normalized) return@synchronized false
        preferences.edit().putString(SELECTED_KEY, found.id).apply()
        true
    }

    fun clearSelectedPreset() { preferences.edit().remove(SELECTED_KEY).apply() }

    private fun availablePresets() = builtInPicturePresets() + lgInspiredPicturePresets() + list()

    private fun selectedPreset(value: PictureSettings): PicturePreset? {
        val id = preferences.all[SELECTED_KEY] as? String ?: return null
        val colors = value.colorsOnly()
        return availablePresets().firstOrNull { it.id == id && it.settings == colors }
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

    private companion object {
        const val CURRENT_KEY = "picture_settings_v1"
        const val PRESETS_KEY = "picture_presets_v1"
        const val SELECTED_KEY = "picture_selected_preset_v1"
        const val DEFAULT_113_MIGRATION_KEY = "picture_default_113_migrated_v1"
        val lock = Any()
    }
}
