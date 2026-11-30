package io.mirr.shynigsy.plex

/** Monotonic foreground cadence. Failures back off; callers never overlap a window. */
internal class PlexSyncWindow(private val intervalMs: Long) {
    private var nextAttempt = 0L
    private var failures = 0
    private var running: Long? = null
    private var sequence = 0L
    private var invalidated = false

    fun begin(nowMs: Long): Long? {
        if (running != null || nowMs < nextAttempt) return null
        invalidated = false
        return (++sequence).also { running = it }
    }

    fun finish(nowMs: Long, success: Boolean, attempt: Long? = null) {
        if (attempt != null && attempt != running) return
        running = null
        failures = if (success) 0 else (failures + 1).coerceAtMost(3)
        nextAttempt = if (attempt != null && invalidated && success) 0L
            else nowMs + (intervalMs * (1L shl failures)).coerceAtMost(120_000L)
        invalidated = false
    }

    fun cancel(attempt: Long) { if (running == attempt) running = null }
    fun invalidate() { nextAttempt = 0L; invalidated = true }
    fun reset() { running = null; failures = 0; nextAttempt = 0L; invalidated = false }
}
