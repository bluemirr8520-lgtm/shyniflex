package io.mirr.shynigsy.player

import android.content.SharedPreferences
import kotlin.math.abs
import org.json.JSONObject

/** User-adjusted display compensation, not a measured panel calibration or a video look. */
internal data class DeviceColorCalibration(
    val brightness: Int = 0,
    val contrast: Int = 0,
    val saturation: Int = 0,
    val temperature: Int = 0,
    val tint: Int = 0,
) {
    fun normalized() = copy(brightness = brightness.coerceIn(-10, 10),
        contrast = contrast.coerceIn(-10, 10), saturation = saturation.coerceIn(-20, 20),
        temperature = temperature.coerceIn(-20, 20), tint = tint.coerceIn(-20, 20))

    val isNeutral: Boolean get() = brightness == 0 && contrast == 0 && saturation == 0 &&
        temperature == 0 && tint == 0
}

internal data class ColorConsistencySettings(
    val autoLevel: Int = 0,
    val deviceEnabled: Boolean = false,
    val device: DeviceColorCalibration = DeviceColorCalibration(),
) {
    fun normalized() = copy(autoLevel = autoLevel.coerceIn(0, 2), device = device.normalized())
    fun effectiveDevice() = if (deviceEnabled) device.normalized() else DeviceColorCalibration()
}

/** Stored only in this installation's preferences, separately from all picture presets. */
internal class ColorConsistencyStore(private val preferences: SharedPreferences) {
    fun read(): ColorConsistencySettings {
        val raw = preferences.all[KEY] as? String ?: return ColorConsistencySettings()
        if (raw.length !in 1..1_024) return ColorConsistencySettings()
        return runCatching {
            val root = JSONObject(raw)
            require(root.strictColorInt("schema") == 1)
            val device = root.getJSONObject("device")
            ColorConsistencySettings(root.strictColorInt("autoLevel"),
                root.get("deviceEnabled") as? Boolean ?: error("deviceEnabled"),
                DeviceColorCalibration(device.strictColorInt("brightness"), device.strictColorInt("contrast"),
                    device.strictColorInt("saturation"), device.strictColorInt("temperature"),
                    device.strictColorInt("tint"))).normalized()
        }.getOrDefault(ColorConsistencySettings())
    }

    fun write(settings: ColorConsistencySettings) {
        val value = settings.normalized()
        val device = value.device
        val raw = JSONObject().put("schema", 1).put("autoLevel", value.autoLevel)
            .put("deviceEnabled", value.deviceEnabled).put("device", JSONObject()
                .put("brightness", device.brightness).put("contrast", device.contrast)
                .put("saturation", device.saturation).put("temperature", device.temperature)
                .put("tint", device.tint)).toString()
        preferences.edit().putString(KEY, raw).apply()
    }

    private companion object { const val KEY = "color_consistency_v1" }
}

private fun JSONObject.strictColorInt(key: String): Int {
    val number = get(key) as? Number ?: error(key)
    val long = number.toLong()
    require(long in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() && number.toDouble() == long.toDouble())
    return long.toInt()
}

internal fun identityColorMatrix(): FloatArray = floatArrayOf(
    1f, 0f, 0f, 0f,
    0f, 1f, 0f, 0f,
    0f, 0f, 1f, 0f,
    0f, 0f, 0f, 1f,
)

/** Column-major affine RGB transform, applied last in gamma-encoded SDR space. */
internal fun deviceColorMatrix(profile: DeviceColorCalibration): FloatArray {
    val value = profile.normalized()
    if (value.isNeutral) return identityColorMatrix()
    val contrast = value.contrast / 100f
    val gain = (1f + contrast) / (1f - contrast)
    val saturation = 1f + value.saturation / 100f
    val red = .2126f * (1f - saturation)
    val green = .7152f * (1f - saturation)
    val blue = .0722f * (1f - saturation)
    val temperature = value.temperature / 20f
    val tint = value.tint / 20f
    // Deliberately small channel gains: positive temperature warms, positive tint adds magenta.
    val redGain = (1f + .06f * temperature + .03f * tint).coerceIn(.90f, 1.10f)
    val greenGain = (1f - .06f * tint).coerceIn(.90f, 1.10f)
    val blueGain = (1f - .06f * temperature + .03f * tint).coerceIn(.90f, 1.10f)
    val offset = value.brightness / 100f + (1f - gain) * .5f
    return floatArrayOf(
        redGain * gain * (red + saturation), greenGain * gain * red, blueGain * gain * red, 0f,
        redGain * gain * green, greenGain * gain * (green + saturation), blueGain * gain * green, 0f,
        redGain * gain * blue, greenGain * gain * blue, blueGain * gain * (blue + saturation), 0f,
        redGain * offset, greenGain * offset, blueGain * offset, 1f,
    )
}

/** Compose transforms in display order: before first, then after. */
internal fun composeColorMatrices(after: FloatArray, before: FloatArray): FloatArray {
    require(after.size == 16 && before.size == 16)
    return FloatArray(16) { index ->
        val row = index % 4
        val column = index / 4
        (0..3).sumOf { k -> after[k * 4 + row].toDouble() * before[column * 4 + k] }.toFloat()
    }
}

internal fun applyColorMatrix(matrix: FloatArray, red: Float, green: Float, blue: Float): FloatArray {
    require(matrix.size == 16)
    return FloatArray(3) { row -> matrix[row] * red + matrix[4 + row] * green +
        matrix[8 + row] * blue + matrix[12 + row] }
}

/** Inverse of an affine RGB transform. A malformed/singular transform is never used for analysis. */
internal fun invertColorMatrix(matrix: FloatArray): FloatArray? {
    if (matrix.size != 16 || matrix.any { !it.isFinite() } ||
        matrix[3] != 0f || matrix[7] != 0f || matrix[11] != 0f || matrix[15] != 1f) return null
    val a = matrix[0].toDouble(); val b = matrix[4].toDouble(); val c = matrix[8].toDouble()
    val d = matrix[1].toDouble(); val e = matrix[5].toDouble(); val f = matrix[9].toDouble()
    val g = matrix[2].toDouble(); val h = matrix[6].toDouble(); val i = matrix[10].toDouble()
    val determinant = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
    if (!determinant.isFinite() || abs(determinant) < 1e-8) return null
    val rows = arrayOf(
        doubleArrayOf(e * i - f * h, c * h - b * i, b * f - c * e),
        doubleArrayOf(f * g - d * i, a * i - c * g, c * d - a * f),
        doubleArrayOf(d * h - e * g, b * g - a * h, a * e - b * d),
    )
    val result = identityColorMatrix()
    for (row in 0..2) {
        for (column in 0..2) result[column * 4 + row] = (rows[row][column] / determinant).toFloat()
        result[12 + row] = -(result[row] * matrix[12] + result[4 + row] * matrix[13] +
            result[8 + row] * matrix[14])
    }
    return result.takeIf { it.all(Float::isFinite) }
}
