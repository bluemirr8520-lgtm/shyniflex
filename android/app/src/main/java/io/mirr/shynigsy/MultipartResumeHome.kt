package io.mirr.shynigsy

import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaWatchState

/** Presentation-only cards; never include these in the server Home snapshot. */
internal data class MultipartResumeHomeSnapshot(
    val accountScope: String,
    val grantRevision: Long,
    val cards: List<MediaItem>,
)

/** Server metadata wins; verified local position may decorate the exact same movie and View. */
internal fun mergeMultipartResumeHome(server: List<MediaItem>, local: MultipartResumeHomeSnapshot?,
    accountScope: String?, libraries: List<Library>, privateUnlocked: Boolean, grantRevision: Long,
    deniedViews: Set<Int> = emptySet()): List<MediaItem> {
    if (accountScope == null || local?.accountScope != accountScope) return server
    val authorized = libraries.groupBy { it.id }
    fun key(item: MediaItem) = listOf(item.libraryId, item.viewItemId ?: item.id, item.type, item.isSpoiler)
    val eligible = local.cards.filter { item ->
        item.localResumeOnly && item.type == "movie" && item.id > 0 && item.viewItemId?.let { it > 0 } == true &&
            item.playbackPartId?.let { it > 0 } == true && item.resumeMs >= 0 && item.durationMs >= 0 &&
            !item.watched && item.libraryId !in deniedViews &&
            authorized[item.libraryId]?.singleOrNull()?.let { it.type == "movie" && it.isSpoiler == item.isSpoiler } == true &&
            (!item.isSpoiler || (privateUnlocked && local.grantRevision == grantRevision))
    }
    val visibleServer = server.map { original ->
        // Never transfer a local part across different representatives of the same View,
        // an explicit file choice, or a server-completed work. Duplicate local identities
        // are ambiguous and are not allowed to decorate a server card.
        val same = eligible.filter { candidate -> candidate.id == original.id && candidate.libraryId == original.libraryId &&
            candidate.viewItemId == original.viewItemId && candidate.type == original.type && candidate.isSpoiler == original.isSpoiler }
            .singleOrNull()
        if (same == null || original.watched || original.watchState == MediaWatchState.WATCHED || original.navigationPartId != null) original
        else original.copy(resumeMs = same.resumeMs, durationMs = same.durationMs, playbackPartId = same.playbackPartId,
            localResumeOnly = true, displaySubtitle = "이 기기에서 이어보기")
    }
    val seen = server.map(::key).toMutableSet()
    // A missing server View does not prove which View it belongs to. Keep the
    // server card unchanged, but avoid adding a duplicate of its exact item.
    val unknownServerViews = server.filter { (it.viewItemId ?: 0) <= 0 }
        .map { listOf(it.libraryId, it.id, it.type, it.isSpoiler) }.toSet()
    val extra = eligible.filter {
        listOf(it.libraryId, it.id, it.type, it.isSpoiler) !in unknownServerViews && seen.add(key(it))
    }
    // A newly watched local-only movie should remain visible even when the
    // server shelf is long. Duplicate works still retain the server's card.
    return extra + visibleServer
}
