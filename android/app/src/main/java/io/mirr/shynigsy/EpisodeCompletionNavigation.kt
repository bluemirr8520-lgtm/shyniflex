package io.mirr.shynigsy

import io.mirr.shynigsy.data.MediaDetails
import io.mirr.shynigsy.data.MediaItem

/** Cached private series are valid only under the grant used to open playback. */
internal fun mayReuseCompletedSeries(episode: MediaItem, playbackGrant: Long?, currentGrant: Long): Boolean =
    !episode.isSpoiler || (playbackGrant != null && playbackGrant == currentGrant)

/** A verified show identity and privacy scope are required before restoring a series. */
internal fun completedEpisodeSeriesIndex(stack: List<MediaDetails>, episode: MediaItem): Int? {
    if (episode.type != "episode" || episode.id <= 0 || episode.libraryId <= 0 ||
        episode.viewItemId?.let { it > 0 } != true) return null
    return stack.indexOfLast { detail ->
        val series = detail.item
        if (series.type !in setOf("show", "tv") || series.id <= 0 || series.libraryId != episode.libraryId ||
            series.isSpoiler != episode.isSpoiler || (episode.showId != null && series.id != episode.showId)) false
        else {
            // A show and each of its episodes can have different view_item_id values.
            // An explicitly conflicting View on the same episode is still an identity failure.
            val sameEpisode = detail.children.filter { it.type == "episode" && it.id == episode.id }
            val exactChild = sameEpisode.singleOrNull()?.let { child ->
                child.libraryId == episode.libraryId && child.viewItemId == episode.viewItemId &&
                    child.isSpoiler == episode.isSpoiler && (child.showId == null || child.showId == series.id)
            } == true
            // When the completed episode is not already in the cached rows,
            // reuse only if its season can be selected unambiguously.
            val knownSeason = episode.seasonNumber?.let { number ->
                detail.seasons.count { it.seasonNumber == number } == 1
            } == true
            val sameShow = episode.showId == series.id && (exactChild || (sameEpisode.isEmpty() && knownSeason))
            sameShow || exactChild
        }
    }.takeIf { it >= 0 }
}

/** Do not infer an episode's show from title or a loosely matching server response. */
internal fun verifiedEpisodeInSeries(detail: MediaDetails, episode: MediaItem): Boolean {
    val show = detail.item
    if (episode.type != "episode" || episode.id <= 0 || episode.libraryId <= 0 ||
        episode.viewItemId?.let { it > 0 } != true || episode.showId?.let { it > 0 } != true ||
        show.type !in setOf("show", "tv") || show.id != episode.showId ||
        show.libraryId != episode.libraryId || show.isSpoiler != episode.isSpoiler) return false
    val child = detail.children.filter { it.type == "episode" && it.id == episode.id }.singleOrNull() ?: return false
    return child.libraryId == episode.libraryId && child.viewItemId == episode.viewItemId &&
        child.isSpoiler == episode.isSpoiler && (child.showId == null || child.showId == episode.showId)
}

private fun completionSeriesMatches(detail: MediaDetails, episode: MediaItem): Boolean {
    val show = detail.item
    return episode.type == "episode" && episode.id > 0 && episode.libraryId > 0 &&
        episode.viewItemId?.let { it > 0 } == true && episode.showId?.let { it > 0 } == true &&
        show.type in setOf("show", "tv") && show.id == episode.showId &&
        show.libraryId == episode.libraryId && show.isSpoiler == episode.isSpoiler
}

private fun completionSeasons(detail: MediaDetails): List<MediaItem> {
    val show = detail.item
    val candidates = detail.children.filter { season ->
        season.type == "season" && season.id > 0 && season.libraryId == show.libraryId &&
            season.isSpoiler == show.isSpoiler && (season.showId == null || season.showId == show.id)
    }
    val duplicateIds = candidates.groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys
    return candidates.filterNot { it.id in duplicateIds }
}

/** Find the exact completed episode even when a home card lacks its season number. */
internal suspend fun findCompletedEpisodeSeries(
    detail: MediaDetails,
    episode: MediaItem,
    searchOtherSeasons: Boolean = true,
    loadSeason: suspend (MediaItem) -> List<MediaItem>,
): MediaDetails? {
    if (!completionSeriesMatches(detail, episode)) return null
    val seasons = completionSeasons(detail)
    val preferred = episode.seasonNumber?.let { number ->
        val matches = seasons.filter { it.seasonNumber == number }
        if (searchOtherSeasons) matches.firstOrNull() else matches.singleOrNull()
    }
    val ordered = if (!searchOtherSeasons) listOfNotNull(preferred)
        else if (preferred == null) seasons else listOf(preferred) + seasons.filterNot { it.id == preferred.id }
    for (season in ordered) {
        val children = loadSeason(season)
        // Some authorized season responses omit the episode View ID. Recover it
        // only for the one exact, unambiguous completed episode, whose ID and
        // View were already bound to the just-completed playback.
        val matches = children.filter { it.type == "episode" && it.id == episode.id }
        val missingView = matches.singleOrNull()?.takeIf { child ->
            child.viewItemId == null && child.libraryId == episode.libraryId &&
                child.isSpoiler == episode.isSpoiler && (child.showId == null || child.showId == episode.showId)
        }
        val rebound = if (missingView == null) children else children.map { child ->
            if (child === missingView) child.copy(viewItemId = episode.viewItemId) else child
        }
        val result = detail.copy(children = rebound, seasons = seasons, selectedSeasonId = season.id)
        if (verifiedEpisodeInSeries(result, episode)) return result
    }
    return null
}

/** Restore browsing without claiming that any returned row is the completed file.
 * A server may group several physical versions under a different episode View.
 * This fallback uses only the authenticated series and season scopes; it never
 * infers an episode identity or creates a next-episode target. */
internal suspend fun fallbackCompletedEpisodeSeries(
    detail: MediaDetails,
    episode: MediaItem,
    loadSeason: suspend (MediaItem) -> List<MediaItem>,
): MediaDetails? {
    val show = detail.item
    if (!completionSeriesMatches(detail, episode)) return null
    val seasons = completionSeasons(detail)
    if (seasons.isEmpty()) return null
    val matching = episode.seasonNumber?.takeIf { it >= 0 }?.let { number ->
        seasons.filter { it.seasonNumber == number }.singleOrNull()
    }
    // An unknown or ambiguous hint does not establish an episode identity.
    // Open the first authorized season for browsing so both TV and mobile have
    // a populated, correctly selected season, without guessing the played item.
    val selected = matching ?: seasons.first()

    val rows = loadSeason(selected).filter { child ->
        child.type == "episode" && child.id > 0 && child.libraryId == show.libraryId &&
            child.isSpoiler == show.isSpoiler && (child.showId == null || child.showId == show.id)
    }
    return detail.copy(children = rows, seasons = seasons, selectedSeasonId = selected.id)
}
