package io.mirr.shynigsy.data

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * A single, one-use handoff from the visible selection to Play. Owned by one
 * authenticated PlexClient. The reader owns the HTTP call and its cancellation.
 * The player still resolves the part, tracks, session and network policy at Play.
 */
internal class PlexPlaybackHint(
    private val nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) {
    private class Entry(val source: MediaItem, val startedMs: Long) {
        val result = CompletableDeferred<Pair<PlexItemInfo, JSONObject>?>()
    }

    private val slot = AtomicReference<Entry?>()

    fun invalidate() {
        slot.getAndSet(null)?.result?.complete(null)
    }

    suspend fun capture(item: MediaItem, read: suspend () -> Pair<PlexItemInfo, JSONObject>): PlexItemInfo {
        if (!item.playable || item.libraryId <= 0 || item.isSpoiler) {
            invalidate()
            return read().first
        }
        val entry = Entry(item, nowMs())
        slot.getAndSet(entry)?.result?.complete(null)
        try {
            val snapshot = read()
            currentCoroutineContext().ensureActive()
            entry.result.complete(snapshot)
            return snapshot.first
        } finally {
            // A failed/cancelled speculative request must never fail a real Play.
            if (entry.result.complete(null)) slot.compareAndSet(entry, null)
        }
    }

    suspend fun take(item: MediaItem, selectedPartId: Int?, requireCurrent: () -> Unit): JSONObject? {
        val entry = slot.get() ?: return null
        try {
            if (!item.playable || item.isSpoiler || !sameItem(item, entry.source)) return null
            val remaining = 3_000L - (nowMs() - entry.startedMs)
            if (remaining <= 0) return null
            // A slow browse request must not pin playback to its full HTTP timeout.
            val snapshot = withTimeoutOrNull(minOf(remaining, 250L)) { entry.result.await() }
            currentCoroutineContext().ensureActive()
            requireCurrent()
            val (info, row) = snapshot ?: return null
            val fresh = info.item
            if (nowMs() - entry.startedMs >= 3_000L || !sameItem(item, fresh) ||
                row.optInt("librarySectionID") != item.libraryId || fresh.playbackPartId == null ||
                fresh.resumeMs != item.resumeMs || fresh.watched != item.watched ||
                (item.playbackPartId != null && item.playbackPartId != fresh.playbackPartId) ||
                (selectedPartId != null && info.versions.none { it.partId == selectedPartId })) return null
            return if (slot.compareAndSet(entry, null)) row else null
        } finally {
            slot.compareAndSet(entry, null)
        }
    }

    private fun sameItem(a: MediaItem, b: MediaItem) =
        a.id == b.id && a.libraryId == b.libraryId && a.type == b.type &&
            (a.showId == null || b.showId == null || a.showId == b.showId)
}
