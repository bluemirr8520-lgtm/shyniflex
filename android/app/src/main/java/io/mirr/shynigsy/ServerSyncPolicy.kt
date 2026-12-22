package io.mirr.shynigsy

import io.mirr.shynigsy.data.MediaItem

/** Monotonic deadlines; a slow/failed server never creates an overlapping polling backlog. */
internal class ServerSyncSchedule {
    private var watchAt: Long? = null
    private var catalogAt: Long? = null
    private var watchFailures = 0
    private var catalogFailures = 0
    private var recoveryStep = 0
    val recoveringStartup: Boolean get() = recoveryStep in 1..3

    fun watchDue(now: Long): Boolean = due(watchAt, now, 20_000L, watchFailures)
    fun catalogDue(now: Long): Boolean = if (recoveringStartup)
        due(catalogAt, now, 5_000L, recoveryStep - 1)
    else due(catalogAt, now, 60_000L, catalogFailures)
    fun started(now: Long, catalog: Boolean) {
        watchAt = now
        if (catalog) catalogAt = now
    }
    fun finished(now: Long, catalog: Boolean, success: Boolean, startupFailure: Boolean = false) {
        watchAt = now
        watchFailures = if (success) 0 else (watchFailures + 1).coerceAtMost(2)
        if (catalog) {
            catalogAt = now
            catalogFailures = if (success) 0 else (catalogFailures + 1).coerceAtMost(2)
            // Only the resumed, idle home can poll. Cap recovery to three
            // opportunities before restoring the normal outage backoff.
            recoveryStep = if (!success && startupFailure) (recoveryStep + 1).coerceAtMost(4) else 0
        }
    }
    fun reset() { watchAt = null; catalogAt = null; watchFailures = 0; catalogFailures = 0; recoveryStep = 0 }
    private fun due(previous: Long?, now: Long, interval: Long, failures: Int): Boolean =
        previous == null || now - previous >= interval * (1L shl failures)
}

internal fun retainCollectionWatchOverride(savedAt: Long, now: Long): Boolean = now - savedAt in 0 until 60_000L

private data class SyncItemKey(val library: Int, val id: Int, val type: String, val view: Int?, val isPrivate: Boolean)
private fun syncItemKey(item: MediaItem) = SyncItemKey(item.libraryId, item.id, item.type, item.viewItemId, item.isSpoiler)

/** Limit the lightweight refresh to the visible route, not all sixteen Home catalogs. */
internal fun watchSyncTargets(state: AppState, played: MediaItem?): List<MediaItem> {
    val visible = state.detailStack.lastOrNull()?.let { listOf(it.item) + it.children }
        ?: if (state.searchOpen) state.searchItems else if (state.library != null) state.items else state.continueItems
    return (listOfNotNull(played) + visible).filter { it.playable && !it.localResumeOnly &&
        it.id > 0 && it.libraryId > 0 && (!it.isSpoiler || state.spoilerUnlocked) }
        .distinctBy(::syncItemKey).take(100)
}

/** Update history only; late replies cannot overwrite metadata or local multipart positions. */
internal fun applyWatchSync(state: AppState, updates: List<MediaItem>): AppState {
    val byKey = updates.filterNot { it.localResumeOnly }.associateBy(::syncItemKey)
    fun update(item: MediaItem): MediaItem {
        if (item.localResumeOnly || (item.isSpoiler && !state.spoilerUnlocked)) return item
        val result = byKey[syncItemKey(item)] ?: return item
        return item.copy(watched = result.watched, resumeMs = result.resumeMs, watchState = result.watchState,
            durationMs = item.durationMs.takeIf { it > 0 } ?: result.durationMs)
    }
    return state.copy(items = state.items.map(::update), recentItems = state.recentItems.map(::update),
        searchItems = state.searchItems.map(::update), continueDetails = state.continueDetails?.let(::update),
        detailStack = state.detailStack.map { it.copy(item = update(it.item), children = it.children.map(::update)) },
        detailDiscovery = state.detailDiscovery.mapValues { (_, frame) -> frame.copy(parent = update(frame.parent),
            relatedItems = frame.relatedItems.map(::update), actorItems = frame.actorItems.map(::update)) })
}
