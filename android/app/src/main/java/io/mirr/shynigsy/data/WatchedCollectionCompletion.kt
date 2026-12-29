package io.mirr.shynigsy.data

import io.mirr.shynigsy.player.PlaybackCompletionSignals

/** Only after a successful watch save. Lifecycle stops and routine threshold ticks are not exits. */
internal fun completedCollectionItem(spec: PlaybackSpec, state: String, userLeftItem: Boolean = false): MediaItem? =
    spec.sourceItem?.takeIf {
        (state == "completed" || (state == "stopped" && userLeftItem)) &&
            canCompletePlexItem(spec) && it.playable && it.id > 0 && it.libraryId > 0 && spec.partId > 0 &&
            it.viewItemId?.let { view -> view > 0 } == true &&
            it.id == spec.itemId && it.libraryId == spec.libraryId && it.viewItemId == spec.viewItemId
    }

/** An episode's collection write changes its entire series, so sibling watch choices also fence it. */
internal fun collectionChoiceIsCurrent(
    scope: String?, item: MediaItem, revision: Long,
    currentRevision: Long = PlaybackCompletionSignals.choiceRevision(),
    choiceCurrent: (String?, MediaItem?, Long) -> Boolean = PlaybackCompletionSignals::isChoiceCurrent,
): Boolean {
    if (scope == null || item.id <= 0 || item.libraryId <= 0) return false
    val target = when (item.type) {
        "movie" -> item
        "show" -> item.copy(showId = null, seasonNumber = null, episodeNumber = null)
        "episode", "season" -> {
            val show = item.showId?.takeIf { it > 0 } ?: return revision == currentRevision
            item.copy(id = show, type = "show", viewItemId = show,
                showId = null, seasonNumber = null, episodeNumber = null)
        }
        else -> return false
    }
    return choiceCurrent(scope, target, revision)
}
