package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.DeviceColorCalibration
import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.deviceColorMatrix

private val calibratedSdrTransfers = setOf("bt.1886", "bt.709", "srgb", "gamma1.8", "gamma2.0",
    "gamma2.2", "gamma2.4", "gamma2.6", "gamma2.8")
private val calibratedSdrPrimaries = setOf("bt.709", "bt.470m", "bt.470bg", "bt.601-525",
    "bt.601-625", "smpte-170m", "smpte-240m")

/** New SDR matching never infers a safe colour space from missing or wide-gamut metadata. */
internal fun mpvColorMatchingSupportNote(eligible: Boolean, protectedContent: Boolean,
    property: (String) -> String?): String? = when {
    protectedContent -> "보호된 영상은 색감 맞춤 없이 재생합니다."
    !eligible -> "영상이 준비되면 색감 맞춤을 적용합니다."
    mpvHdrVideo(property) -> "HDR 영상은 색감 맞춤 없이 원래 색상으로 재생합니다."
    property("video-params/gamma") !in calibratedSdrTransfers ||
        property("video-params/primaries") !in calibratedSdrPrimaries ||
        property("video-params/colormatrix").orEmpty().contains("bt.2020") ->
        "SDR 색상 정보가 확인된 영상에서 색감 맞춤을 적용합니다."
    else -> null
}

internal fun effectiveMpvDeviceColor(profile: DeviceColorCalibration, eligible: Boolean,
    protectedContent: Boolean, property: (String) -> String?): DeviceColorCalibration =
    if (mpvColorMatchingSupportNote(eligible, protectedContent, property) == null) profile.normalized()
    else DeviceColorCalibration()

/** Coalesce only consecutive profile edits. Disabling, resetting and other controls stay immediate. */
internal fun deferMpvDeviceColor(previous: PictureSettings, next: PictureSettings, nowMs: Long, deadlineMs: Long): Boolean =
    nowMs < deadlineMs && !previous.deviceColor.isNeutral && !next.deviceColor.isNeutral &&
        previous.deviceColor != next.deviceColor && next == previous.copy(deviceColor = next.deviceColor)

/** Generated only when the manual device profile changes, never for analysis samples. */
internal fun mpvDeviceColorShaderSource(profile: DeviceColorCalibration): String {
    val matrix = deviceColorMatrix(profile.normalized())
    require(matrix.size == 16 && matrix.all { it.isFinite() })
    require(matrix[3] == 0f && matrix[7] == 0f && matrix[11] == 0f && matrix[15] == 1f)
    val values = matrix.joinToString(", ") { java.lang.Float.toString(it) }
    return """//!HOOK OUTPUT
        |//!BIND HOOKED
        |//!DESC SDR device colour calibration
        |vec4 hook() {
        |    vec4 c = HOOKED_tex(HOOKED_pos);
        |    vec3 calibrated = (mat4($values) * vec4(c.rgb, 1.0)).rgb;
        |    return vec4(clamp(calibrated, 0.0, 1.0), c.a);
        |}
    """.trimMargin()
}
