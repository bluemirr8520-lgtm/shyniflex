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

/** Only repeat a transient failure of the read-only episode lookup. Never repeat
 * a playback decision, or substitute a file when the server has no verified next episode. */
internal suspend fun resolveContinuousEpisode(
    spec: PlaybackSpec, cached: PlaybackNeighbors?, stillCurrent: () -> Boolean,
    lookup: suspend () -> PlaybackNeighbors,
): MediaItem? {
    if (!stillCurrent()) return null
    continuousPlaybackTarget(true, spec, cached)?.let { return it }
    return withTimeout(16_000) {
        val neighbors = try {
            lookup()
        } catch (error: Exception) {
            val transient = when (error) {
                is ApiException -> error.status in setOf(408, 500, 502, 503, 504) ||
                    (error.status == 0 && error.cause is java.net.SocketException) ||
                    (error.status == 0 && error.cause is java.net.SocketTimeoutException)
                is java.net.SocketTimeoutException, is java.net.SocketException, is java.io.EOFException -> true
                else -> false
            }
            if (!transient) throw error
            delay(400)
            if (!stillCurrent()) return@withTimeout null
            lookup()
        }
        continuousPlaybackTarget(true, spec, neighbors).takeIf { stillCurrent() }
    }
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
