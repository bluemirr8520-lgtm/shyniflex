package io.mirr.shynigsy.player.subtitles

import io.mirr.shynigsy.data.ApiException
import io.mirr.shynigsy.data.SubtitleTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class SubtitleLoadException(val status: Int? = null, val empty: Boolean = false) : IOException()

/** Both a delayed track list and a not-yet-ready extraction may recover on a
 * single retry. Never retry permission, parsing or transport security failures. */
internal suspend fun <T> withSubtitleRetry(stillCurrent: () -> Boolean, request: suspend () -> T): T {
    try {
        return request()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        // ShyniClient wraps network failures in ApiException with status 0.
        val status = when (error) {
            is ApiException -> error.status
            is SubtitleLoadException -> error.status
            else -> null
        }
        val transient = when (status) {
            408, 500, 502, 503, 504 -> true
            null, 0 -> when (if (error is ApiException) error.cause else error) {
                is java.net.SocketTimeoutException, is java.net.SocketException, is java.io.EOFException -> true
                else -> false
            }
            else -> false
        }
        if (!transient) throw error
        delay(500)
        if (!stillCurrent()) throw CancellationException("Subtitle source changed")
        return request()
    }
}

/** Server text conversion is optional: Plex parsers also accept the original file. */
internal class SubtitleLoader(
    httpClient: OkHttpClient = OkHttpClient(),
    private val headersFor: (String) -> Map<String, String> = { emptyMap() },
) {
    private val http = httpClient.newBuilder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS).build()

    suspend fun load(track: SubtitleTrack, stillCurrent: () -> Boolean = { true }): List<ManualSubtitleCue> {
        if (track.fallbackUrl != null) return loadOnce(track)
        return withSubtitleRetry(stillCurrent) { loadOnce(track) }
    }

    private suspend fun loadOnce(track: SubtitleTrack): List<ManualSubtitleCue> {
        var failure: Exception? = null
        for (url in listOfNotNull(track.url, track.fallbackUrl).distinct()) {
            try {
                val metadataHeaders = track.headers.filterKeys {
                    !it.equals("Authorization", ignoreCase = true) && !it.equals("Cookie", ignoreCase = true)
                }
                val request = Request.Builder().url(url).apply {
                    (metadataHeaders + headersFor(url)).forEach { (name, value) -> header(name, value) }
                }.build()
                return fetch(request, 8L * 1024 * 1024) { bytes ->
                    parseManualSubtitleCues(decodeSubtitleBytes(bytes))
                        .takeIf { it.isNotEmpty() } ?: throw SubtitleLoadException(empty = true)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failure = error
            }
        }
        throw failure ?: SubtitleLoadException()
    }

    /** The HLS ticket is the only credential. Never attach account or subtitle headers. */
    internal suspend fun previewText(url: HttpUrl): String =
        fetch(Request.Builder().url(url).build(),
            if (url.encodedPath.endsWith(".m3u8")) 2L * 1024 * 1024 else 64L * 1024, preview = true) {
            it.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        }

    private suspend fun <T> fetch(request: Request, limit: Long, preview: Boolean = false, parse: (ByteArray) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            if (preview) call.timeout().timeout(3, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val cues = response.use {
                            if (!it.isSuccessful) throw SubtitleLoadException(status = it.code)
                            val body = it.body ?: throw SubtitleLoadException(empty = true)
                            if (body.contentLength() > limit) throw SubtitleLoadException()
                            val buffer = okio.Buffer()
                            val source = body.source()
                            while (source.read(buffer, minOf(65_536L, limit + 1 - buffer.size)) >= 0) {
                                if (buffer.size > limit) throw SubtitleLoadException()
                                if (!continuation.isActive) return
                            }
                            parse(buffer.readByteArray())
                        }
                        if (continuation.isActive) continuation.resume(cues)
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }
}
