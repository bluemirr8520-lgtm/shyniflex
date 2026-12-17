package io.mirr.shynigsy.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal val SHYNI_HLS_VIDEO_MODES = setOf("video", "audio", "remux")
internal fun validShyniHlsSessionId(value: String?): Boolean = value?.matches(Regex("[0-9a-f]{32}")) == true

internal data class ShyniHlsSession(val id: String, val url: String, val startMs: Long, val segmentFormat: String,
    val idleTtlSeconds: Int, val subtitleId: Int? = null)

/** Never serialized: the account/PIN grant which authorized the ticket remains bound to its creator. */
class PendingHlsTransport internal constructor(
    internal val owner: ShyniClient,
    internal val source: PlaybackSpec,
    internal val mode: String,
    internal val height: Int?,
    internal val audioIndex: Int?,
    internal val ticket: String,
    internal val authorize: suspend () -> Unit,
) {
    internal fun matches(candidate: PlaybackSpec): Boolean = source.url == candidate.url &&
        source.itemId == candidate.itemId && source.partId == candidate.partId &&
        source.libraryId == candidate.libraryId && source.viewItemId == candidate.viewItemId &&
        source.sessionId == candidate.sessionId && source.progressToken == candidate.progressToken &&
        source.conversionHeight == candidate.conversionHeight &&
        source.selectedAudioStreamIndex == candidate.selectedAudioStreamIndex &&
        source.sourceItem?.isSpoiler == candidate.sourceItem?.isSpoiler
}

/** Server paths are validated before attaching the ticket; a response cannot choose another origin. */
internal fun parseShyniHlsSession(response: JSONObject, origin: HttpUrl, ticket: String, expectedStartMs: Long,
    requestedSubtitleId: Int? = null): ShyniHlsSession {
    val id = response.opt("session_id") as? String
    if (!validShyniHlsSessionId(id)) throw ApiException("HLS 재생 세션 정보를 확인할 수 없습니다.")
    val playlist = response.opt("playlist") as? String
    val allowed = setOf("/transcode/hls/$id/index.m3u8", "/transcode/hls/$id/master.m3u8")
    val resolved = playlist?.let(origin::resolve)
    if (resolved == null || resolved.scheme != origin.scheme || resolved.host != origin.host || resolved.port != origin.port ||
        resolved.username.isNotEmpty() || resolved.password.isNotEmpty() || resolved.encodedPath !in allowed ||
        resolved.query != null || resolved.fragment != null) throw ApiException("HLS 재생 주소가 서버와 일치하지 않습니다.", 403)
    val start = (response.opt("start_ms") as? Number)?.let { value ->
        value.toLong().takeIf { it >= 0 && value.toDouble() == it.toDouble() }
    }
    if (start != expectedStartMs) throw ApiException("HLS 재생 시작 위치를 확인할 수 없습니다.")
    val format = response.opt("segment_format") as? String
    if (format !in setOf("mpegts", "fmp4")) throw ApiException("HLS 영상 형식을 확인할 수 없습니다.")
    val ttl = (response.opt("idle_ttl_sec") as? Number)?.let { raw ->
        raw.toInt().takeIf { it in 1..86_400 && raw.toDouble() == it.toDouble() }
    } ?: 90
    // The app owns subtitle rendering. Keep the two players on the video playlist
    // so neither can auto-select a second, unstyled copy of the WebVTT track.
    val subtitleId = requestedSubtitleId?.takeIf { it > 0 && response.opt("subtitle_included") == true &&
        resolved.encodedPath == "/transcode/hls/$id/master.m3u8" }
    val video = resolved.newBuilder().addQueryParameter("ticket", ticket)
    if (subtitleId != null) video.encodedPath("/transcode/hls/$id/index.m3u8")
    return ShyniHlsSession(id!!, video.build().toString(), start!!, format!!, ttl, subtitleId)
}

/** A control request can only address the exact returned session, with its original scoped ticket. */
internal fun shyniHlsControlUrl(spec: PlaybackSpec, origin: HttpUrl, close: Boolean): HttpUrl? {
    if (!spec.isHlsConversion) return null
    val url = spec.url.toHttpUrlOrNull() ?: return null
    if (url.scheme != origin.scheme || url.host != origin.host || url.port != origin.port ||
        url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
        url.encodedPath !in setOf("/transcode/hls/${spec.hlsSessionId}/index.m3u8", "/transcode/hls/${spec.hlsSessionId}/master.m3u8")) return null
    val ticket = url.queryParameter("ticket")?.takeIf { it.isNotBlank() } ?: return null
    if (url.queryParameterValues("ticket").size != 1) return null
    return origin.newBuilder().encodedPath(if (close) "/transcode/hls/${spec.hlsSessionId}" else url.encodedPath)
        .addQueryParameter("ticket", ticket).build()
}

/** Serialize replacement POSTs, including a canceled request still finishing on the server. */
internal class ShyniHlsCreateGate {
    companion object {
        // Activity recreation can leave a canceled create finishing on another
        // client instance. The gate therefore belongs to the process, not a screen.
        val shared = ShyniHlsCreateGate()
        fun scope(origin: HttpUrl, account: String?, player: String): String {
            val owner = java.security.MessageDigest.getInstance("SHA-256")
                .digest(account.orEmpty().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            return "$origin|$owner|$player"
        }
    }
    private class Entry(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val entries = mutableMapOf<String, Entry>()

    suspend fun <T> run(clientSessionId: String, block: suspend () -> T): T {
        val entry = synchronized(entries) { entries.getOrPut(clientSessionId) { Entry() }.also { it.users++ } }
        try {
            return entry.mutex.withLock { block() }
        } finally {
            synchronized(entries) { if (--entry.users == 0 && entries[clientSessionId] === entry) entries.remove(clientSessionId) }
        }
    }
}
