package io.mirr.shynigsy.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal const val AUDIO_INDEX_MISSING = "서버가 변환할 음성 트랙 번호를 보내지 않았습니다."
internal const val AUDIO_SELECTION_CHANGED = "서버가 다른 음성 트랙을 선택했습니다. 음성을 다시 선택해 주세요."
internal const val AAC_OUTPUT_UNCONFIRMED = "서버가 영상 변환 시 AAC 음성 출력을 확인해 주지 않았습니다."
internal const val AAC_CONTEXT_UNAVAILABLE = "서버에서 새 AAC 변환 권한을 받지 못했습니다. 다시 재생해 주세요."

/** Only an explicitly selected E-AC-3 track needs this MP4 muxer compatibility path. */
internal fun isEac3Codec(value: String?): Boolean = value?.trim()?.lowercase(Locale.ROOT) in setOf(
    "eac3", "e-ac3", "e-ac-3", "ec-3", "ec+3", "ec3", "eac3-joc", "ddp", "dd+", "audio/eac3", "audio/eac3-joc",
)

/** Describes the requested H.264/AAC SDR conversion output, not original MPV decoding. */
internal fun aacConversionProfile(height: Int): JSONObject = JSONObject().apply {
    val width = when (height) { 480 -> 854; 720 -> 1280; 1080 -> 1920; else -> throw ApiException("변환 화질이 올바르지 않습니다.") }
    put("video_codecs", JSONArray().put(JSONObject().put("codec", "h264").put("max_width", width).put("max_height", height)))
    put("audio_codecs", JSONArray().put("aac"))
    // Keep multichannel E-AC-3 out of the mobile MP4 stream even when the
    // source audio bitrate is below the server's automatic downmix threshold.
    put("max_audio_channels", if (height == 480) 2 else 6)
    put("containers", JSONArray().put("mp4"))
    put("hdr", JSONObject().put("hdr10", false).put("hdr10_plus", false).put("dolby_vision", false).put("hlg", false))
}

internal fun conversionLanguage(value: String?): String? = when (val code = value?.trim()?.lowercase(Locale.ROOT)?.substringBefore('-')?.substringBefore('_')) {
    null, "", "und", "unknown" -> null
    "kor", "kr", "korean" -> "ko"
    "eng", "english" -> "en"
    "jpn", "japanese" -> "ja"
    "zho", "chi", "chinese" -> "zh"
    "deu", "ger" -> "de"
    "fra", "fre" -> "fr"
    else -> code
}
