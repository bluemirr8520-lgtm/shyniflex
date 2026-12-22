package io.mirr.shynigsy.player

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.OrientationPlaybackFixture
import io.mirr.shynigsy.R
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.isTelevision
import io.mirr.shynigsy.player.mpv.MpvPlayer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** A real PiP round trip on unlocked mobile QA builds, using only synthetic local media. */
@RunWith(AndroidJUnit4::class)
class PictureInPicturePlaybackTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun exoKeepsPlayingInTheSmallWindowAndAfterExpansion() = roundTrip("exo")
    @Test fun mpvKeepsPlayingInTheSmallWindowAndAfterExpansion() = roundTrip("mpv")

    @Suppress("DEPRECATION")
    private fun roundTrip(engine: String) {
        val context = instrumentation.targetContext
        assumeTrue("Only run against the isolated QA app", context.packageName.endsWith(".spoilerqa"))
        assumeTrue(!context.isTelevision() && context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
        assumeTrue(!context.getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked)
        val mode = context.getSystemService(AppOpsManager::class.java)!!.checkOpNoThrow(
            AppOpsManager.OPSTR_PICTURE_IN_PICTURE, Process.myUid(), context.packageName)
        assumeTrue("PiP permission is disabled", mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT)

        val clip = instrumentation.context.assets.open("media3/picture-perf-1080-h264.mp4").use { it.readBytes() }
        OrientationPlaybackFixture(clip).use { fixture ->
            val server = fixture.origin
            val sessions = SessionStore(context)
            val records = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
            val previousServer = records.getString("last_server", null)
            assumeTrue(!records.contains(server))
            val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
            val previousEngine = settings.getString("playback_engine", null)
            val previousSpeed = settings.all["playback_speed"] as? Float
            val file = File.createTempFile("pip-fixture-", ".mp4", context.cacheDir)
            try {
                val url = if (context.packageName.contains(".plex.")) "$server/library/parts/1/fixture.mp4"
                    else Uri.fromFile(file.apply { writeBytes(clip) }).toString()
                settings.edit().putString("playback_engine", engine).putFloat("playback_speed", 1f).commit()
                sessions.save(server, "synthetic-pip-token", "작은 창 검사")
                val item = MediaItem(1, 1, "작은 창 검사", "movie", durationMs = 12_000, viewItemId = 1, playbackPartId = 1)
                val spec = PlaybackSpec(item.title, url, itemId = 1, libraryId = 1, partId = 1,
                    viewItemId = 1, durationMs = 12_000, decision = "direct_play", sourceItem = item,
                    sourceContainer = "mp4", sourceVideoCodec = "h264", sessionId = "synthetic-pip", subtitlesPending = false)
                val intent = Intent(context, NativePlayerActivity::class.java)
                    .putExtra("server", server).putExtra("spec", spec.toJson())
                ActivityScenario.launch<NativePlayerActivity>(intent).use { scenario -> verify(scenario, engine) }
            } finally {
                file.delete()
                sessions.clear(server)
                records.edit().putString("last_server", previousServer).commit()
                settings.edit().putString("playback_engine", previousEngine).apply {
                    if (previousSpeed == null) remove("playback_speed") else putFloat("playback_speed", previousSpeed)
                }.commit()
            }
        }
    }

    private fun verify(scenario: ActivityScenario<NativePlayerActivity>, engine: String) {
        lateinit var initial: Player
        await(scenario, "No video frame from $engine") { activity, video ->
            val active = video.player ?: return@await false
            active.volume = 0f
            if (!activity.hasWindowFocus() || !active.isPlaying || active.currentPosition < 300L) return@await false
            val frameReported = NativePlayerActivity::class.java.getDeclaredField("playbackFirstFrameReported")
                .apply { isAccessible = true }.getBoolean(activity)
            if (!frameReported) return@await false
            assertTrue(if (engine == "exo") active is ExoPlayer else active is MpvPlayer)
            initial = active
            video.showController()
            true
        }
        await(scenario, "The PiP button never became available") { activity, _ ->
            val button = activity.findViewById<View>(R.id.player_pip)
            if (!button.isShown || !button.isEnabled || button.width == 0 || button.height == 0) return@await false
            // The bottom controls scroll horizontally on narrow windows.
            button.requestRectangleOnScreen(Rect(0, 0, button.width, button.height), true)
            val visible = Rect()
            if (!button.getLocalVisibleRect(visible) || !visible.contains(button.width / 2, button.height / 2))
                return@await false
            // A direct performClick would miss a gesture overlay intercepting taps.
            val point = IntArray(2)
            button.getLocationInWindow(point)
            val start = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                    point[0] + button.width / 2f, point[1] + button.height / 2f, 0)
                try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            true
        }
        var enteredAt = -1L
        await(scenario, "Player stopped or controls remained visible in PiP") { activity, video ->
            if (!activity.isInPictureInPictureMode) return@await false
            assertSame(initial, video.player)
            if (enteredAt < 0L) enteredAt = initial.currentPosition
            initial.isPlaying && initial.currentPosition >= enteredAt + 800L &&
                !activity.findViewById<View>(R.id.player_pip).isShown && !video.isControllerFullyVisible
        }
        expandWindow()
        await(scenario, "Expanding did not restore the same running player") { activity, video ->
            if (activity.isInPictureInPictureMode || !activity.hasWindowFocus()) return@await false
            assertSame(initial, video.player)
            video.showController()
            initial.isPlaying && initial.currentPosition >= enteredAt + 1_100L &&
                activity.findViewById<View>(R.id.player_pip).isShown
        }
    }

    // Use the standard window action rather than screen coordinates or OEM menu text.
    private fun expandWindow() {
        val automation = instrumentation.uiAutomation
        val info = requireNotNull(automation.serviceInfo)
        val flags = info.flags
        try {
            info.flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            automation.serviceInfo = info
            val deadline = SystemClock.elapsedRealtime() + 2_000
            while (SystemClock.elapsedRealtime() < deadline) {
                val root = automation.windows.firstOrNull { it.isInPictureInPictureMode }?.root
                if (root != null && root.actionList.any { it.id == AccessibilityNodeInfo.ACTION_EXPAND }) {
                    assertTrue(root.performAction(AccessibilityNodeInfo.ACTION_EXPAND))
                    return
                }
                Thread.sleep(50)
            }
            assumeTrue("The device does not expose PiP expansion to accessibility", false)
        } finally {
            info.flags = flags
            automation.serviceInfo = info
        }
    }

    private fun await(scenario: ActivityScenario<NativePlayerActivity>, reason: String,
                      check: (NativePlayerActivity, PlayerView) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            scenario.onActivity { activity ->
                val video = activity.findViewById<PlayerView>(R.id.media_player_view)
                assertFalse("Synthetic player error", video.player?.playerError != null)
                ready = check(activity, video)
            }
            if (ready) return
            Thread.sleep(40)
        }
        throw AssertionError(reason)
    }
}
