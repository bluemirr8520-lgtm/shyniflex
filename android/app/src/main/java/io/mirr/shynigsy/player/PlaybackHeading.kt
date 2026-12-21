package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec

/** The separate suffix stays visible when Android shortens a long series title. */
internal data class PlaybackHeading(val title: String, val episode: String = "")

// Some continue-watching rows only carry a caption such as "S02 E06 · 위기" or "제6화".
private val captionNumber = Regex(
    """^(?:S\s*(\d+)\s*[-·]?\s*E(?:P)?\s*(\d+)|(?:시즌\s*(\d+)\s*[-·]?\s*)?(?:제\s*)?(\d+)\s*[화회])(?=$|[\s·:—–-])""",
    RegexOption.IGNORE_CASE,
)

private fun parseCaption(text: String): Pair<Int?, Int>? {
    val groups = captionNumber.find(text.trim())?.groupValues ?: return null
    val season = groups[1].ifEmpty { groups[3] }.toIntOrNull()
    val episode = groups[2].ifEmpty { groups[4] }.toIntOrNull() ?: return null
    return season to episode
}

internal fun PlaybackSpec.playbackHeading(currentEpisode: MediaItem? = null): PlaybackHeading {
    val item = sourceItem?.takeIf { it.type == "episode" } ?: return PlaybackHeading(controllerTitle)
    // A sparse home item can gain its numbers when the existing neighbor lookup finishes.
    // Never use a title or numbering from a previous item, another view or another library.
    val current = currentEpisode?.takeIf {
        it.type == "episode" && it.id == item.id && item.id == itemId &&
            it.libraryId == item.libraryId && item.libraryId == libraryId &&
            it.viewItemId == item.viewItemId && item.viewItemId == viewItemId &&
            it.isSpoiler == item.isSpoiler && (item.showId == null || item.showId == it.showId) &&
            (item.seasonNumber == null || item.seasonNumber == it.seasonNumber) &&
            (item.episodeNumber == null || item.episodeNumber == it.episodeNumber)
    }
    val work = item.showTitle?.trim()?.takeIf { it.isNotEmpty() }
        ?: current?.showTitle?.trim()?.takeIf { it.isNotEmpty() } ?: controllerTitle
    val season = (item.seasonNumber ?: current?.seasonNumber)?.takeIf { it >= 0 }
    val episode = (item.episodeNumber ?: current?.episodeNumber)?.takeIf { it >= 0 }
    val caption = if (episode == null || season == null) {
        sequenceOf(item.displaySubtitle, item.title).filterNotNull().mapNotNull(::parseCaption)
            .firstOrNull { (s, e) -> (s == null || season == null || s == season) && (episode == null || e == episode) }
    } else null
    val number = episode ?: caption?.second ?: return PlaybackHeading(work)
    val seasonNumber = season ?: caption?.first
    val numbered = Regex("""(?i)(?<![a-z])E(?:P)?\s*0*$number(?!\d)|(?<!\d)0*$number\s*[화회](?![가-힣])""")
    if (numbered.containsMatchIn(work)) return PlaybackHeading(work)
    val prefix = when {
        seasonNumber == null -> ""
        Regex("""(?i)(?<![a-z])S\s*0*$seasonNumber(?!\d)|시즌\s*0*$seasonNumber(?!\d)|(?<!\d)0*$seasonNumber\s*시즌""").containsMatchIn(work) -> ""
        seasonNumber == 0 -> if ("스페셜" in work) "" else "스페셜 "
        else -> "시즌 $seasonNumber "
    }
    return PlaybackHeading(work, "$prefix${number}화")
}
