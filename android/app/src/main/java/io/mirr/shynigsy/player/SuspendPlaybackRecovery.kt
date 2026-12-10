package io.mirr.shynigsy.player

import androidx.media3.datasource.HttpDataSource
import io.mirr.shynigsy.data.ApiException
import io.mirr.shynigsy.data.HttpStatusFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLException

/** Reconnect a suspended transport while the same source and authorization still own playback. */
internal suspend fun <T> reconnectSuspendedPlayback(
    stillCurrent: () -> Boolean,
    connect: suspend () -> T
): T = reconnectSuspendedPlaybackWithTiming(stillCurrent, { delay(it) }, 12_000L, connect)

/** Timing is injected only for deterministic tests; production allows four bounded attempts. */
internal suspend fun <T> reconnectSuspendedPlaybackWithTiming(
    stillCurrent: () -> Boolean,
    retryDelay: suspend (Long) -> Unit,
    attemptTimeoutMs: Long,
    connect: suspend () -> T
): T {
    require(attemptTimeoutMs > 0)
    val delays = longArrayOf(0L, 1_000L, 2_000L, 4_000L)
    for (attempt in delays.indices) {
        ensureSuspendedPlaybackCurrent(stillCurrent)
        if (delays[attempt] > 0) {
            retryDelay(delays[attempt])
            ensureSuspendedPlaybackCurrent(stillCurrent)
        }
        try {
            // Wrapping the result distinguishes a successful nullable value from our timeout.
            // withTimeoutOrNull catches only its own timeout; parent cancellation propagates.
            val result = withTimeoutOrNull(attemptTimeoutMs) { SuspendedConnection(connect()) }
                ?: throw SocketTimeoutException("Playback reconnect timed out")
            return result.value
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            ensureSuspendedPlaybackCurrent(stillCurrent)
            if (attempt == delays.lastIndex || !isTransientSuspendedPlaybackFailure(failure)) throw failure
        }
    }
    error("Playback reconnect attempts exhausted")
}

private data class SuspendedConnection<T>(val value: T)

private suspend fun ensureSuspendedPlaybackCurrent(stillCurrent: () -> Boolean) {
    currentCoroutineContext().ensureActive()
    if (!stillCurrent()) throw CancellationException("Playback source is no longer current")
}

/** Never retry denied credentials/PINs, invalid files, certificate failures or cancelled work. */
internal fun isTransientSuspendedPlaybackFailure(failure: Throwable): Boolean {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val chain = ArrayList<Throwable>()
    var next: Throwable? = failure
    while (next != null) {
        if (chain.size == 16 || !seen.add(next)) return false
        chain.add(next)
        next = next.cause
    }
    if (chain.any {
        it is CancellationException || it is InterruptedException || it is SecurityException ||
            it is SSLException || it is CertificateException || it is FileNotFoundException ||
            it is ProtocolException || it is HttpDataSource.CleartextNotPermittedException ||
            (it is InterruptedIOException && it !is SocketTimeoutException)
    }) return false
    val statuses = chain.mapNotNull {
        when (it) {
            is ApiException -> it.status.takeIf { status -> status != 0 }
            is HttpStatusFailure -> it.httpStatus.takeIf { status -> status != 0 }
            is HttpDataSource.InvalidResponseCodeException -> it.responseCode
            else -> null
        }
    }
    // A status-bearing semantic error overrides generic IO wrappers in its cause chain.
    if (statuses.isNotEmpty()) return statuses.all { it in setOf(408, 429, 500, 502, 503, 504) }
    return chain.any { it is IOException }
}

