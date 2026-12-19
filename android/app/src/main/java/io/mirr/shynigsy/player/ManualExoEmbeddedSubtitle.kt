package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.SubtitleTrack
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.player.subtitles.ManualSubtitleCue
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class LiveSubripIdentity(val streamIndex: Int?, val trackNumber: Int?, val onlySubrip: Boolean) {
    fun resolve(formatIds: List<String?>): Int? {
        if (trackNumber != null) return formatIds.indices.singleOrNull { formatIds[it] == trackNumber.toString() }
        return formatIds.indices.singleOrNull().takeIf { onlySubrip }
    }
}
internal data class LiveSubripHandoff(val identity: LiveSubripIdentity, val hasAudio: Boolean, val cue: ManualSubtitleCue?)

/** A stalled decoder can already have a selected MKV track. Its number is valid
 * before the first frame, but the current caption may belong to an earlier seek. */
internal fun LiveSubripHandoff.forEngineSwitch(firstFrame: Boolean, selectedId: Int?,
    tracks: List<SubtitleTrack>): LiveSubripHandoff? {
    if (!nativeSubripMatchesServerChoice(identity, selectedId, tracks)) return null
    if (firstFrame) return this
    if (identity.trackNumber == null || selectedId == null) return null
    return copy(cue = null)
}

internal fun hasNativeSubripChoice(selectedId: Int?, tracks: List<SubtitleTrack>): Boolean {
    val selected = if (selectedId == null) tracks.filter {
        it.source?.lowercase(Locale.ROOT) in setOf("embedded", "internal")
    }.singleOrNull() else tracks.singleOrNull { it.id == selectedId }
    return selected?.source?.lowercase(Locale.ROOT) in setOf("embedded", "internal") &&
        manualEmbeddedTextKind(selected?.format) == "srt"
}

/** A remembered server choice must name the same selected native stream. An
 * absent server choice allows the independently selected original SubRip track. */
internal fun nativeSubripMatchesServerChoice(identity: LiveSubripIdentity, selectedId: Int?,
    tracks: List<SubtitleTrack>): Boolean {
    if (selectedId == null) return true
    val track = tracks.singleOrNull { it.id == selectedId } ?: return false
    return track.source?.lowercase(Locale.ROOT) in setOf("embedded", "internal") &&
        manualEmbeddedTextKind(track.format) == "srt" && track.streamIndex?.let { it >= 0 } == true &&
        track.streamIndex == identity.streamIndex
}

/** The native MKV demuxer's src-id is the Matroska TrackNumber. Other demuxers
 * can use a different ID, so require a unique SubRip track at both ends there. */
internal fun selectedLiveSubrip(raw: String?, nativeMkv: Boolean): LiveSubripIdentity? {
    if (raw == null || raw.length > 1_048_576) return null
    return try {
        val tracks = JSONArray(raw)
        if (tracks.length() !in 1..256) return null
        val rows = (0 until tracks.length()).map { tracks.getJSONObject(it) }
        val subs = rows.filter { it.optString("type") == "sub" }
        val selected = subs.singleOrNull { it.opt("selected") == true } ?: return null
        if (selected.optBoolean("external") || manualEmbeddedTextKind(selected.optString("codec")) != "srt") return null
        val only = subs.count { !it.optBoolean("external") && manualEmbeddedTextKind(it.optString("codec")) == "srt" } == 1
        val number = selected.manualExactNativeInt("src-id")?.takeIf { id -> nativeMkv && id > 0 &&
            rows.count { !it.optBoolean("external") && it.manualExactNativeInt("src-id") == id } == 1 }
        if (number == null && !only) return null
        LiveSubripIdentity(selected.manualExactNativeInt("ff-index")?.takeIf { it >= 0 }, number, only)
    } catch (_: org.json.JSONException) { null }
}

/** The movie progress observer can refresh these three fields while the source
 * and its subtitle authorization are unchanged. All other identity must match. */
internal fun sameSubtitleHandoffSource(start: PlaybackSpec, now: PlaybackSpec): Boolean =
    start.copy(multipartServerRevision = now.multipartServerRevision, multipartServerPartId = now.multipartServerPartId,
        sourceItem = start.sourceItem?.let { it.copy(watched = now.sourceItem?.watched ?: it.watched) }) == now

/** Text codecs whose selected MPV stream can be rendered from server VTT. */
private fun manualEmbeddedTextKind(codec: String?): String? = when (codec?.trim()?.lowercase(Locale.ROOT)) {
    "srt", "subrip" -> "srt"
    "ass", "ssa" -> "ass"
    "vtt", "webvtt", "webvtt-webm" -> "vtt"
    "smi", "sami" -> "sami"
    "ttml", "dfxp" -> "ttml"
    "mov_text", "tx3g" -> "mov_text"
    else -> null
}

/** Only an exact server-issued text conversion endpoint can become a local overlay.
 * Do not emit the URL: it contains the short-lived playback ticket. */
internal fun manualEmbeddedSubtitleCandidate(selectedId: Int?, subtitles: List<SubtitleTrack>,
    serverOrigin: String): SubtitleTrack? {
    if (selectedId == null || selectedId <= 0) return null
    val track = subtitles.filter { it.id == selectedId }.singleOrNull() ?: return null
    if (track.source !in setOf("embedded", "internal") ||
        track.streamIndex?.let { it >= 0 } != true || manualEmbeddedTextKind(track.format) == null ||
        track.fallbackUrl != null) return null
    if (track.headers.any { (key, value) ->
            key.lowercase(Locale.ROOT) in setOf("host", "authorization", "cookie", "proxy-authorization") ||
                key.any { it == '\r' || it == '\n' } || value.any { it == '\r' || it == '\n' }
        }) return null
    val server = serverOrigin.trim().toHttpUrlOrNull() ?: return null
    val url = track.url.toHttpUrlOrNull() ?: return null
    if (server.username.isNotEmpty() || server.password.isNotEmpty() || url.username.isNotEmpty() ||
        url.password.isNotEmpty() || url.fragment != null || server.scheme != url.scheme ||
        server.host != url.host || server.port != url.port ||
        url.encodedPath != "/subtitles/track/$selectedId.vtt") return null
    val tickets = url.queryParameterValues("ticket")
    if (tickets.size != 1 || tickets.single().isNullOrBlank()) return null
    return track
}

/** Resolve an already selected native text track to one unambiguous server track.
 * A codec or language match alone is insufficient: the caller verifies the selected
 * MPV track's exact source stream index and codec before this identity is adopted. */
internal fun manualSelectedServerSubtitle(subtitles: List<SubtitleTrack>, serverOrigin: String,
    nativeMatches: (SubtitleTrack) -> Boolean): SubtitleTrack? = subtitles.filter { track ->
    val candidate = manualEmbeddedSubtitleCandidate(track.id, subtitles, serverOrigin)
    candidate != null && subtitles.count {
        it.source in setOf("embedded", "internal") && it.streamIndex == candidate.streamIndex
    } == 1 && nativeMatches(candidate)
}.singleOrNull()

private fun JSONObject.manualExactNativeInt(key: String): Int? {
    val raw = opt(key) as? Number ?: return null
    val value = raw.toDouble()
    return value.takeIf { it.isFinite() && it >= Int.MIN_VALUE && it <= Int.MAX_VALUE && it % 1.0 == 0.0 }?.toInt()
}

/** Confirm the one active native subtitle is the server track's exact ff-index and text codec. */
internal fun mpvSelectedEmbeddedTextMatches(trackListJson: String?, candidate: SubtitleTrack): Boolean {
    val expectedIndex = candidate.streamIndex?.takeIf { it >= 0 } ?: return false
    val expectedKind = manualEmbeddedTextKind(candidate.format) ?: return false
    if (trackListJson == null || trackListJson.length > 1_048_576) return false
    return try {
        val rows = JSONArray(trackListJson)
        if (rows.length() !in 1..256) return false
        var selected: JSONObject? = null
        var indexMatches = 0
        val nativeIds = mutableSetOf<Int>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: return false
            val type = row.opt("type") as? String ?: return false
            if (type !in setOf("video", "audio", "sub")) return false
            if (type != "sub") continue
            val id = row.manualExactNativeInt("id")?.takeIf { it > 0 } ?: return false
            if (!nativeIds.add(id)) return false
            val external = if (row.has("external")) row.opt("external") as? Boolean ?: return false else false
            val isSelected = if (row.has("selected")) row.opt("selected") as? Boolean ?: return false else false
            if (isSelected) {
                if (selected != null || external) return false
                selected = row
            }
            if (!external) {
                val stream = row.manualExactNativeInt("ff-index")?.takeIf { it >= 0 } ?: return false
                if (stream == expectedIndex) indexMatches++
            }
        }
        val active = selected ?: return false
        indexMatches == 1 && active.manualExactNativeInt("ff-index") == expectedIndex &&
            manualEmbeddedTextKind(active.opt("codec") as? String) == expectedKind
    } catch (_: Exception) { false }
}
