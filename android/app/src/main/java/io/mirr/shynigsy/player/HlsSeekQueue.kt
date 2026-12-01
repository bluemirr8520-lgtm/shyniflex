package io.mirr.shynigsy.player

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One server create at a time; a newer gesture replaces the queued target, never the in-flight create. */
internal class HlsSeekQueue {
    private var pending: Long? = null
    var playing: Boolean = false
        private set

    fun request(positionMs: Long, playIntent: Boolean) {
        pending = positionMs.coerceAtLeast(0)
        playing = playIntent
    }

    fun take(): Long? = pending.also { pending = null }
    fun hasPending(): Boolean = pending != null
    fun setPlayIntent(value: Boolean) { playing = value }
    fun clear() { pending = null }
}

/** A failed/canceled create never returns the old (possibly destroyed) playlist as a usable result. */
internal suspend fun <T> resolveLatestHlsSeek(
    initial: T,
    queue: HlsSeekQueue,
    create: suspend (T, Long) -> T,
    stillCurrent: () -> Boolean,
    discard: (T) -> Unit,
): T? {
    var source = initial
    while (true) {
        val target = queue.take() ?: return null
        val replacement = create(source, target)
        var accepted = false
        try {
            currentCoroutineContext().ensureActive()
            if (!stillCurrent()) return null
            if (!queue.hasPending()) {
                accepted = true
                return replacement
            }
            source = replacement
        } finally {
            if (!accepted) discard(replacement)
        }
    }
}
