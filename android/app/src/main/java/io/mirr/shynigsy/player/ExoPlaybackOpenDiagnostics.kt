package io.mirr.shynigsy.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Response
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Bounded, source-scoped timing. Neither request addresses nor media/account identifiers are logged. */
internal class ExoPlaybackOpenDiagnostics(
    mediaKind: String?,
    private val log: (String) -> Unit,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private val mediaKind = when (mediaKind?.lowercase(Locale.ROOT)) {
        "mkv", "matroska", "webm" -> "mkv"
        "mp4", "m4v", "mov", "3gp" -> "mp4"
        "hls", "m3u8" -> "hls"
        "ts", "m2ts", "mpegts" -> "ts"
        "wmv", "asf" -> "asf"
        "avi" -> "avi"
        else -> "other"
    }
    private val attempts = AtomicInteger()

    internal fun nextAttempt(): Attempt? =
        if (attempts.getAndUpdate { minOf(it + 1, 6) } < 6) Attempt() else null

    /** A derived client retains the existing sockets, dispatcher and all transport policies. */
    internal fun callFactory(base: OkHttpClient, current: () -> Attempt?): Call.Factory {
        val observed = base.newBuilder().eventListenerFactory { call ->
            val attempt = call.request().tag(Attempt::class.java)
            if (attempt == null) EventListener.NONE else object : EventListener() {
                override fun responseHeadersEnd(call: Call, response: Response) {
                    attempt.headers(response.code)
                }
            }
        }.build()
        return Call.Factory { request ->
            val attempt = current()
            if (attempt == null) observed.newCall(request) else {
                attempt.range = request.header("Range") != null
                observed.newCall(request.newBuilder().tag(Attempt::class.java, attempt).build())
            }
        }
    }

    fun dataSourceFactory(base: OkHttpClient, headers: Map<String, String>): DataSource.Factory = DataSource.Factory {
        val current = AtomicReference<Attempt?>()
        val upstream = OkHttpDataSource.Factory(callFactory(base, current::get))
            .setDefaultRequestProperties(headers).createDataSource()
        object : DataSource {
            private var attempt: Attempt? = null

            override fun addTransferListener(transferListener: TransferListener) =
                upstream.addTransferListener(transferListener)

            override fun open(dataSpec: DataSpec): Long {
                attempt = nextAttempt()
                current.set(attempt)
                return try {
                    upstream.open(dataSpec)
                } catch (error: Exception) {
                    attempt?.finish("failed")
                    throw error
                } finally {
                    current.set(null)
                }
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = try {
                upstream.read(buffer, offset, length).also { count ->
                    if (count > 0) attempt?.firstRead()
                    else if (count == C.RESULT_END_OF_INPUT) attempt?.finish("empty")
                }
            } catch (error: Exception) {
                attempt?.finish("failed")
                throw error
            }

            override fun getUri(): Uri? = upstream.uri
            override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

            override fun close() {
                try { upstream.close() }
                finally {
                    attempt?.finish("closed")
                    attempt = null
                    current.set(null)
                }
            }
        }
    }

    internal inner class Attempt {
        private val started = nowNanos()
        private val reported = AtomicBoolean()
        @Volatile var range = false
        @Volatile private var responseCode = 0
        @Volatile private var headersMs = -1L

        fun headers(code: Int) {
            responseCode = code.takeIf { it in 100..599 } ?: 0
            headersMs = elapsedMs()
        }

        fun firstRead() = finish("read", elapsedMs())

        fun finish(outcome: String, firstReadMs: Long = -1L) {
            if (!reported.compareAndSet(false, true)) return
            // Only fixed classifications reach logs, including failure paths.
            val result = outcome.takeIf { it in setOf("read", "empty", "closed", "failed") } ?: "failed"
            val line = "stage=source_open media_kind=$mediaKind response_code=$responseCode range=$range " +
                "headers_ms=$headersMs first_read_ms=$firstReadMs outcome=$result"
            try { log(line) } catch (_: RuntimeException) { /* Diagnostics cannot interrupt playback. */ }
        }

        private fun elapsedMs() = ((nowNanos() - started) / 1_000_000).coerceAtLeast(0)
    }
}
