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
    val detail = when (error.message?.substringBefore(':')) {
        "재생 준비 · 재생 방식 확인" -> "DECISION"
        "재생 준비 · 파일 재생 권한 복구" -> "RECOVERY"
        "재생 준비 · 클라우드 재생 정보 확인" -> "CLOUD"
        "재생 준비 · 재생 티켓 발급" -> "TICKET"
        "재생 준비 · 이어보기 위치 조회" -> "PROGRESS"
        "재생 준비 · 재생 권한 확인" -> "AUTH"
        else -> null
    }
    return EpisodeFailure(step, if (detail == null) reason else "${detail}_$reason")
}
