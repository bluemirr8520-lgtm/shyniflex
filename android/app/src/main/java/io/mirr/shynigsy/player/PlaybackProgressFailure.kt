package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.ApiException
import io.mirr.shynigsy.data.HttpStatusFailure
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.ProtocolException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

internal enum class PlaybackProgressFailureStage { POSITION, COMPLETION }

/** No URL, response body, credentials, title, exception message, or stack trace is retained. */
internal data class PlaybackProgressFailure(
    val stage: PlaybackProgressFailureStage,
    val httpStatus: Int?,
    val exceptionType: String,
)

internal fun playbackProgressHttpStatus(error: Exception): Int? = when (error) {
    is ApiException -> error.status
    is HttpStatusFailure -> error.httpStatus
    else -> null
}?.takeIf { it in 100..599 }

/** Follow only bounded transport causes, without retaining their private messages. */
internal fun playbackProgressTransport(error: Exception): IOException? {
    if (playbackProgressHttpStatus(error) != null) return null
    val first = when (error) {
        is ApiException -> error.cause as? IOException
        is IOException -> error
        else -> null
    } ?: return null
    val chain = generateSequence(first) { it.cause as? IOException }.take(8).toList()
    return chain.firstOrNull { it is ProtocolException || it is SSLHandshakeException || it is SSLPeerUnverifiedException }
        ?: chain.last()
}

internal fun playbackProgressFailure(stage: PlaybackProgressFailureStage, error: Exception): PlaybackProgressFailure {
    val status = playbackProgressHttpStatus(error)
    val cause = playbackProgressTransport(error) ?: error
    val type = when (cause) {
        is SocketTimeoutException -> "SocketTimeoutException"
        is SSLException -> "SSLException"
        is IOException -> "IOException"
        is ApiException -> "ApiException"
        else -> "OtherException"
    }
    return PlaybackProgressFailure(stage, status, if (status != null) "ApiException" else type)
}

internal fun playbackProgressFailureMessage(positionFailed: Boolean, completionFailed: Boolean): String = when {
    positionFailed && completionFailed -> "재생 위치와 시청 완료 표시를 서버에 저장하지 못했습니다."
    positionFailed -> "재생 위치를 서버에 저장하지 못했습니다."
    completionFailed -> "시청 완료 표시를 서버에 저장하지 못했습니다."
    else -> "시청 상태를 서버에 저장하지 못했습니다."
}
