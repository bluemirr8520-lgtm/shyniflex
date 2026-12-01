package io.mirr.shynigsy.data

import org.json.JSONObject
import java.io.IOException

internal data class PlexTitleIndexRange(val offset: Int, val count: Int)
internal data class PlexTitleIndexSnapshot(
    val entries: List<LibraryTitleIndexEntry>,
    val unknownRanges: List<PlexTitleIndexRange>,
    val total: Int,
    val queryPath: String,
    val query: Map<String, String>,
)

/** Counts and ordering must be those of the same PMS titleSort:asc query used for paging. */
internal fun plexTitleIndexEntries(container: JSONObject): List<LibraryTitleIndexEntry> {
    val rows = container.optJSONArray("Directory")
    if (rows == null) {
        if (container.optInt("size", -1) == 0) return emptyList()
        throw IOException("서버가 작품 인덱스를 제공하지 않습니다.")
    }
    val entries = LinkedHashMap<String, LibraryTitleIndexEntry>()
    var offset = 0L
    for (position in 0 until rows.length()) {
        val row = rows.optJSONObject(position)
            ?: throw IOException("서버 작품 인덱스를 읽지 못했습니다.")
        val count = row.opt("size")?.toString()?.toLongOrNull()
            ?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
            ?: throw IOException("서버 작품 인덱스의 개수를 확인하지 못했습니다.")
        if (count == 0L) continue
        val title = row.optString("title").takeIf { it.isNotBlank() }
            ?: throw IOException("서버 작품 인덱스의 문자를 확인하지 못했습니다.")
        if (offset + count > Int.MAX_VALUE) throw IOException("작품 인덱스가 지원 범위를 초과했습니다.")
        val label = titleIndexLabel(title)
        val previous = entries[label]
        entries[label] = previous?.copy(count = (previous.count ?: 0) + count.toInt())
            ?: LibraryTitleIndexEntry(label, label, offset.toInt(), count.toInt())
        offset += count
    }
    return libraryTitleIndexLabels.mapNotNull(entries::get)
}

internal fun plexTitleIndexUnknownRanges(container: JSONObject): List<PlexTitleIndexRange> {
    val rows = container.optJSONArray("Directory") ?: return emptyList()
    var offset = 0
    return buildList {
        for (position in 0 until rows.length()) {
            val row = rows.getJSONObject(position)
            val count = row.getInt("size")
            if (count > 0 && titleIndexLabel(row.getString("title")) == "#")
                add(PlexTitleIndexRange(offset, count))
            offset += count
        }
    }
}
