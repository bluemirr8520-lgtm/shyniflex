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

/** Find the exact completed episode even when a home card lacks its season number. */
internal suspend fun findCompletedEpisodeSeries(
    detail: MediaDetails,
    episode: MediaItem,
    loadSeason: suspend (MediaItem) -> List<MediaItem>,
): MediaDetails? {
    val seasons = detail.children.filter { it.type == "season" }
    val preferred = episode.seasonNumber?.let { number -> seasons.firstOrNull { it.seasonNumber == number } }
    val ordered = if (preferred == null) seasons else listOf(preferred) + seasons.filterNot { it.id == preferred.id }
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
