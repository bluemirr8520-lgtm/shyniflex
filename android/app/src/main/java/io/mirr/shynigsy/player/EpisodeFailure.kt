package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.ApiException
import kotlinx.coroutines.TimeoutCancellationException

/** All output is from fixed codes. Never expose response bodies, URLs, titles or IDs. */
internal enum class EpisodeStep(val label: String) {
    LOOKUP("회차 조회"), PREPARE("재생 정보"), QUALITY("화질 설정"), TRANSPORT("스트림 준비"), START("재생 시작")
}

internal data class EpisodeFailure(val step: EpisodeStep, val code: String) {
    val display get() = "${step.label} · $code"
}

internal fun episodeFailure(step: EpisodeStep, error: Exception?): EpisodeFailure {
    if (error == null) return EpisodeFailure(EpisodeStep.START, "NO_FRAME")
    val causes = generateSequence<Throwable>(error) { it.cause }.take(6).toList()
    val status = causes.firstNotNullOfOrNull { cause ->
        when (cause) {
            is ApiException -> cause.status
            is io.mirr.shynigsy.data.PlexRequestException -> cause.status
            else -> null
        }?.takeIf { it in 400..599 }
    }
    val reason = when {
        status != null -> "HTTP_$status"
        error is EpisodeLookupIncomplete -> "INCOMPLETE"
        causes.any { it is TimeoutCancellationException || it is java.net.SocketTimeoutException } -> "TIMEOUT"
        causes.any { it is java.net.UnknownHostException } -> "DNS"
        causes.any { it is javax.net.ssl.SSLException } -> "TLS"
        causes.any { it is java.net.ConnectException } -> "CONNECT"
        causes.any { it is java.net.SocketException } -> "SOCKET"
        causes.any { it is java.io.EOFException } -> "EOF"
        causes.any { it is org.json.JSONException } -> "JSON"
        causes.any { it is android.os.NetworkOnMainThreadException } -> "MAIN_THREAD"
        causes.any { it is java.util.ConcurrentModificationException } -> "CONCURRENT"
        causes.any { it is IndexOutOfBoundsException } -> "INDEX"
        causes.any { it is ClassCastException } -> "TYPE"
        causes.any { it is UnsupportedOperationException } -> "UNSUPPORTED"
        causes.any { it is UninitializedPropertyAccessException } -> "UNINITIALIZED"
        causes.any { it is IllegalArgumentException } -> "ARGUMENT"
        causes.any { it is IllegalStateException } -> "STATE"
        causes.any { it is NullPointerException } -> "NULL"
        causes.any { it is SecurityException } -> "ACCESS"
        causes.any { it is java.io.IOException } -> "IO"
        error is ApiException -> "API"
        else -> "OTHER"
    }
    val detail = when (error.message) {
        "다음 회차의 첫 번째 파일을 찾을 수 없습니다." -> "PART"
        "다음 회차 정보가 변경되었습니다." -> "CHANGED"
        "이 작품은 재생할 수 없습니다." -> "ITEM"
        "Plex 서버에 직접 재생할 수 있는 원본 파일이 없습니다." -> "ORIGINAL"
        "회차 정보를 확인하지 못했습니다." -> "IDENTITY"
        else -> null
    }
    return EpisodeFailure(step, if (detail == null) reason else "${detail}_$reason")
}
