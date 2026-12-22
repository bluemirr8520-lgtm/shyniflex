package io.mirr.shynigsy

import io.mirr.shynigsy.data.ApiException
import io.mirr.shynigsy.data.ContinueWatchingResponseException
import io.mirr.shynigsy.data.RecentArtworkUpdate
import io.mirr.shynigsy.data.RecentLibraryStatus
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Retry only idempotent startup reads. Invalid credentials, TLS, permissions,
 * throttling, malformed data and successful empty results are not startup delays. */
internal fun Exception.isTransientHomeFailure(): Boolean = when (this) {
    is ContinueWatchingResponseException -> false
    is ApiException -> status in setOf(408, 425, 500, 502, 503, 504) ||
        (status == 0 && cause is IOException && cause !is SSLException)
    is IOException -> this !is SSLException
    else -> false
}

private val reconnectDelays = longArrayOf(600, 1_400, 3_000)

// A failed shelf eligible to retain its prior public rows is still pending
// during recovery. A denied shelf is never eligible, even in a mixed response.
internal fun RecentArtworkUpdate.startupStatuses(recovering: Boolean): Map<Int, RecentLibraryStatus> =
    if (!recovering) statuses else statuses.mapValues { (id, status) ->
        if (status == RecentLibraryStatus.ERROR && id in transientViewIds && id in retainViewIds && id !in deniedViewIds)
            RecentLibraryStatus.LOADING else status
    }

internal suspend fun <T : Any> retryHomeStartup(
    enabled: Boolean,
    shelf: Boolean = false,
    readTimeoutMs: Long = 4_000L,
    wait: suspend (Long) -> Unit = { delay(it) },
    read: suspend () -> T,
): T {
    if (!enabled) return read()
    var retries = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            // Each shelf can be large. Keep the normal transport budget for it,
            // but bound the small discovery requests that gate the entire home.
            if (shelf) return read()
            return withTimeoutOrNull(readTimeoutMs) { read() }
                ?: throw ApiException("서버가 응답하지 않습니다. 잠시 후 다시 시도해 주세요.")
                    .apply { initCause(SocketTimeoutException()) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            // Limit fan-out for accounts with many libraries.
            if (!error.isTransientHomeFailure() || retries >= (if (shelf) 1 else reconnectDelays.size)) throw error
            wait(reconnectDelays[retries++])
        }
    }
}
