package io.mirr.shynigsy.player

import android.content.SharedPreferences
import org.json.JSONObject

/** Device-local video preferences. No media identity, playback engine or subtitle settings are stored here. */
private fun JSONObject.hasObsoleteShaderSelection(): Boolean {
    val id = opt("libraryShaderId")
    return id is Number || id is String && !validLibraryShaderId(id)
}

/** Called at process startup. Never clear the shared account, playback or SDR preferences. */
internal fun removeRetiredVideoSettings(settings: SharedPreferences, hdr: SharedPreferences) {
    val retired = listOf("mpv_match_tv_refresh", "mpv_hdr_enabled", "mpv_hdr_brightness",
        "mpv_hdr_contrast", "mpv_hdr_saturation", "picture_presets_v1", "picture_selected_preset_v1")
    if (retired.any(settings::contains)) {
        val edit = settings.edit()
        // Once the selection is gone, its saved SDR values still represent a manual choice.
        if (settings.contains("picture_selected_preset_v1"))
            edit.putBoolean("picture_plezy_default_migrated_v1", true)
        retired.forEach { edit.remove(it) }
        edit.apply()
    }
    // The dedicated file contains only the removed HDR controls and their saved looks.
    if (hdr.all.isNotEmpty()) hdr.edit().clear().apply()
}

internal class PictureSettingsStore(private val preferences: SharedPreferences) {
    fun readHdrPicture(): PictureSettings =
        decodePictureSettings(preferences.all["picture_hdr_manual_v1"] as? String).hdrControls()

    fun writeHdrPicture(settings: PictureSettings) {
        preferences.edit().putString("picture_hdr_manual_v1", encodePictureSettings(settings.hdrControls())).apply()
    }

    // A missing key follows the current display. Explicit zero means no lift.
    fun readMidtonePercent(): Int? =
        (preferences.all[MIDTONE_KEY] as? Int)?.takeIf { it in HdrMidtones.manualRange }

    fun writeMidtonePercent(percent: Int?) {
        val edit = preferences.edit()
        if (percent != null && percent in HdrMidtones.manualRange) edit.putInt(MIDTONE_KEY, percent)
        else edit.remove(MIDTONE_KEY)
        edit.apply()
    }

    fun readCurrent(): PictureSettings = synchronized(lock) {
        val stored = preferences.all[CURRENT_KEY]
        if (stored == null) return@synchronized defaultAndroidPicture
        val raw = stored as? String
        // Remove obsolete shader fields in place to preserve manual adjustments and unknown fields.
        val json = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (json != null && (json.hasObsoleteShaderSelection() || json.has("shaderRealtime"))) {
            if (json.hasObsoleteShaderSelection()) json.remove("libraryShaderId")
            json.remove("shaderRealtime")
            val migrated = json.toString()
            preferences.edit().putString(CURRENT_KEY, migrated)
                .putBoolean(PLEZY_DEFAULT_MIGRATED_KEY, true).apply()
            return@synchronized decodePictureSettings(migrated)
        }
        val current = decodePictureSettings(raw)
        // Migrate only exact defaults from earlier releases. A legacy selection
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
        preferences.edit().putString(CURRENT_KEY, encodePictureSettings(value))
            .putBoolean(PLEZY_DEFAULT_MIGRATED_KEY, true).apply()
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
        const val MIDTONE_KEY = "hdr10_midtone_lift_v1"
        const val SELECTED_KEY = "picture_selected_preset_v1"
        const val PLEZY_DEFAULT_MIGRATED_KEY = "picture_plezy_default_migrated_v1"
        // Older releases also set this marker after saving an explicit playback preference.
        const val SMOOTH_PLAYBACK_MIGRATED_KEY = "picture_smooth_playback_migrated_v1"
        val lock = Any()
    }
}
