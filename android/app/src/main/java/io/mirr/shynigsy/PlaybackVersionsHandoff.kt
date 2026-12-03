package io.mirr.shynigsy

import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaVersion
import io.mirr.shynigsy.data.ShyniClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async

/** A pending catalog read, never a playback grant or a completed-result cache. */
internal data class PlaybackVersionsOwner(
    private val client: ShyniClient,
    private val server: String,
    private val account: String?,
    private val itemId: Int,
    private val libraryId: Int,
    private val viewItemId: Int?,
    private val type: String,
    private val spoiler: Boolean,
    private val navigationPartId: Int?,
    private val playbackPartId: Int?,
    private val grant: Long,
) {
    // Account values are equality keys only, not diagnostics.
    override fun toString() = "PlaybackVersionsOwner(redacted)"

    companion object {
        fun capture(client: ShyniClient, item: MediaItem, grant: Long) = PlaybackVersionsOwner(
            client, client.server, client.token, item.id, item.libraryId, item.viewItemId,
            item.type, item.isSpoiler, item.navigationPartId, item.playbackPartId, grant)
    }
}

/**
 * The detail request owns a read until playback explicitly takes it before cancelling
 * that request. Any other cancellation cancels the actual HTTP call. Completed rows
 * remain the existing ViewModel cache's responsibility.
 */
internal class PlaybackVersionsHandoff(private val scope: CoroutineScope) {
    internal class Pending internal constructor(internal val owner: PlaybackVersionsOwner,
        internal val result: Deferred<List<MediaVersion>>) {
        internal var transferred = false
        suspend fun await(): List<MediaVersion> = result.await()
        fun cancel() = result.cancel()
        fun cancelWhenFinished(owner: Job) { owner.invokeOnCompletion { result.cancel() } }
    }

    private var pending: Pending? = null

    @Synchronized fun start(owner: PlaybackVersionsOwner, request: suspend () -> List<MediaVersion>): Pending {
        pending?.cancel()
        val work = Pending(owner, scope.async(start = CoroutineStart.LAZY) { request() })
        pending = work
        work.result.start()
        return work
    }

    suspend fun awaitDetail(work: Pending): List<MediaVersion> = try {
        work.await()
    } finally {
        synchronized(this) {
            if (pending === work) pending = null
            if (!work.transferred) work.cancel()
        }
    }

    /** Called synchronously before the old request Job is cancelled. */
    @Synchronized fun take(owner: PlaybackVersionsOwner): Pending? {
        val work = pending?.takeIf { it.owner == owner && !it.result.isCancelled } ?: return null
        pending = null
        work.transferred = true
        return work
    }
}
