package io.mirr.shynigsy

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.mirr.shynigsy.data.SpoilerAccessRegistry
import io.mirr.shynigsy.player.removeRetiredVideoSettings
import java.util.Collections
import java.util.IdentityHashMap

/** Activity handoffs retain access; leaving the application clears every process-only grant. */
class ShyniflexApplication : Application(), Application.ActivityLifecycleCallbacks {
    private val handler = Handler(Looper.getMainLooper())
    private val started = Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())
    // A public video floating over another app must not keep a private library unlocked.
    private fun onlyFloatingWindows() = started.all { it.isInPictureInPictureMode }
    private val lockInBackground = Runnable { if (onlyFloatingWindows()) SpoilerAccessRegistry.clearAll() }

    internal fun updateSpoilerLock() {
        handler.removeCallbacks(lockInBackground)
        if (onlyFloatingWindows()) handler.postDelayed(lockInBackground, 300)
    }

    override fun onCreate() {
        super.onCreate()
        removeRetiredVideoSettings(getSharedPreferences("gsy_settings", MODE_PRIVATE),
            getSharedPreferences("mpv_hdr_picture", MODE_PRIVATE))
        registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityStarted(activity: Activity) {
        started.add(activity)
        updateSpoilerLock()
    }

    override fun onActivityStopped(activity: Activity) {
        started.remove(activity)
        updateSpoilerLock()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) { started.remove(activity) }
}
