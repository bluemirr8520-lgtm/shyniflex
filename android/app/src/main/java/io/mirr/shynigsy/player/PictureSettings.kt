package io.mirr.shynigsy.player

import org.json.JSONObject

/** Video image adjustments only, independent of subtitles, resizing and the source file. */
internal data class PictureSettings(val brightness: Int = 0, val contrast: Int = 0, val saturation: Int = 0,
    val libraryShaderId: String? = null, val redTone: Int = 0, val darkNoise: Int = 0,
    val balanced: Boolean = false,
    val deviceColor: DeviceColorCalibration = DeviceColorCalibration(), val colorMatching: Boolean = false,
    val sharpness: Int = 0) {
    // HDR uses independent values and never inherits SDR calibration or a shader selection.
    fun hdrControls() = PictureSettings(brightness, contrast, saturation,
        sharpness = sharpness, darkNoise = darkNoise).normalized()

    fun normalized() = copy(brightness = brightness.coerceIn(-50, 50),
        contrast = contrast.coerceIn(CONTRAST_RANGE), sharpness = sharpness.coerceIn(SHARPNESS_RANGE),
        saturation = saturation.coerceIn(-100, 100),
        redTone = redTone.coerceIn(RED_TONE_RANGE), darkNoise = darkNoise.coerceIn(0, 2),
        libraryShaderId = libraryShaderId?.takeIf(::validLibraryShaderId),
        balanced = false, deviceColor = deviceColor.normalized())
    // Retain legacy redTone in storage, but do not apply the removed correction.
    val hasBuiltInEffects: Boolean get() = brightness != 0 || contrast != 0 || saturation != 0 ||
        !deviceColor.isNeutral || colorMatching
    /** Spatial adjustments alone do not require the color-correction or library-shader MPV fallback. */
    val requiresExoPictureHandling: Boolean get() = hasBuiltInEffects || libraryShaderId != null
    val hasSpatialEffects: Boolean get() = darkNoise != 0 || sharpness != 0
    val isNeutral: Boolean get() = !hasBuiltInEffects && libraryShaderId == null && !hasSpatialEffects
}

internal val CONTRAST_RANGE = -50..50
internal val SHARPNESS_RANGE = 0..50
internal val RED_TONE_RANGE = -30..30
internal val defaultAndroidPicture = PictureSettings()

// Only restore shaders the current app can render. Legacy selections are cleared on read.
internal fun validLibraryShaderId(id: String): Boolean = androidQualityMode(id) != null

internal fun encodePictureSettings(value: PictureSettings): String = with(value.normalized()) {
    toJson().put("schema", 1).put("libraryShaderId", libraryShaderId).put("darkNoise", darkNoise).toString()
}

internal fun decodePictureSettings(value: String?): PictureSettings {
    if (value == null || value.length !in 1..512) return PictureSettings()
    return runCatching {
        val root = JSONObject(value)
        require(root.strictInt("schema") == 1)
        root.toPictureSettings().copy(
            libraryShaderId = (root.opt("libraryShaderId") as? String)?.takeIf(::validLibraryShaderId),
            darkNoise = if (root.has("darkNoise")) root.strictInt("darkNoise").coerceIn(0, 2) else 0)
    }.getOrDefault(PictureSettings())
}

private fun PictureSettings.toJson() = JSONObject().put("brightness", brightness)
    .put("contrast", contrast).put("sharpness", sharpness).put("saturation", saturation).put("redTone", redTone).put("balanced", false)
// Ignore the retired flag in current settings without discarding their manual values.
private fun JSONObject.toPictureSettings() = PictureSettings(strictInt("brightness"),
    strictInt("contrast"), strictInt("saturation"),
    sharpness = if (has("sharpness")) strictInt("sharpness") else 0,
    redTone = if (has("redTone")) strictInt("redTone") else 0).normalized()
private fun JSONObject.strictInt(key: String): Int {
    val number = get(key) as? Number ?: error("integer")
    val value = number.toLong()
    require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() && number.toDouble() == value.toDouble())
    return value.toInt()
}
