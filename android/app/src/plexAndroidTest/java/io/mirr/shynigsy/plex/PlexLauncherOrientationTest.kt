package io.mirr.shynigsy.plex

import android.app.KeyguardManager
import android.app.UiAutomation
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Surface
import android.view.WindowManager
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.mirr.shynigsy.OrientationPlaybackFixture
import io.mirr.shynigsy.R
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.NativePlayerActivity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Covers the real Plex launcher and ActivityResult callback, beyond the shared isolated helper host. */
@RunWith(AndroidJUnit4::class)
class PlexLauncherOrientationTest {
    @Test fun actualLauncherPlayAndBackKeepPortraitAfterTheOldDeadline() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("Use only the isolated Plex QA app", "io.mirr.shyniflex.plex.renewed.spoilerqa", context.packageName)
        assertFalse("Unlock the device first", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assumeTrue((context.getSystemService(Context.SENSOR_SERVICE) as SensorManager).getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null)
        val sessions = SessionStore(context)
        assertNull("This launcher fixture requires a clean synthetic QA session", sessions.loadLast())
        val preferences = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val saved = HashMap(preferences.all)
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val previousServer = encrypted.getString("last_server", null)
        val resolver = context.contentResolver
        val originalAuto = Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1)
        val originalRotation = Settings.System.getInt(resolver, Settings.System.USER_ROTATION, Surface.ROTATION_0)
        val native = AtomicReference<NativePlayerActivity?>()
        val returnArmed = AtomicBoolean()
        val returnedFrame = AtomicReference<Triple<Int, Int, Int>?>()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is NativePlayerActivity) {
                if (stage == Stage.RESUMED) native.set(activity)
                if (stage == Stage.DESTROYED) native.compareAndSet(activity, null)
            }
            if (activity is PlexMainActivity && stage == Stage.CREATED) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity.window.decorView.viewTreeObserver.addOnPreDrawListener {
                    if (returnArmed.get() && activity.window.decorView.hasWindowFocus()) {
                        @Suppress("DEPRECATION")
                        val rotation = activity.windowManager.defaultDisplay.rotation
                        returnedFrame.compareAndSet(null, Triple(rotation, activity.resources.configuration.orientation, activity.requestedOrientation))
                    }
                    true
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        OrientationPlaybackFixture(instrumentation.context.assets.open("media3/gesture-av.mp4").use { it.readBytes() }).use { fixture ->
            try {
                assertTrue(instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0))
                preferences.edit().putString("playback_engine", "mpv").putFloat("playback_speed", 1f)
                    .remove("picture_settings_v1").putBoolean("picture_smooth_playback_migrated_v1", true)
                    .putBoolean("continuous_playback", false).putBoolean("audio_passthrough", false).commit()
                ActivityScenario.launch(PlexMainActivity::class.java).use { scenario ->
                    waitFor("Launcher starts portrait") {
                        var ready = false
                        scenario.onActivity { ready = it.window.decorView.hasWindowFocus() && it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT }
                        ready
                    }
                    scenario.onActivity { activity ->
                        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
                        ViewModelProvider(activity)[PlexBrowseModel::class.java].connect(fixture.origin, "synthetic-orientation-token")
                    }
                    waitFor("Synthetic Plex session opens") {
                        var ready = false
                        scenario.onActivity { val model = ViewModelProvider(it)[PlexBrowseModel::class.java]; ready = model.page is PlexPage.Home && !model.busy }
                        ready
                    }
                    val item = MediaItem(1, 1, "Synthetic orientation fixture", "movie", durationMs = 6_000, viewItemId = 1, playbackPartId = 1)
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java].openItem(item) }
                    waitFor("Synthetic movie detail is playable") {
                        var ready = false
                        scenario.onActivity { val model = ViewModelProvider(it)[PlexBrowseModel::class.java]; ready = (model.page as? PlexPage.Detail)?.item?.id == 1 && !model.busy }
                        ready
                    }
                    scenario.onActivity { activity ->
                        PlexMainActivity::class.java.getDeclaredMethod("play", MediaItem::class.java, Boolean::class.javaPrimitiveType)
                            .apply { isAccessible = true }.invoke(activity, item, true)
                    }
                    waitFor("The actual launcher opens a decoding Native player") {
                        var ready = false
                        instrumentation.runOnMainSync {
                            native.get()?.let { activity ->
                                val active = activity.findViewById<PlayerView>(R.id.media_player_view)?.player
                                active?.volume = 0f
                                ready = active?.playbackState == Player.STATE_READY && active.videoSize.width > 0 &&
                                    activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                                if (ready) active!!.pause()
                            }
                        }
                        ready
                    }
                    assertTrue(instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90))
                    instrumentation.runOnMainSync {
                        returnArmed.set(true)
                        requireNotNull(native.get()).onBackPressedDispatcher.onBackPressed()
                    }
                    waitFor("Actual Plex launcher draws its first return frame") { returnedFrame.get() != null }
                    val frame = requireNotNull(returnedFrame.get())
                    assertEquals(Surface.ROTATION_0, frame.first)
                    assertEquals(Configuration.ORIENTATION_PORTRAIT, frame.second)
                    assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, frame.third)
                    // Keep the simulated phone sideways past the former two-second release.
                    assertTrue(instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90))
                    Thread.sleep(2_600)
                    scenario.onActivity {
                        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, it.requestedOrientation)
                        assertEquals(Configuration.ORIENTATION_PORTRAIT, it.resources.configuration.orientation)
                    }
                    scenario.recreate()
                    scenario.onActivity {
                        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, it.requestedOrientation)
                        assertEquals(Configuration.ORIENTATION_PORTRAIT, it.resources.configuration.orientation)
                    }
                }
            } finally {
                monitor.removeLifecycleCallback(callback)
                instrumentation.runOnMainSync { native.get()?.let { if (!it.isFinishing && !it.isDestroyed) it.finish() } }
                sessions.clear(fixture.origin)
                encrypted.edit().apply { if (previousServer == null) remove("last_server") else putString("last_server", previousServer) }.commit()
                preferences.edit().clear().apply {
                    for ((key, value) in saved) when (value) {
                        is Boolean -> putBoolean(key, value)
                        is Int -> putInt(key, value)
                        is Long -> putLong(key, value)
                        is Float -> putFloat(key, value)
                        is String -> putString(key, value)
                        is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
                    }
                }.commit()
                assertTrue(instrumentation.uiAutomation.setRotation(originalRotation))
                if (originalAuto != 0) assertTrue(instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE))
                assertEquals(originalAuto, Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1))
                assertEquals(originalRotation, Settings.System.getInt(resolver, Settings.System.USER_ROTATION, Surface.ROTATION_0))
            }
        }
    }

    private fun waitFor(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        fail(message)
    }
}
