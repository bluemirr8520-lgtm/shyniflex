package io.mirr.shynigsy

import android.app.Activity
import android.app.KeyguardManager
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.SystemClock
import android.os.Bundle
import android.provider.Settings
import android.view.Surface
import android.view.OrientationEventListener
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.NativePlayerActivity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** A real sensor-landscape player returns to an isolated list host; no real account or media is used. */
@RunWith(AndroidJUnit4::class)
class PlaybackReturnOrientationTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun phoneEofHoldsPortraitPastTheOldDeadline() =
        verifyNaturalCompletion(Surface.ROTATION_0, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, phone = true)

    @Test fun phoneBackFromALandscapeListKeepsPortraitAcrossRecreation() =
        verifyNaturalCompletion(Surface.ROTATION_90, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            manualBack = true, phone = true)

    @Test fun completedVideoRestoresThePortraitListBeforeItsFirstVisibleFrame() =
        verifyNaturalCompletion(Surface.ROTATION_0, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)

    @Test fun completedVideoRestoresTheLandscapeListBeforeItsFirstVisibleFrame() =
        verifyNaturalCompletion(Surface.ROTATION_90, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)

    @Test fun completedVideoRestoresTheReverseLandscapeListBeforeItsFirstVisibleFrame() =
        verifyNaturalCompletion(Surface.ROTATION_270, ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE)

    @Test fun manualBackRestoresThePortraitListAndEventuallyRearmsRotation() =
        verifyNaturalCompletion(Surface.ROTATION_0, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, manualBack = true)

    @Test fun unknownSensorPoseStillRestoresTheOriginalPolicyAndLaterRotation() = withFixture(Surface.ROTATION_0) { _, scenario ->
        scenario.onActivity { host ->
            host.beginPendingPlayback()
            host.restoreFromSimulatedReturn()
            replacePhysicalPoseWith(host, OrientationEventListener.ORIENTATION_UNKNOWN)
        }
        assertEquals(Surface.ROTATION_0, awaitReturnFrame().displayRotation)
        awaitOriginalPolicy(scenario, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
        assertTrue(instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90))
        awaitDisplayRotation(scenario, Surface.ROTATION_90)
    }

    @Test fun aDifferentSensorPoseRestoresAnExplicitFixedPolicyExactly() = withFixture(Surface.ROTATION_270) { _, scenario ->
        scenario.onActivity { host ->
            host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            host.beginPendingPlayback()
            host.restoreFromSimulatedReturn()
            replacePhysicalPoseWith(host, 0)
        }
        assertEquals(Surface.ROTATION_270, awaitReturnFrame().displayRotation)
        awaitOriginalPolicy(scenario, ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE)
        scenario.onActivity { assertNull("The temporary hold must end even for an originally fixed policy", orientationState(it)) }
    }

    @Test fun startingAnotherVideoCancelsThePreviousReturnDeadline() = withFixture(Surface.ROTATION_0) { _, scenario ->
        scenario.onActivity { host ->
            host.beginPendingPlayback()
            host.restoreFromSimulatedReturn()
            replacePhysicalPoseWith(host, OrientationEventListener.ORIENTATION_UNKNOWN)
        }
        awaitReturnFrame()
        Thread.sleep(1_000)
        scenario.onActivity { it.beginPendingPlayback() }
        Thread.sleep(1_300)
        scenario.onActivity { host ->
            assertTrue(requireNotNull(orientationState(host)).playbackPending)
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, host.requestedOrientation)
            PlaybackReturnOrientationProbe.firstVisibleReturn.set(null)
            host.restoreFromSimulatedReturn()
            replacePhysicalPoseWith(host, OrientationEventListener.ORIENTATION_UNKNOWN)
        }
        awaitReturnFrame()
        awaitOriginalPolicy(scenario, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
    }

    @Test fun aMissingResultAfterRecreationIsRecoveredOnlyWhenTheHostIsTheTaskTop() = withFixture(Surface.ROTATION_0) { _, scenario ->
        scenario.onActivity { host ->
            host.beginPendingPlayback()
            host.intent.putExtra("qa_reconcile_missing_result", true)
        }
        scenario.recreate()
        assertEquals(Surface.ROTATION_0, awaitReturnFrame().displayRotation)
        scenario.onActivity { host -> assertFalse(orientationState(host)?.playbackPending ?: false) }
        awaitOriginalPolicy(scenario, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
    }

    @Test fun aReturnedBackgroundSaveKeepsTheOriginalPolicyAndHasABoundedRestoredHold() = withFixture(Surface.ROTATION_270) { _, scenario ->
        var saved: Bundle? = null
        scenario.onActivity { host ->
            host.beginPendingPlayback()
            host.restoreFromSimulatedReturn()
            replacePhysicalPoseWith(host, OrientationEventListener.ORIENTATION_UNKNOWN)
            assertFalse(host.isChangingConfigurations)
            saved = host.savedOrientation()
            assertTrue("A save before the configuration flag changes must include the original policy",
                requireNotNull(saved).containsKey("playback_return_orientation"))
        }
        scenario.moveToState(Lifecycle.State.CREATED)
        PlaybackReturnOrientationProbe.firstVisibleReturn.set(null)
        val relaunch = Intent(instrumentation.targetContext, PlaybackReturnOrientationHostActivity::class.java)
            .putExtra("qa_saved_orientation", saved)
        ActivityScenario.launch<PlaybackReturnOrientationHostActivity>(relaunch).use { restored ->
            assertEquals(Surface.ROTATION_270, awaitReturnFrame().displayRotation)
            awaitOriginalPolicy(restored, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
        }
    }

    @Test fun aRecreatedListRetainsItsPendingPrePlaybackOrientation() = withFixture(Surface.ROTATION_0) { _, scenario ->
        scenario.onActivity { host ->
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.requestedOrientation)
            host.beginPendingPlayback()
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, host.requestedOrientation)
        }
        scenario.recreate()
        scenario.onActivity { host ->
            assertEquals("Recreation must retain the original list direction during playback",
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, host.requestedOrientation)
            assertEquals(Configuration.ORIENTATION_PORTRAIT, host.resources.configuration.orientation)
            host.restoreFromSimulatedReturn()
        }
        val frame = awaitReturnFrame()
        assertEquals(Configuration.ORIENTATION_PORTRAIT, frame.configuration)
        assertEquals(Surface.ROTATION_0, frame.displayRotation)
    }

    @Test fun aRecreatedReturnedListRetainsItsOriginalPolicyAndHeldDirection() = withFixture(Surface.ROTATION_270) { _, scenario ->
        var previous: PlaybackReturnOrientationHostActivity? = null
        val replacement = AtomicReference<PlaybackReturnOrientationHostActivity?>()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.RESUMED && activity is PlaybackReturnOrientationHostActivity &&
                previous != null && activity !== previous) replacement.set(activity)
        }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        monitor.addLifecycleCallback(callback)
        try {
            scenario.onActivity { host ->
                previous = host
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.requestedOrientation)
                host.beginPendingPlayback()
                host.restoreFromSimulatedReturn()
                val held = requireNotNull(orientationState(host))
                assertFalse(held.playbackPending)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, held.originalRequest)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, held.fixedRequest)
                // One main-thread action prevents physical-pose release from running between
                // the return and recreation request. Reverse landscape also differs from the
                // usual upright/flat phone pose used for these device tests.
                host.recreate()
            }
            waitUntil("The returned list must recreate and resume", 8_000) { replacement.get() != null }
            scenario.onActivity { host ->
                assertSame(replacement.get(), host)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, host.requestedOrientation)
                val restored = requireNotNull(orientationState(host)) { "A returned hold must survive recreation" }
                assertFalse(restored.playbackPending)
                assertEquals("The temporary fixed request must not replace the saved original policy",
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, restored.originalRequest)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, restored.fixedRequest)
                assertEquals(Surface.ROTATION_270, restored.displayRotation)
            }
        } finally { monitor.removeLifecycleCallback(callback) }
    }

    private fun orientationState(host: PlaybackReturnOrientationHostActivity): PlaybackReturnOrientationState? {
        val helper = PlaybackReturnOrientationHostActivity::class.java.getDeclaredMethod("getReturnOrientation")
            .apply { isAccessible = true }.invoke(host)
        return PlaybackReturnOrientation::class.java.getDeclaredField("state").apply { isAccessible = true }
            .get(helper) as? PlaybackReturnOrientationState
    }

    private fun verifyNaturalCompletion(rotation: Int, expectedRequest: Int, manualBack: Boolean = false,
        phone: Boolean = false) = withFixture(rotation, phone) { intent, scenario ->
        var listHost: PlaybackReturnOrientationHostActivity? = null
        val playerActivity = AtomicReference<NativePlayerActivity?>()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is NativePlayerActivity) {
                if (stage == Stage.RESUMED) playerActivity.set(activity)
                if (stage == Stage.DESTROYED) playerActivity.compareAndSet(activity, null)
            }
        }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        monitor.addLifecycleCallback(callback)
        try {
            scenario.onActivity { host ->
                listHost = host
                assertEquals("The normal list must start with its normal automatic policy",
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.requestedOrientation)
                host.launchPlayback(intent)
            }
            assertEquals("The parent must request its saved direction before starting the player",
                expectedRequest, PlaybackReturnOrientationProbe.beforeLaunch.get()!!.requested)
            var actualVideoObserved = false
            waitUntil("The real player must render the synthetic video in landscape", 12_000) {
                instrumentation.runOnMainSync {
                    val activity = playerActivity.get()
                    if (activity != null && !activity.isDestroyed && !activity.isFinishing) {
                        val active = NativePlayerActivity::class.java.getDeclaredField("player")
                            .apply { isAccessible = true }.get(activity) as? Player
                        active?.volume = 0f
                        val firstFrame = NativePlayerActivity::class.java.getDeclaredField("playbackFirstFrameReported")
                            .apply { isAccessible = true }.getBoolean(activity)
                        actualVideoObserved = active?.playbackState == Player.STATE_READY && firstFrame &&
                            active.videoSize.width > 0 && activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        // Keep the short clip ready until Back is dispatched; natural EOF
                        // cases continue playing and still exercise the actual completion path.
                        if (manualBack && actualVideoObserved) active?.pause()
                    }
                }
                actualVideoObserved
            }
            // The device's later rotation preference must not replace the saved list direction.
            // Sensor re-arming is separately unit-tested: this assertion captures the first visible
            // return frame, before the controller's stable physical-pose interval can expire.
            assertTrue(instrumentation.uiAutomation.setRotation(if (rotation == Surface.ROTATION_0)
                UiAutomation.ROTATION_FREEZE_90 else UiAutomation.ROTATION_FREEZE_0))
            instrumentation.runOnMainSync {
                assertFalse("A live player above the list must not be mistaken for a missing result",
                    requireNotNull(listHost).reconcileMissingResult())
                if (manualBack) requireNotNull(playerActivity.get()).onBackPressedDispatcher.onBackPressed()
            }
            val frame = awaitReturnFrame()
            assertEquals("Manual Back and normal EOF must keep their original result semantics",
                if (manualBack) Activity.RESULT_CANCELED else Activity.RESULT_OK,
                PlaybackReturnOrientationProbe.resultCode.get())
            if (phone) {
                assertEquals(Configuration.ORIENTATION_PORTRAIT, frame.configuration)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, frame.requested)
                assertTrue(instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90))
                if (manualBack) scenario.recreate()
                Thread.sleep(2_600)
                scenario.onActivity {
                    assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, it.requestedOrientation)
                    assertEquals(Configuration.ORIENTATION_PORTRAIT, it.resources.configuration.orientation)
                }
                return@withFixture
            }
            assertEquals("The first visible list frame must use its pre-playback direction", rotation, frame.displayRotation)
            assertEquals(if (rotation == Surface.ROTATION_0) Configuration.ORIENTATION_PORTRAIT
                else Configuration.ORIENTATION_LANDSCAPE, frame.configuration)
            waitUntil("The list host must remain resumed after playback", 5_000) { scenario.state == Lifecycle.State.RESUMED }
            awaitOriginalPolicy(scenario, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
            // The platform may restore its pre-player user rotation during the Activity
            // handoff. Verify a new rotation request after our temporary policy has ended.
            val laterRotation = if (rotation == Surface.ROTATION_0) Surface.ROTATION_90 else Surface.ROTATION_0
            assertTrue(instrumentation.uiAutomation.setRotation(laterRotation))
            awaitDisplayRotation(scenario, laterRotation)
        } finally {
            monitor.removeLifecycleCallback(callback)
            instrumentation.runOnMainSync { playerActivity.get()?.let { if (!it.isFinishing && !it.isDestroyed) it.finish() } }
        }
    }

    private fun replacePhysicalPoseWith(host: PlaybackReturnOrientationHostActivity, degrees: Int) {
        val helper = PlaybackReturnOrientationHostActivity::class.java.getDeclaredMethod("getReturnOrientation")
            .apply { isAccessible = true }.invoke(host)
        val sensor = PlaybackReturnOrientation::class.java.getDeclaredMethod("getSensor")
            .apply { isAccessible = true }.invoke(helper) as OrientationEventListener
        sensor.disable()
        sensor.onOrientationChanged(degrees)
    }

    private fun awaitOriginalPolicy(scenario: ActivityScenario<PlaybackReturnOrientationHostActivity>, expected: Int) {
        waitUntil("The return hold must restore the exact original policy within its bounded grace period", 5_000) {
            var released = false
            scenario.onActivity { released = orientationState(it) == null && it.requestedOrientation == expected }
            released
        }
    }

    private fun awaitDisplayRotation(scenario: ActivityScenario<PlaybackReturnOrientationHostActivity>, expected: Int) {
        waitUntil("The restored policy must allow later list rotation", 5_000) {
            var rotated = false
            scenario.onActivity { rotated = displayRotation(it) == expected }
            rotated
        }
    }

    private fun awaitReturnFrame(): PlaybackReturnOrientationFrame {
        waitUntil("The restored list must draw after playback returns", 20_000) {
            PlaybackReturnOrientationProbe.firstVisibleReturn.get() != null
        }
        return requireNotNull(PlaybackReturnOrientationProbe.firstVisibleReturn.get())
    }

    private fun withFixture(rotation: Int, phone: Boolean = false, block: (Intent, ActivityScenario<PlaybackReturnOrientationHostActivity>) -> Unit) {
        val context = instrumentation.targetContext
        assertTrue("Only the isolated QA app may run orientation fixtures", context.packageName.endsWith(".spoilerqa"))
        assertFalse("Unlock the phone before validating visible orientation", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assumeTrue("Physical orientation restoration needs an accelerometer",
            (context.getSystemService(Context.SENSOR_SERVICE) as SensorManager).getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null)
        val resolver = context.contentResolver
        val originalAutoRotation = Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1)
        val originalUserRotation = Settings.System.getInt(resolver, Settings.System.USER_ROTATION, Surface.ROTATION_0)
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val keys = setOf("playback_speed", "playback_engine", "picture_settings_v1", "continuous_playback", "picture_smooth_playback_migrated_v1")
        val oldSettings = keys.associateWith { settings.all[it] }
        val records = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val fixture = if (context.packageName.contains(".plex.")) OrientationPlaybackFixture(
            instrumentation.context.assets.open("media3/gesture-av.mp4").use { it.readBytes() }) else null
        val server = fixture?.origin ?: SERVER
        val originalRecord = records.getString(server, null)
        val originalLastServer = records.getString("last_server", null)
        val sessions = SessionStore(context)
        val video = File(context.cacheDir, "orientation-return-synthetic.mp4")
        try {
            assertTrue(instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0))
            ActivityScenario.launch(PlaybackReturnOrientationHostActivity::class.java).use { natural ->
                waitUntil("The test device must settle in natural orientation", 5_000) {
                    var settled = false
                    natural.onActivity { settled = displayRotation(it) == Surface.ROTATION_0 }
                    settled
                }
                natural.onActivity { assumeTrue("These physical rotation cases target a natural-portrait phone",
                    it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) }
            }
            assertTrue(instrumentation.uiAutomation.setRotation(rotation))
            instrumentation.context.assets.open("media3/gesture-av.mp4").use { input -> video.outputStream().use { output -> input.copyTo(output) } }
            settings.edit().putFloat("playback_speed", 1f).putString("playback_engine", "mpv")
                .remove("picture_settings_v1").putBoolean("continuous_playback", false)
                .putBoolean("picture_smooth_playback_migrated_v1", true).commit()
            sessions.save(server, "synthetic-orientation-only", "화면 방향 검사")
            val item = MediaItem(1, 1, "화면 방향 합성 검사", "movie", durationMs = 6_000, viewItemId = 1, playbackPartId = 1)
            val spec = PlaybackSpec(title = item.title,
                url = fixture?.let { "${it.origin}/library/parts/1/fixture.mp4" } ?: Uri.fromFile(video).toString(),
                itemId = 1, libraryId = 1, partId = 1, viewItemId = 1, durationMs = 6_000,
                decision = "direct_play", sourceItem = item, sourceContainer = "mp4", sourceVideoCodec = "h264",
                sessionId = "synthetic-orientation-session", subtitlesPending = false)
            val playerIntent = Intent(context, NativePlayerActivity::class.java).putExtra("server", server).putExtra("spec", spec.toJson())
            PlaybackReturnOrientationProbe.reset()
            val hostIntent = Intent(context, PlaybackReturnOrientationHostActivity::class.java)
                .putExtra("qa_phone_policy", phone)
            ActivityScenario.launch<PlaybackReturnOrientationHostActivity>(hostIntent).use { scenario ->
                waitUntil("The list must settle into its chosen direction before playback", 5_000) {
                    var settled = false
                    scenario.onActivity { settled = displayRotation(it) == rotation && it.window.decorView.hasWindowFocus() }
                    settled
                }
                block(playerIntent, scenario)
            }
        } finally {
            fixture?.close()
            sessions.clear(server)
            records.edit().apply {
                if (originalRecord == null) remove(server) else putString(server, originalRecord)
                if (originalLastServer == null) remove("last_server") else putString("last_server", originalLastServer)
            }.commit()
            restore(settings, oldSettings)
            video.delete()
            // Freeze restores the saved USER_ROTATION too; unfreezing alone would lose a user's
            // rotation lock. Restore both settings through the same supported automation API.
            assertTrue(instrumentation.uiAutomation.setRotation(originalUserRotation))
            if (originalAutoRotation != 0) assertTrue(instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE))
            assertEquals(originalAutoRotation, Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1))
            assertEquals(originalUserRotation, Settings.System.getInt(resolver, Settings.System.USER_ROTATION, Surface.ROTATION_0))
            PlaybackReturnOrientationProbe.reset()
        }
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(activity: Activity) = activity.windowManager.defaultDisplay.rotation

    private fun restore(preferences: SharedPreferences, values: Map<String, Any?>) {
        preferences.edit().apply {
            for ((key, value) in values) when (value) {
                null -> remove(key)
                is Boolean -> putBoolean(key, value)
                is Float -> putFloat(key, value)
                is String -> putString(key, value)
            }
        }.commit()
    }

    private fun waitUntil(message: String, timeout: Long, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        fail(message)
    }

    private companion object { const val SERVER = "https://orientation-return-test.invalid" }
}
