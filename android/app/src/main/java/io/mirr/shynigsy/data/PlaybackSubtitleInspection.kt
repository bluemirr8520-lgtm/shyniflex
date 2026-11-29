package io.mirr.shynigsy.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** `safeForExo` covers returned rows only; embedded identity requires a separate native track probe. */
internal data class PlaybackSubtitleInspection(val tracks: List<SubtitleTrack>, val safeForExo: Boolean,
    val verifiedEmbeddedIds: Set<Int> = emptySet())

/** Prove each selected embedded row independently, without trusting optInt coercion. */
internal fun verifiedRawEmbeddedSubtitleIds(value: Any, tracks: List<SubtitleTrack>): Set<Int> {
    val array = when (value) {
        is JSONArray -> value
        is JSONObject -> {
            val keys = listOf("subtitles", "items", "results").filter { value.has(it) }
            if (keys.size != 1) return emptySet()
            value.opt(keys.single()) as? JSONArray ?: return emptySet()
        }
        else -> return emptySet()
    }
    fun exactInt(raw: Any?): Int? = try {
        if (raw !is Number && raw !is String) null else java.math.BigDecimal(raw.toString()).intValueExact()
    } catch (_: Exception) { null }
    val rows = (0 until array.length()).map { array.optJSONObject(it) ?: return emptySet() }
    if (rows.any { exactInt(it.opt("id"))?.let { id -> id > 0 } != true }) return emptySet()
    return tracks.filter { track ->
        val matching = rows.filter { exactInt(it.opt("id")) == track.id }
        val row = matching.singleOrNull() ?: return@filter false
        val source = (row.opt("source") as? String)?.trim()?.lowercase(Locale.ROOT)
        val format = (row.opt("format") as? String)?.trim()?.lowercase(Locale.ROOT)
        track.id > 0 && tracks.count { it.id == track.id } == 1 &&
            source in setOf("embedded", "internal") && source == track.source &&
            format != null && format == track.format?.trim()?.lowercase(Locale.ROOT) &&
            exactInt(row.opt("stream_index"))?.let { it >= 0 && it == track.streamIndex } == true &&
            (!row.has("playable") || row.isNull("playable") || row.opt("playable") == true)
    }.map { it.id }.toSet()
}

/** Fail closed if a row was discarded or is not a supported and identifiable text track. */
internal fun areRawSubtitlesSafeForExo(value: Any, tracks: List<SubtitleTrack>): Boolean {
    val array = when (value) {
        is JSONArray -> value
        is JSONObject -> {
            val keys = listOf("subtitles", "items", "results").filter { value.has(it) }
            if (keys.size != 1) return false
            value.opt(keys.single()) as? JSONArray ?: return false
        }
        else -> return false
    }
    if (array.length() != tracks.size) return false
    val identifiers = mutableSetOf<Int>()
    var embeddedCount = 0
    for (index in 0 until array.length()) {
        val row = array.optJSONObject(index) ?: return false
        val source = (row.opt("source") as? String)?.trim()?.lowercase(Locale.ROOT)
        val format = (row.opt("format") as? String)?.trim()?.lowercase(Locale.ROOT)
        when (source) {
            "external" -> if (format !in setOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt", "smi", "sami", "ttml", "dfxp")) return false
            "embedded", "internal" -> {
                if (format !in setOf("mov_text", "tx3g", "srt", "subrip", "vtt", "webvtt") || ++embeddedCount > 1) return false
                if (tracks[index].format?.trim()?.lowercase(Locale.ROOT) != format) return false
                val stream = try { java.math.BigDecimal(row.opt("stream_index").toString()).intValueExact() }
                    catch (_: Exception) { return false }
                if (stream < 0 || tracks[index].streamIndex != stream) return false
            }
            else -> return false
        }
        if (row.has("playable") && !row.isNull("playable") && row.opt("playable") != true) return false
        val rawId = row.opt("id")
        val id = try { java.math.BigDecimal(rawId.toString()).intValueExact() } catch (_: Exception) { return false }
        if (id <= 0 || !identifiers.add(id) || tracks[index].id != id || tracks[index].source != source) return false
    }
    return true
}
