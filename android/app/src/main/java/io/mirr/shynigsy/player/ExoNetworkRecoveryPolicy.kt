package io.mirr.shynigsy.player

import android.system.ErrnoException
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import java.io.FileNotFoundException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

/** Application-level retries after Media3 has already exhausted its own load retries. */
internal class ExoNetworkRecoveryPolicy {
    var attempts: Int = 0
        private set
    private var stableSinceMs: Long? = null
    private var lastObservedAtMs: Long? = null
    private var lastProgressAtMs: Long? = null
    private var lastPositionMs: Long? = null

    fun nextRetryDelayMs(): Long? {
        interrupted()
        val delay = RETRY_DELAYS_MS.getOrNull(attempts) ?: return null
        attempts++
        return delay
    }

    fun observePlayback(nowMs: Long, positionMs: Long, playing: Boolean) {
        if (!playing || positionMs < 0) { interrupted(); return }
        val previousAt = lastObservedAtMs
        val previousPosition = lastPositionMs
        if (previousAt == null || previousPosition == null || nowMs < previousAt ||
            nowMs - previousAt > 2_000 || positionMs < previousPosition) {
            stableSinceMs = null
            lastProgressAtMs = null
        } else if (positionMs > previousPosition) {
            if (stableSinceMs == null) stableSinceMs = previousAt
            lastProgressAtMs = nowMs
        }
        if (lastProgressAtMs?.let { nowMs - it > 2_000 } == true) stableSinceMs = null
        if (stableSinceMs?.let { nowMs - it >= 30_000 } == true &&
            lastProgressAtMs?.let { nowMs - it in 0..2_000 } == true) attempts = 0
        lastObservedAtMs = nowMs
        lastPositionMs = positionMs
    }

    /** READY, a pause, a seek and a new attempt never replenish the retry budget. */
    fun interrupted() {
        stableSinceMs = null; lastObservedAtMs = null; lastProgressAtMs = null; lastPositionMs = null
    }

    fun reset() { attempts = 0; interrupted() }

    private companion object { val RETRY_DELAYS_MS = listOf(1_000L, 3_000L) }
}

private fun playbackCauseChain(cause: Throwable?): List<Throwable> {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val result = ArrayList<Throwable>()
    var next = cause
    while (next != null && result.size < 16 && seen.add(next)) {
        result.add(next)
        next = next.cause
    }
    return result
}

/** Only OkHttp's fixed read-truncation message is inspected; no raw message leaves this classifier. */
internal fun playbackHttpFailureReason(errorCode: Int, operation: Int?, cause: Throwable?): String {
    val protocol = playbackCauseChain(cause).filterIsInstance<ProtocolException>().firstOrNull()
        ?: return "other"
    return if (errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED &&
        operation == HttpDataSource.HttpDataSourceException.TYPE_READ &&
        protocol.message == "unexpected end of stream") "truncated_response" else "protocol_other"
}

private fun playbackHttpOperation(operation: Int?): String = when (operation) {
    HttpDataSource.HttpDataSourceException.TYPE_OPEN -> "open"
    HttpDataSource.HttpDataSourceException.TYPE_READ -> "read"
    HttpDataSource.HttpDataSourceException.TYPE_CLOSE -> "close"
    else -> "unknown"
}

internal fun isTransientExoNetworkFailure(errorCode: Int, cause: Throwable?): Boolean {
    if (errorCode != PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED &&
        errorCode != PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT) return false
    val chain = playbackCauseChain(cause)
    if (chain.size >= 16 || chain.any {
            it is SSLException || it is CertificateException || it is SecurityException ||
                it is HttpDataSource.InvalidResponseCodeException || it is HttpDataSource.CleartextNotPermittedException ||
                it is FileNotFoundException || it is CancellationException || it is InterruptedException ||
                (it is InterruptedIOException && it !is SocketTimeoutException)
        }) return false
    val http = chain.filterIsInstance<HttpDataSource.HttpDataSourceException>().firstOrNull()
    // A generic IOException or an arbitrary protocol error is not proof of a recoverable read.
    val truncated = http != null && playbackHttpFailureReason(errorCode, http.type, http.cause) == "truncated_response"
    return truncated || errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT || chain.any {
        it is SocketTimeoutException || it is ConnectException || it is NoRouteToHostException ||
            it is SocketException || it is UnknownHostException
    }
}

/** Closed numeric/type fields only: never include Throwable messages, URLs, headers or account data. */
internal fun playbackFailureDiagnostic(errorCode: Int, cause: Throwable?): String {
    val chain = playbackCauseChain(cause)
    val types = chain.take(6).joinToString(",") {
        it.javaClass.simpleName.filter { c -> c.isLetterOrDigit() && c.code < 128 || c == '_' || c == '$' }.take(64)
            .ifEmpty { "Unknown" }
    }.ifEmpty { "none" }
    val status = chain.filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()?.responseCode?.takeIf { it in 100..599 }
    val errno = chain.filterIsInstance<ErrnoException>().firstOrNull()?.errno?.takeIf { it in 1..4095 }
    val http = chain.filterIsInstance<HttpDataSource.HttpDataSourceException>().firstOrNull()
    val reason = playbackHttpFailureReason(errorCode, http?.type, http?.cause ?: cause)
    return "code=${errorCode.takeIf { it in 1..99_999 } ?: 0} causes=$types status=${status ?: 0} errno=${errno ?: 0}" +
        " http=${playbackHttpOperation(http?.type)} reason=$reason"
}

internal fun playbackFailureMessage(errorCode: Int): String =
    (if (errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        "네트워크 연결이 끊겨 재생을 멈췄습니다.\n연결 상태를 확인한 뒤 같은 위치에서 다시 시도해 주세요."
    else "영상을 재생하지 못했습니다.\n같은 위치에서 다시 시도해 주세요.") +
        "\n진단 코드: ${errorCode.takeIf { it in 1..99_999 } ?: 0}"
