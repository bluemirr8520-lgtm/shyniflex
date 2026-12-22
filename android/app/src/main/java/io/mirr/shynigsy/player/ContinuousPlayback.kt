package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.ApiException
import io.mirr.shynigsy.data.MediaItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import io.mirr.shynigsy.data.PlaybackNeighbors
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.canCompletePlexItem

/** Natural EOF, rather than a percentage or credits marker, is the only trigger. */
internal fun continuousPlaybackTarget(enabled: Boolean, spec: PlaybackSpec, neighbors: PlaybackNeighbors?): MediaItem? =
    if (enabled && canCompletePlexItem(spec)) verifiedCreditsNextEpisode(spec, neighbors) else null

internal class EpisodeLookupIncomplete : Exception()

private fun transientEpisodeRead(error: Exception): Boolean {
    val status = when (error) {
        is ApiException -> error.status
        is io.mirr.shynigsy.data.PlexRequestException -> error.status
        else -> 0
    }
    if (status != 0) return status in setOf(408, 500, 502, 503, 504)
    if (error !is ApiException && error !is java.io.IOException) return false
    return generateSequence<Throwable>(error) { it.cause }.take(5).any {
        it is java.net.SocketException || it is java.net.SocketTimeoutException || it is java.io.EOFException
    }
}

/** Only the read-only lookup may repeat. Empty metadata is not evidence of a series finale. */
internal suspend fun resolveContinuousEpisode(
    spec: PlaybackSpec, cached: PlaybackNeighbors?, stillCurrent: () -> Boolean,
    lookup: suspend () -> PlaybackNeighbors,
): MediaItem? {
    if (!stillCurrent()) return null
    continuousPlaybackTarget(true, spec, cached)?.let { return it }
    return withTimeout<MediaItem?>(16_000) {
        repeat(2) { attempt ->
            if (attempt > 0) {
                delay(400)
                if (!stillCurrent()) return@withTimeout null
            }
            val neighbors = try {
                lookup()
            } catch (error: Exception) {
                if (attempt > 0 || !transientEpisodeRead(error)) throw error
                return@repeat
            }
            if (!stillCurrent()) return@withTimeout null
            continuousPlaybackTarget(true, spec, neighbors)?.let { return@withTimeout it }
            if (neighbors.finalEpisode && neighbors.nextEpisode == null) return@withTimeout null
        }
        throw EpisodeLookupIncomplete()
    }
}

/** Retry from fresh metadata without queuing another completion for the finished episode.
 * Only an explicit user retry may repeat a failed playback decision. */
internal suspend fun prepareNextEpisode(
    spec: PlaybackSpec,
    cached: PlaybackNeighbors?,
    stillCurrent: () -> Boolean,
    lookup: suspend () -> PlaybackNeighbors,
    retry: suspend (Exception) -> Boolean,
    prepare: suspend (MediaItem) -> PlaybackSpec,
): PlaybackSpec? {
    var initial = cached
    while (stillCurrent()) {
        try {
            val target = resolveContinuousEpisode(spec, initial, stillCurrent, lookup) ?: return null
            if (!stillCurrent()) return null
            return withTimeout(20_000) { prepare(target) }.takeIf { stillCurrent() }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException)
                throw error
            if (!stillCurrent() || !retry(error)) return null
            initial = null
        }
    }
    return null
}

/** A frame observed during MPV probing counts only once that same engine settles. */
internal fun canFinishPlaybackHandoff(hasRestore: Boolean, firstFrame: Boolean, probing: Boolean): Boolean =
    hasRestore && firstFrame && !probing

/** Activity callbacks may independently report the same native EOF. */
internal class ContinuousPlaybackGate {
    private var active = false
    fun begin(): Boolean {
        if (active) return false
        active = true
        return true
    }
    fun isActive(): Boolean = active
    fun reset() { active = false }
}
