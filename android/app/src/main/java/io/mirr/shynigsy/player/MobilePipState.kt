package io.mirr.shynigsy.player

import kotlin.math.roundToInt

/** Auto-enter follows playback intent, including a short rebuffer after the first frame. */
internal data class MobilePipState(
    val supported: Boolean,
    val privateVideo: Boolean,
    val ready: Boolean,
    val playRequested: Boolean,
    val automatic: Boolean,
    val leavingForPicker: Boolean,
) {
    val available get() = supported && !privateVideo
    val canEnter get() = available && ready && !leavingForPicker
    val autoEnter get() = canEnter && automatic && playRequested
}

// Android accepts 1:2.39 through 2.39:1. Stay just inside both limits after rounding.
internal fun pipAspectThousandths(width: Int, height: Int, pixelRatio: Float, trackAspect: Float?): Int {
    val aspect = if (width > 0 && height > 0 && pixelRatio.isFinite() && pixelRatio > 0f)
        width.toDouble() * pixelRatio / height
    else trackAspect?.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: (16.0 / 9)
    return (aspect * 1000).roundToInt().coerceIn(419, 2390)
}
