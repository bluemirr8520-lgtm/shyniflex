package io.mirr.shynigsy

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.NativePlayerActivity
import io.mirr.shynigsy.player.mpv.MpvPlayer
import `is`.xyz.mpv.MPVLib
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class MpvHdrHostFitPlaybackTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun wideHdrFitsActualPlayerAndRestoresHdrOutputAfterZoom() {
        val context = instrumentation.targetContext
        assumeTrue(context.packageName.endsWith(".spoilerqa"))
        val bytes = instrumentation.context.assets.open("media3/hdr-reference-wide-640x268.mkv").use { it.readBytes() }
        val prefs = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val keys = listOf("playback_engine", "resize_mode", "resize_scale", "playback_speed", "picture_settings_v1")
        val original = keys.associateWith { prefs.all[it] }
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val oldServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        NativeLocalSubtitlePlaybackTest.Fixture(bytes).use { fixture ->
            try {
                prefs.edit().putString("playback_engine", "mpv").putFloat("playback_speed", 1f)
                    .putInt("resize_mode", AspectRatioFrameLayout.RESIZE_MODE_FIT).putFloat("resize_scale", 1f)
                    .remove("picture_settings_v1").commit()
                sessions.save(fixture.origin, "synthetic-hdr-fit", "fixture")
                val item = MediaItem(11, 5, "Synthetic scope chart", "movie", durationMs = 10_000,
                    viewItemId = 17, playbackPartId = 77)
                val spec = PlaybackSpec(item.title, "${fixture.origin}/stream/77?ticket=synthetic", itemId = 11,
                    libraryId = 5, partId = 77, viewItemId = 17, durationMs = 10_000, sourceItem = item,
                    subtitlesPending = false, sessionId = "synthetic-fit-session", progressToken = "synthetic-fit-progress")
                val intent = Intent(context, NativePlayerActivity::class.java)
                    .putExtra("server", fixture.origin).putExtra("spec", spec.toJson())
                ActivityScenario.launch<NativePlayerActivity>(intent).use { scenario ->
                    scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                    val initial = awaitOutput(scenario, fit = true)
                    assertLetterboxPixels(initial)
                    scenario.onActivity { initial.player.pause() }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertFalse(initial.player.playWhenReady)
                        assertEquals(initial.boost, initial.player.activeHdrMidtones)
                        val view = it.findViewById<View>(R.id.player_resize)
                        initial.player.seekTo(500)
                        initial.player.play()
                        view.performClick() // 화면 맞춤 → 화면 채움
                    }
                    val zoomed = awaitOutput(scenario, fit = false, requiresBoost = initial.boost)
                    assertSame(initial.player, zoomed.player)
                    scenario.onActivity {
                        zoomed.player.seekTo(500)
                        // Advance the same control through fill and all three zoom levels back to fit.
                        repeat(5) { _ -> it.findViewById<View>(R.id.player_resize).performClick() }
                    }
                    val restored = awaitOutput(scenario, fit = true, requiresBoost = initial.boost)
                    assertSame(initial.player, restored.player)
                    assertEquals(initial.surface, restored.surface)
                    assertLetterboxPixels(restored)
                    fixture.assertHealthy()
                }
            } finally {
                sessions.clear(fixture.origin)
                encrypted.edit().putString("last_server", oldServer).commit()
                prefs.edit().apply {
                    original.forEach { (key, value) -> when (value) {
                        is String -> putString(key, value)
                        is Float -> putFloat(key, value)
                        is Int -> putInt(key, value)
                        null -> remove(key)
                        else -> error("Unexpected test preference type")
                    } }
                }.commit()
            }
        }
    }

    private data class Output(val player: MpvPlayer, val host: Rect, val surface: Rect, val boost: Boolean)

    private fun rect(view: View): Rect {
        val xy = IntArray(2)
        view.getLocationOnScreen(xy)
        return Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
    }

    private fun awaitOutput(scenario: ActivityScenario<NativePlayerActivity>, fit: Boolean,
        requiresBoost: Boolean = false): Output {
        val deadline = SystemClock.elapsedRealtime() + 7_500
        var last = "waiting for player"
        var firstMatchedPosition = -1.0
        while (SystemClock.elapsedRealtime() < deadline) {
            var result: Output? = null
            scenario.onActivity { activity ->
                val view = NativePlayerActivity::class.java.getDeclaredField("playerView").apply { isAccessible = true }
                    .get(activity) as PlayerView
                val mpv = view.player as? MpvPlayer ?: return@onActivity
                val surface = view.videoSurfaceView ?: return@onActivity
                view.hideController()
                val host = rect(view)
                val video = rect(surface)
                val vo = MPVLib.getPropertyString("current-vo")
                val hw = MPVLib.getPropertyString("hwdec-current")
                last = "host=$host surface=$video vo=$vo decoder=$hw fit=${mpv.wantsDirectHostFit} resize=${view.resizeMode}"
                if (!activity.hasWindowFocus() || !surface.isShown || !mpv.playWhenReady || mpv.currentPosition < 100 ||
                    MPVLib.getPropertyBoolean("vo-configured") != true || host.width() <= 0 || host.height() <= 0) return@onActivity
                val boost = mpv.activeHdrMidtones && MPVLib.getPropertyString("target-trc") == "pq" &&
                    MPVLib.getPropertyString("android-surface-colorspace") == "bt2020-pq"
                val valid = if (vo == "mediacodec_embed") {
                    fit && !requiresBoost && !mpv.activeHdrMidtones && mpv.wantsDirectHostFit &&
                        view.resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIT &&
                        hw == "mediacodec" &&
                        abs(video.width().toDouble() / video.height() - 640.0 / 268) < 0.024 &&
                        abs(video.width() - host.width()) <= 2 && video.height() < host.height() - 32 &&
                        abs(video.exactCenterX() - host.exactCenterX()) <= 1 && abs(video.exactCenterY() - host.exactCenterY()) <= 1
                } else !mpv.wantsDirectHostFit && vo == "gpu" && hw in setOf("mediacodec-copy", "mediacodec") &&
                    (!(fit || requiresBoost) || boost) && MPVLib.getPropertyBoolean("keepaspect") == true &&
                    MPVLib.getPropertyDouble("panscan") == (if (fit) 0.0 else 1.0) &&
                    view.resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FILL && video == host
                val position = MPVLib.getPropertyDouble("time-pos") ?: 0.0
                if (!valid || position < firstMatchedPosition) firstMatchedPosition = -1.0
                if (valid) {
                    if (firstMatchedPosition < 0) firstMatchedPosition = position
                    if (position - firstMatchedPosition >= 0.20) result = Output(mpv, host, video, boost)
                }
            }
            result?.let {
                android.util.Log.i("MpvFitQA", "fit=$fit $last")
                return it
            }
            SystemClock.sleep(60)
        }
        throw AssertionError("fit=$fit $last")
    }

    private fun assertLetterboxPixels(output: Output) {
        val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            // TakeScreenshot uses the display's logical orientation, like getLocationOnScreen.
            val host = output.host
            // With vo=gpu, mpv draws the letterbox inside a full-size SurfaceView.
            val video = if (output.boost) Rect(host).apply {
                inset(0, (height() - width() * 268 / 640) / 2)
            } else output.surface
            assertTrue("Host bounds outside the screenshot", Rect(0, 0, screenshot.width, screenshot.height).contains(host))
            fun brightness(x: Int, y: Int): Int = screenshot.getPixel(x, y).let {
                maxOf(Color.red(it), Color.green(it), Color.blue(it))
            }
            val xs = (0 until 8).map { video.left + (2 * it + 1) * video.width() / 16 }
            assertTrue("Letterbox did not render black", xs.count { brightness(it, (host.top + video.top) / 2) < 12 } >= 6)
            assertTrue("The fitted chart is black", xs.count { brightness(it, video.centerY()) > 35 } >= 3)
        } finally { screenshot.recycle() }
    }
}
