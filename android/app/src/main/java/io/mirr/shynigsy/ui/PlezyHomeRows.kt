package io.mirr.shynigsy.ui

import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem

internal data class PlezyHomeRows(
    val continuing: List<MediaItem>,
    val libraries: List<Library>,
    val recent: Map<Int, List<MediaItem>>,
    val featured: List<MediaItem>,
)

internal fun plezyRows(libraries: List<Library>, continuing: List<MediaItem>,
                       recent: List<MediaItem>, unlocked: Boolean): PlezyHomeRows {
    val hiddenIds = if (unlocked) emptySet() else libraries.filter { it.isSpoiler }.map { it.id }.toSet()
    fun visible(item: MediaItem) = unlocked || (!item.isSpoiler && item.libraryId !in hiddenIds)
    val shelves = libraries.filter { it.id !in hiddenIds }.distinctBy { it.id }
    val ongoing = continuing.filter(::visible).distinctBy(::tvMediaKey)
    val additions = recent.filter(::visible).distinctBy(::tvMediaKey).groupBy { it.libraryId }
    val featured = ongoing.ifEmpty {
        shelves.asSequence().flatMap { additions[it.id].orEmpty().asSequence() }
            .filter { !it.backdrop.isNullOrBlank() || !it.poster.isNullOrBlank() || !it.thumbnail.isNullOrBlank() }
            .take(6).toList()
    }
    return PlezyHomeRows(ongoing, shelves, additions, featured)
}

internal fun plezyTileArtwork(item: MediaItem, wide: Boolean): String? =
    if (!wide) item.poster ?: item.thumbnail ?: item.backdrop
    else if (item.type == "episode") item.thumbnail ?: item.backdrop ?: item.poster
    else item.backdrop ?: item.thumbnail ?: item.poster

internal fun plezyTitle(item: MediaItem): String =
    item.showTitle?.trim()?.takeIf { it.isNotEmpty() } ?: item.title.trim()

internal fun plezyEpisode(item: MediaItem): String = if (item.type != "episode") "" else listOfNotNull(
    item.seasonNumber?.let { "S$it" }, item.episodeNumber?.let { "E$it" }
).joinToString(" ")

internal fun plezyMetadata(item: MediaItem): String = listOfNotNull(
    when (item.type) {
        "movie" -> "영화"
        "episode", "show", "tv" -> "시리즈"
        "season" -> "시즌"
        else -> null
    },
    item.genres.firstOrNull { it.isNotBlank() }?.trim(),
    item.year?.takeIf { it > 0 }?.toString(),
    item.resolutionLabel?.trim()?.takeIf { it.isNotEmpty() }
).distinct().joinToString("  ·  ")

internal fun plezyPageWindow(selected: Int, size: Int): IntRange {
    if (size <= 0) return IntRange.EMPTY
    val first = (selected - 2).coerceIn(0, (size - 5).coerceAtLeast(0))
    return first until minOf(size, first + 5)
}
