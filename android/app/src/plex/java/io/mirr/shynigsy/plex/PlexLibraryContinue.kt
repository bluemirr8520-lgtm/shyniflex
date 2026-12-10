package io.mirr.shynigsy.plex

import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaWatchState

/** Reuse the current authorized continue hub, including the next unwatched episode at offset zero. */
internal fun plexLibraryContinue(items: List<MediaItem>, libraryId: Int): List<MediaItem> =
    items.filter { libraryId > 0 && it.libraryId == libraryId && it.id > 0 && it.playable &&
        !it.watched && it.watchState != MediaWatchState.WATCHED && !it.isSpoiler }.distinctBy { it.id }

internal fun samePlexContinueItem(a: MediaItem, b: MediaItem): Boolean =
    a.id == b.id && a.libraryId == b.libraryId && a.type == b.type &&
        a.showId == b.showId && a.viewItemId == b.viewItemId

internal fun detailRequestMatches(expected: PlexPage.Detail, current: PlexPage.Detail?): Boolean =
    current != null && expected.item.id == current.item.id && expected.item.libraryId == current.item.libraryId &&
        expected.item.type == current.item.type &&
        expected.selectedSeasonId == current.selectedSeasonId
