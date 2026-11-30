package io.mirr.shynigsy.plex

import io.mirr.shynigsy.data.MediaItem

/** Keep hydrated hero artwork while the hub supplies authoritative playback state. */
internal fun mergePlexContinueSnapshot(incoming: List<MediaItem>, previous: List<MediaItem>): List<MediaItem> {
    val old = previous.associateBy { it.libraryId to it.id }
    return incoming.map { current ->
        val cached = old[current.libraryId to current.id]?.takeIf {
            it.type == current.type && it.isSpoiler == current.isSpoiler &&
                it.showId == current.showId && it.viewItemId == current.viewItemId
        } ?: return@map current
        current.copy(summary = current.summary.ifBlank { cached.summary },
            backdrop = current.backdrop ?: cached.backdrop, poster = current.poster ?: cached.poster)
    }
}
