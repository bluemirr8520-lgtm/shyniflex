package io.mirr.shynigsy.data

import org.json.JSONObject
import java.math.BigDecimal
import java.security.MessageDigest

/** An authenticated movie-detail response may explicitly describe its ordered physical parts. */
internal data class VerifiedMovieParts(val partIds: List<Int>) {
    fun nextAfter(partId: Int): Int? {
        val index = partIds.indexOf(partId)
        return if (index < 0) null else partIds.getOrNull(index + 1)
    }
}

internal data class VerifiedMovieProgress(val revision: String, val partId: Int?, val watched: Boolean?)

/** Unknown and intermediate movie parts cannot be sent to legacy server completion logic. */
internal fun movieProgressLocalOnly(isMovie: Boolean, parts: VerifiedMovieParts?, partId: Int,
    automaticResume: Boolean = false, resumeConfirmed: Boolean = false): Boolean =
    isMovie && (parts == null || partId !in parts.partIds || parts.nextAfter(partId) != null ||
        (parts.partIds.size > 1 && automaticResume && !resumeConfirmed))

/**
 * Accept only the selected representative in the same authorized View. Movie-detail's
 * one-based part_index is the server's ordered-part contract; filename and folder paths
 * are deliberately not required because ordinary accounts cannot read those paths.
 * Null means the response is missing, ambiguous, or cannot bind the playing source.
 */
internal fun verifiedMovieParts(row: JSONObject, libraryId: Int, viewItemId: Int,
    movieId: Int, currentPartId: Int): VerifiedMovieParts? {
    fun JSONObject.positive(key: String): Int? = runCatching {
        val raw = opt(key)
        if (raw !is String && raw !is Number) return@runCatching null
        BigDecimal(raw.toString()).intValueExact().takeIf { it > 0 }
    }.getOrNull()
    if (row.positive("id") != movieId || row.positive("library_view_id") != libraryId ||
        row.positive("view_item_id") != viewItemId) return null
    val parts = row.optJSONArray("parts") ?: return null
    if (parts.length() !in 1..64) return null
    val result = mutableListOf<Pair<Int, Int>>()
    for (i in 0 until parts.length()) {
        val part = parts.optJSONObject(i) ?: return null
        if (!part.isNull("metadata_item_id") && part.positive("metadata_item_id") != movieId) return null
        val partId = part.positive("part_id") ?: return null
        // Older servers may omit a single file's index; with only one file there
        // is no ordering to infer. Multiple files always require explicit indices.
        val partIndex = if (parts.length() == 1 && (part.isNull("part_index") || part.opt("part_index") == 0)) 1
            else part.positive("part_index") ?: return null
        result += partIndex to partId
    }
    if (result.map { it.first }.distinct().size != result.size ||
        result.map { it.second }.distinct().size != result.size) return null
    val ordered = result.sortedBy { it.first }
    if (ordered.indices.any { ordered[it].first != it + 1 }) return null
    val ids = ordered.map { it.second }
    if (currentPartId !in ids) return null
    return VerifiedMovieParts(ids)
}

/** An opaque snapshot of an authenticated progress response, never based on device clocks. */
internal fun multipartProgressRevision(value: Any, itemId: Int, libraryId: Int? = null, viewItemId: Int? = null): String? {
    val response = value as? JSONObject ?: return null
    val rows = response.optJSONArray("items") ?: return null
    if (rows.length() > 1) return null
    val canonical = if (rows.length() == 0) "missing" else {
        val row = rows.optJSONObject(0) ?: return null
        fun exactLong(key: String): Long? = runCatching {
            val raw = row.opt(key)
            if (raw !is Number && raw !is String) return@runCatching null
            BigDecimal(raw.toString()).longValueExact()
        }.getOrNull()
        val id = exactLong("metadata_item_id")?.takeIf { it == itemId.toLong() } ?: return null
        if (libraryId != null && !row.isNull("library_view_id") && exactLong("library_view_id") != libraryId.toLong()) return null
        if (viewItemId != null && !row.isNull("view_item_id") && exactLong("view_item_id") != viewItemId.toLong()) return null
        val part = exactLong("part_id")?.takeIf { it > 0 } ?: return null
        val position = exactLong("position_ms")?.takeIf { it >= 0 } ?: return null
        val completed = row.opt("completed") as? Boolean ?: return null
        val time = (row.opt("last_played_at") as? String)?.takeIf { it.isNotBlank() && it.length <= 128 } ?: return null
        "row:$id:$part:$position:$completed:${time.length}:$time"
    }
    return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
