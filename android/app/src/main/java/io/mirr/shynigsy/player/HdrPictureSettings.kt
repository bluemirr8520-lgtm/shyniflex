package io.mirr.shynigsy.player

import android.content.Context
import android.content.SharedPreferences

/** MPV HDR only. Disabling adjustments retains the sliders for the next session. */
internal data class HdrPictureSettings(
    val enabled: Boolean = false,
    val brightness: Int = 0,
    val contrast: Int = 0,
    val saturation: Int = 0,
) {
    val active: Boolean get() = enabled && (brightness != 0 || contrast != 0 || saturation != 0)

    fun normalized() = copy(brightness = brightness.coerceIn(-20, 20),
        contrast = contrast.coerceIn(-20, 20), saturation = saturation.coerceIn(-20, 20))
}

internal class HdrPictureStore(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE))

    fun read(): HdrPictureSettings {
        val values = preferences.all
        return HdrPictureSettings(
            enabled = values["mpv_hdr_enabled"] == true,
            brightness = values["mpv_hdr_brightness"] as? Int ?: 0,
            contrast = values["mpv_hdr_contrast"] as? Int ?: 0,
            saturation = values["mpv_hdr_saturation"] as? Int ?: 0,
        ).normalized()
    }

    fun write(value: HdrPictureSettings) {
        val settings = value.normalized()
        preferences.edit()
            .putBoolean("mpv_hdr_enabled", settings.enabled)
            .putInt("mpv_hdr_brightness", settings.brightness)
            .putInt("mpv_hdr_contrast", settings.contrast)
            .putInt("mpv_hdr_saturation", settings.saturation)
            .apply()
    }
}
