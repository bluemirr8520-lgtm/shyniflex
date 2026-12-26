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

    /** Only migrate exact previous defaults, once; preserve explicit choices and all other settings. */
    fun applyPlezyDefaultsOnce() = synchronized(lock) {
        if (preferences.getBoolean(PLEZY_DEFAULT_MIGRATION_KEY, false)) return@synchronized
        val stored = preferences.all[CURRENT_KEY] as? String
        val previous = stored?.let(::decodePictureSettings)
        // The former balanced-only default is neutralized by decoding for every saved selection.
        val oldDefaults = setOf(PictureSettings(brightness = 8, redTone = -8, darkNoise = 1))
        preferences.edit().apply {
            if (previous != null && previous in oldDefaults && legacyFlagsWereDefault(stored) &&
                !preferences.contains(SELECTED_KEY)) {
                putString(CURRENT_KEY, encodePictureSettings(defaultAndroidPicture))
            }
            putBoolean(PLEZY_DEFAULT_MIGRATION_KEY, true)
        }.apply()
    }

    fun readCurrent(): PictureSettings = synchronized(lock) {
        val stored = preferences.all[CURRENT_KEY] ?: return@synchronized defaultAndroidPicture
        val raw = stored as? String
        // Remove obsolete shader fields in place to preserve manual adjustments and unknown fields.
        val json = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (json != null && (json.hasObsoleteShaderSelection() || json.has("shaderRealtime"))) {
            if (json.hasObsoleteShaderSelection()) json.remove("libraryShaderId")
            json.remove("shaderRealtime")
            val migrated = json.toString()
            preferences.edit().putString(CURRENT_KEY, migrated)
                .putBoolean(PLEZY_DEFAULT_MIGRATION_KEY, true).apply()
            decodePictureSettings(migrated)
        } else decodePictureSettings(raw)
    }

    fun writeCurrent(value: PictureSettings) = synchronized(lock) {
        preferences.edit().putString(CURRENT_KEY, encodePictureSettings(value)).apply()
    }

    // A retired shader or explicit switch setting must not turn a manual look into a former default.
    private fun legacyFlagsWereDefault(stored: String?): Boolean {
        if (stored == null) return false
        return runCatching {
            val json = JSONObject(stored)
            !json.hasObsoleteShaderSelection() && (!json.has("balanced") || json.opt("balanced") == false) &&
                (!json.has("shaderRealtime") || json.opt("shaderRealtime") == true)
        }.getOrDefault(false)
    }

    private companion object {
        const val CURRENT_KEY = "picture_settings_v1"
        const val MIDTONE_KEY = "hdr10_midtone_lift_v1"
        const val SELECTED_KEY = "picture_selected_preset_v1"
        const val PLEZY_DEFAULT_MIGRATION_KEY = "picture_plezy_default_migrated_v1"
        val lock = Any()
    }
}
