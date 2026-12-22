package io.mirr.shynigsy.player

import android.content.Context
import android.content.SharedPreferences

/** MPV HDR only. Disabling adjustments retains the sliders for the next session. */
internal data class HdrPictureSettings(
    val enabled: Boolean = false,
    val brightness: Int = 0,
    val contrast: Int = 0,
    val saturation: Int = 0,
    val sharpness: Int = 0,
    val darkNoise: Int = 0,
    val libraryShaderId: String? = null,
) {
    val active: Boolean get() = enabled && (brightness != 0 || contrast != 0 || saturation != 0 ||
        sharpness != 0 || darkNoise != 0 || libraryShaderId != null)

    fun picture() = PictureSettings(brightness, contrast, saturation, sharpness = sharpness,
        darkNoise = darkNoise, libraryShaderId = libraryShaderId).normalized()

    fun normalized() = picture().asHdr(enabled)
}

internal fun PictureSettings.asHdr(enabled: Boolean) =
    HdrPictureSettings(enabled, brightness, contrast, saturation, sharpness, darkNoise, libraryShaderId)

/** Separate backing file keeps HDR preset names, selection and sliders independent of SDR. */
internal class HdrPictureStore(private val preferences: SharedPreferences, legacy: SharedPreferences) {
    constructor(context: Context) : this(
        context.getSharedPreferences("mpv_hdr_picture", Context.MODE_PRIVATE),
        context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE),
    )

    val presets = PicturePresetStore(preferences)

    init {
        if (!preferences.contains(ENABLED)) {
            val values = legacy.all
            fun slider(key: String) = (values[key] as? Int ?: 0).coerceIn(-20, 20)
            write(HdrPictureSettings(values[ENABLED] == true, slider("mpv_hdr_brightness"),
                slider("mpv_hdr_contrast"), slider("mpv_hdr_saturation")))
        }
    }

    val enabled: Boolean get() = preferences.getBoolean(ENABLED, false)

    fun read() = presets.readCurrent().asHdr(enabled)

    fun write(value: HdrPictureSettings) {
        presets.writeCurrent(value.picture())
        if (!preferences.contains(ENABLED) || enabled != value.enabled) {
            preferences.edit().putBoolean(ENABLED, value.enabled).apply()
        }
    }

    private companion object { const val ENABLED = "mpv_hdr_enabled" }
}
