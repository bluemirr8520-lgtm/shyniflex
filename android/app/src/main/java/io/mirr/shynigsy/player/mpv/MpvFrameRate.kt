package io.mirr.shynigsy.player.mpv

import android.os.Build
import android.view.Surface

/** Hint the video's actual cadence to Android. No display mode or audio clock changes. */
internal class MpvFrameRate {
    private var surface: Surface? = null
    private var applied = 0f

    fun attach(next: Surface?) {
        if (surface !== next) {
            setRate(0f)
            surface = next
            applied = 0f
        }
    }

    fun setRate(rate: Float) {
        if (Build.VERSION.SDK_INT < 30 || rate == applied) return
        val output = surface?.takeIf { it.isValid } ?: return
        try {
            // The two-argument variant permits only seamless refresh-rate switches.
            output.setFrameRate(rate, if (rate == 0f) Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                else Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            applied = rate
        } catch (_: IllegalStateException) {
            // Surface destruction can race an asynchronous playback event.
        } catch (_: IllegalArgumentException) {
            // Some vendor implementations reject rates outside their supported modes.
        }
    }
}

internal fun mpvFrameRate(fps: Double?, speed: Float): Float {
    if (fps == null || fps !in 1.0..240.0) return 0f
    return (fps * speed).toFloat().takeIf { it in 1f..240f } ?: 0f
}
