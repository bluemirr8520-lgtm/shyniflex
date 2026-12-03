package io.mirr.shynigsy.player.mpv

/** An EVENT playlist owns a fixed source offset. Its URL and growing duration are not a file timeline. */
internal class ServerHlsTimeline(sourceDurationMs: Long, streamStartPositionMs: Long) {
    val sourceDurationMs = sourceDurationMs.coerceAtLeast(0)
    val streamStartPositionMs = streamStartPositionMs.coerceAtLeast(0)

    fun clamp(positionMs: Long): Long = if (sourceDurationMs > 0) positionMs.coerceIn(0, sourceDurationMs)
        else positionMs.coerceAtLeast(0)

    fun sourcePosition(nativePositionMs: Long): Long = clamp(add(streamStartPositionMs, nativePositionMs.coerceAtLeast(0)))

    fun bufferedPosition(nativePositionMs: Long, bufferedDurationMs: Long): Long =
        sourcePosition(add(nativePositionMs.coerceAtLeast(0), bufferedDurationMs.coerceAtLeast(0)))

    /** The currently generated playlist duration must never cause early 95%/EOF completion. */
    fun duration(): Long? = sourceDurationMs.takeIf { it > 0 }

    fun acceptsEof(sourcePositionMs: Long): Boolean = sourceDurationMs <= 0 ||
        sourcePositionMs.coerceAtLeast(0) >= (sourceDurationMs - 2_000).coerceAtLeast(0)

    private fun add(left: Long, right: Long): Long = if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right
}
