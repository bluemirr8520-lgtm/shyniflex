package io.mirr.shynigsy.player

import android.os.SystemClock
import android.view.Display
import android.view.Window
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import io.mirr.shynigsy.player.mpv.MpvPlayer
import kotlin.math.abs
import kotlin.math.round

internal data class TvRateMode(val id: Int, val width: Int, val height: Int, val hz: Float)

/** Keep an already even cadence (e.g. 29.97 on 59.94). Never trade 4K for 1080p,
 * or silently substitute 24.000 for 24000/1001. Allow normal metadata rounding. */
internal fun selectTvRateMode(current: TvRateMode, supported: List<TvRateMode>,
    fps: Double?, speed: Float): TvRateMode? {
    if (fps == null || fps !in 1.0..240.0) return null
    val rate = fps * speed
    if (rate !in 1.0..240.0) return null
    fun compatible(mode: TvRateMode): Boolean {
        if (mode.id <= 0 || mode.width != current.width || mode.height != current.height ||
            !mode.hz.isFinite() || mode.hz <= 0f) return false
        val repeats = round(mode.hz / rate)
        return repeats >= 1 && abs(mode.hz - repeats * rate) <= mode.hz * 0.00025
    }
    if (compatible(current)) return current
    return supported.filter(::compatible).minByOrNull { it.hz }
}

/** A request belongs only to this playback window. Android may ignore it.
 * Report a match only after the physical mode actually changes. */
internal class TvRatePolicy {
    private var original: Int? = null
    private var requested: Int? = null
    private var candidate: Int? = null
    private var sinceMs = 0L
    private var settleUntilMs = 0L
    var matchedHz: Float? = null
        private set
    val ownsRequest: Boolean get() = requested != null

    // A user pause, seek or cache interruption must not cause two HDMI switches.
    fun interrupt(changingSource: Boolean = false) {
        candidate = null
        if (changingSource) matchedHz = null
    }

    fun clear(windowPreference: Int): Int? {
        val restore = original?.takeIf { requested == windowPreference && it != windowPreference }
        interrupt()
        settleUntilMs = 0L
        matchedHz = null
        original = null
        requested = null
        return restore
    }

    fun sample(nowMs: Long, windowPreference: Int, current: TvRateMode, target: TvRateMode?): Int? {
        if (requested != null && requested != windowPreference) clear(windowPreference)
        matchedHz = current.hz.takeIf { target?.id == current.id }
        val change = when {
            target == null -> original
            target.id == current.id -> null
            else -> target.id
        }
        if (change == null || change == windowPreference || nowMs < settleUntilMs) {
            interrupt()
            return null
        }
        // Wait for consistent playback observations. An unsupported new rate
        // releases a previous match instead of retaining the last film's mode.
        if (candidate != change) {
            candidate = change
            sinceMs = nowMs
            return null
        }
        if (nowMs - sinceMs < 500) return null
        interrupt()
        settleUntilMs = nowMs + 3_000
        if (change == original) {
            original = null
            requested = null
        } else {
            if (original == null) original = windowPreference
            requested = change
        }
        return change
    }
}

@UnstableApi
internal class TvFrameRateMatch {
    private val policy = TvRatePolicy()
    private var nextSampleMs = 0L
    val matchedHz: Float? get() = policy.matchedHz

    fun update(window: Window, active: Player?, enabled: Boolean, videoReady: Boolean) {
        if (!enabled || (active != null && active !is MpvPlayer) || active?.playerError != null) {
            restore(window)
            return
        }
        // MPV can end and be replaced inside this activity during autoplay.
        // Hold through that gap. The next item re-evaluates its own cadence;
        // final completion and leaving the player explicitly restore the mode.
        if (active !is MpvPlayer || !videoReady || !active.isPlaying) {
            policy.interrupt(active == null || !videoReady || active.playbackState == Player.STATE_ENDED)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now < nextSampleMs) return
        nextSampleMs = now + 500
        val display = window.decorView.display?.takeIf { it.isValid } ?: return
        val current = display.mode.rateMode()
        val target = selectTvRateMode(current, display.supportedModes.map { it.rateMode() },
            active.displayMatchFps(), active.playbackParameters.speed)
        val request = policy.sample(now, window.attributes.preferredDisplayModeId, current, target)
        if (request != null) apply(window, request)
    }

    fun restore(window: Window) {
        nextSampleMs = 0L
        val previous = policy.clear(if (policy.ownsRequest) window.attributes.preferredDisplayModeId else 0)
        if (previous != null) apply(window, previous)
    }

    private fun apply(window: Window, modeId: Int) {
        val attributes = window.attributes
        if (attributes.preferredDisplayModeId == modeId) return
        attributes.preferredDisplayModeId = modeId
        window.attributes = attributes
    }

    private fun Display.Mode.rateMode() = TvRateMode(modeId, physicalWidth, physicalHeight, refreshRate)
}
