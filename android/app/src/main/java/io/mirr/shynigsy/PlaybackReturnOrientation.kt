package io.mirr.shynigsy

import android.app.Activity
import android.app.ActivityManager
import android.content.pm.ActivityInfo
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.OrientationEventListener
import android.view.Surface
import android.view.ViewTreeObserver

internal data class PlaybackReturnOrientationState(
    val originalRequest: Int,
    val fixedRequest: Int,
    val displayRotation: Int,
    val playbackPending: Boolean,
)

/** Only the browsing Activity is pinned; the separate player keeps its landscape sensor policy. */
internal class PlaybackReturnOrientation(
    private val activity: Activity,
    private val smallestWidthDp: () -> Int = { activity.resources.configuration.smallestScreenWidthDp },
) {
    private fun phonePortrait() = portraitAfterPlayback(smallestWidthDp(), activity.isTelevision(),
        activity.isInMultiWindowMode, activity.isInPictureInPictureMode)

    private fun pinPhone(pending: Boolean) {
        stopListening()
        val original = state?.originalRequest ?: activity.requestedOrientation
        state = PlaybackReturnOrientationState(original, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            Surface.ROTATION_0, pending)
        if (activity.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    private var state: PlaybackReturnOrientationState? = null
    private var resumed = false
    private var destroyed = false
    private var listening = false
    private val handler = Handler(Looper.getMainLooper())
    private val poseGate = PlaybackReturnPoseGate()
    private val releaseGate = PlaybackReturnReleaseGate()
    private var returnDrawObserver: ViewTreeObserver? = null
    private var returnDrawPosted = false
    private val reverseDefaultRotation by lazy {
        runCatching {
            val resource = activity.resources.getIdentifier("config_reverseDefaultRotation", "bool", "android")
            resource != 0 && activity.resources.getBoolean(resource)
        }.getOrDefault(false)
    }
    private val sensor by lazy {
        object : OrientationEventListener(activity, SensorManager.SENSOR_DELAY_NORMAL) {
            override fun onOrientationChanged(orientation: Int) {
                val current = state ?: return
                if (!resumed || current.playbackPending || destroyed) return
                handler.removeCallbacks(releaseAfterStablePose)
                val delay = poseGate.observe(current.displayRotation, orientation, SystemClock.elapsedRealtime()) ?: return
                handler.postDelayed(releaseAfterStablePose, delay)
            }
        }
    }
    private val releaseAfterStablePose = Runnable {
        releaseIfReady()
    }
    private val releaseAfterTimeout = Runnable {
        releaseIfReady()
    }
    private val afterReturnDraw = Runnable {
        stopWaitingForReturnDraw()
        if (resumed && !destroyed && state?.playbackPending == false) {
            val now = SystemClock.elapsedRealtime()
            releaseGate.frameDrawn(now)
            releaseIfReady()
            if (state != null) handler.postDelayed(releaseAfterTimeout,
                requireNotNull(releaseGate.timeoutRemainingMs(now)))
        }
    }
    private val returnDrawListener = ViewTreeObserver.OnDrawListener {
        if (!returnDrawPosted && resumed && activity.window.decorView.hasWindowFocus()) {
            returnDrawPosted = true
            // Run after the drawing traversal, so even a sensor already matching the
            // old pose cannot change the first visible list frame back to the player pose.
            handler.post(afterReturnDraw)
        }
    }
    private val returnFocusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused) activity.window.decorView.invalidate()
    }

    fun restore(savedInstanceState: Bundle?) {
        val saved = savedInstanceState?.getBundle(STATE_KEY) ?: return
        if (saved.getInt("version") != 1 || activity.isTelevision()) return
        val original = saved.getInt("original", Int.MIN_VALUE)
        val fixed = saved.getInt("fixed", Int.MIN_VALUE)
        val rotation = saved.getInt("rotation", Int.MIN_VALUE)
        if (original !in ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED..ActivityInfo.SCREEN_ORIENTATION_LOCKED ||
            !isFixedPlaybackReturnOrientation(fixed) || rotation !in Surface.ROTATION_0..Surface.ROTATION_270) return
        if (!canHoldDirection()) {
            activity.requestedOrientation = original
            return
        }
        val pending = saved.getBoolean("pending")
        state = PlaybackReturnOrientationState(original, fixed, rotation, pending)
        if (phonePortrait()) pinPhone(pending) else activity.requestedOrientation = fixed
    }

    fun save(outState: Bundle) {
        outState.remove(STATE_KEY)
        val current = state ?: return
        // onSaveInstanceState can precede isChangingConfigurations becoming true.
        // Preserve the original request through recreation, including a return to portrait.
        outState.putBundle(STATE_KEY, Bundle().apply {
            putInt("version", 1)
            putInt("original", current.originalRequest)
            putInt("fixed", current.fixedRequest)
            putInt("rotation", current.displayRotation)
            putBoolean("pending", current.playbackPending)
        })
    }

    fun beforePlayback() {
        if (destroyed) return
        if (phonePortrait()) return pinPhone(pending = true)
        if (!canHoldDirection()) return
        stopListening()
        // Starting another film before the physical device catches up must not lose
        // the original automatic-rotation policy behind our temporary fixed request.
        val previous = state
        if (previous != null) {
            state = previous.copy(playbackPending = true)
            activity.requestedOrientation = previous.fixedRequest
            return
        }
        val rotation = displayRotation() ?: return
        val fixed = fixedPlaybackReturnOrientation(activity.resources.configuration.orientation, rotation,
            reverseDefaultRotation) ?: return
        state = PlaybackReturnOrientationState(activity.requestedOrientation, fixed, rotation, playbackPending = true)
        // Set this before launching. A result callback alone is too late to prevent
        // the parent first appearing at the player's current sensor direction.
        activity.requestedOrientation = fixed
    }

    fun playbackReturned() {
        if (destroyed) return
        // A recreated launcher can receive the result even without a saved hold.
        if (phonePortrait()) return pinPhone(pending = false)
        val current = state ?: return
        if (!current.playbackPending) return
        state = current.copy(playbackPending = false)
        activity.requestedOrientation = current.fixedRequest
        startListening()
    }

    /** Only a confirmed return to this task's top Activity may repair a missing result callback. */
    @Suppress("DEPRECATION")
    fun reconcilePendingPlayback(): Boolean {
        if (destroyed || state?.playbackPending != true) return false
        val returnedToThisActivity = runCatching {
            activity.getSystemService(ActivityManager::class.java).appTasks
                .firstOrNull { it.taskInfo.id == activity.taskId }
                ?.taskInfo?.topActivity == activity.componentName
        }.getOrDefault(false)
        if (!returnedToThisActivity) return false
        playbackReturned()
        return true
    }

    fun onResume() {
        resumed = true
        startListening()
    }

    fun onPause() {
        resumed = false
        stopListening()
    }

    fun onStop(changingConfigurations: Boolean) {
        // The stop caused by launching the player must retain the parent's direction.
        // A phone's portrait request belongs to this browsing Activity, including
        // short background visits. It does not affect the player or other apps.
        if (!changingConfigurations && state?.playbackPending == false && !phonePortrait()) release()
    }

    fun onDestroy() {
        destroyed = true
        stopListening()
        state = null
    }

    fun launchFailed() { release() }

    private fun canHoldDirection(): Boolean = phonePortrait() || (!activity.isTelevision() &&
        !activity.isInMultiWindowMode && !activity.isInPictureInPictureMode && sensor.canDetectOrientation())

    private fun startListening() {
        if (destroyed || !resumed || state?.playbackPending != false || listening) return
        // Do not arm the tablet's pose or two-second release timer on phones.
        if (phonePortrait()) return pinPhone(pending = false)
        if (!canHoldDirection()) { release(); return }
        poseGate.reset()
        releaseGate.reset()
        returnDrawPosted = false
        activity.window.decorView.let { view ->
            returnDrawObserver = view.viewTreeObserver.also {
                it.addOnDrawListener(returnDrawListener)
                it.addOnWindowFocusChangeListener(returnFocusListener)
            }
            view.invalidate()
        }
        listening = true
        sensor.enable()
    }

    private fun stopListening() {
        if (listening) sensor.disable()
        listening = false
        handler.removeCallbacks(releaseAfterStablePose)
        handler.removeCallbacks(releaseAfterTimeout)
        handler.removeCallbacks(afterReturnDraw)
        stopWaitingForReturnDraw()
        poseGate.reset()
        releaseGate.reset()
    }

    private fun stopWaitingForReturnDraw() {
        returnDrawObserver?.takeIf { it.isAlive }?.let {
            it.removeOnDrawListener(returnDrawListener)
            it.removeOnWindowFocusChangeListener(returnFocusListener)
        }
        returnDrawObserver = null
        returnDrawPosted = false
    }

    private fun releaseIfReady() {
        val now = SystemClock.elapsedRealtime()
        if (resumed && !destroyed && state?.playbackPending == false &&
            releaseGate.canRelease(now, poseGate.isStable(now))) release()
    }

    private fun release() {
        val original = state?.originalRequest ?: return
        stopListening()
        state = null
        if (!destroyed) activity.requestedOrientation = original
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int? = if (Build.VERSION.SDK_INT >= 30) activity.display?.rotation
        else activity.windowManager.defaultDisplay.rotation

    private companion object { const val STATE_KEY = "playback_return_orientation" }
}
