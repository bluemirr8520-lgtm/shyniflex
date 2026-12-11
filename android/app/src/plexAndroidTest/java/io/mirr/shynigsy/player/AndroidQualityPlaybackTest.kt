package io.mirr.shynigsy.player

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.mpv.MpvPlayer
import `is`.xyz.mpv.MPVLib
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real playback and shader compilation using only a local synthetic clip in the isolated QA app. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 26)
class AndroidQualityPlaybackTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun mpvQualityModesRenderAndKeepPausedPlayback() = checkModes("mpv")
    @Test fun exoQualityModesRenderAndKeepPausedPlayback() = checkModes("exo")

    private fun checkModes(engine: String) {
        val context = instrumentation.targetContext
        assertTrue("Run synthetic playback only in the isolated QA app", context.packageName.endsWith(".spoilerqa"))
        assertFalse("Unlock the device before checking video output",
            (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        val preferences = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val keys = setOf("playback_engine", "playback_speed", "picture_settings_v1", "picture_selected_preset_v1",
            "picture_plezy_default_migrated_v1", "resize_mode", "resize_scale", "subtitle_vertical",
            "audio_passthrough", "continuous_playback", "color_consistency_v1")
        val previous = keys.associateWith { preferences.all[it] }
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val server = "https://android-quality-test.invalid"
        val previousSession = encrypted.getString(server, null)
        val previousServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        val clip = File.createTempFile("android-quality-", ".mp4", context.cacheDir)
        val initial = PictureSettings(brightness = 6, contrast = 4, saturation = -5,
            libraryShaderId = "plezy/quality_detail")
        try {
            instrumentation.context.assets.open("media3/gesture-av.mp4").use { source ->
                clip.outputStream().use { target -> source.copyTo(target) }
            }
            preferences.edit().putString("playback_engine", engine).putFloat("playback_speed", 1f)
                .putString("picture_settings_v1", encodePictureSettings(initial)).remove("picture_selected_preset_v1")
                .putBoolean("picture_plezy_default_migrated_v1", true).putInt("resize_mode", 0).putFloat("resize_scale", 1f)
                .putBoolean("subtitle_vertical", false).putBoolean("audio_passthrough", false)
                .putBoolean("continuous_playback", false).remove("color_consistency_v1").commit()
            sessions.save(server, "synthetic-quality-token", "합성 화질 검사")
            val spec = PlaybackSpec("합성 화질 검사", Uri.fromFile(clip).toString(),
                itemId = 1, libraryId = 1, partId = 1, viewItemId = 1, resumeMs = 1_000, durationMs = 6_000)
            val intent = Intent(context, NativePlayerActivity::class.java)
                .putExtra("server", server).putExtra("spec", spec.toJson())
            ActivityScenario.launchActivityForResult<NativePlayerActivity>(intent).use { scenario ->
                await(scenario, "The selected engine must decode a video frame") { activity ->
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val active = field<Player?>(activity, "player")
                    active?.volume = 0f
                    val ready = active != null && (if (engine == "mpv") active is MpvPlayer else active is ExoPlayer) &&
                        active.playbackState == Player.STATE_READY && field<Boolean>(activity, "playbackFirstFrameReported") &&
                        (engine == "mpv" || field<Boolean>(activity, "exoValidated"))
                    if (ready) active!!.pause()
                    ready
                }
                lateinit var originalPlayer: Player
                var originalPosition = 0L
                scenario.onActivity { activity ->
                    originalPlayer = field(activity, "player")
                    originalPosition = originalPlayer.currentPosition
                }
                assertVisibleFrame(scenario)
                for (id in listOf("plezy/quality_upscale", "plezy/quality_detail", "plezy/quality_deband")) {
                    scenario.onActivity { activity ->
                        invoke(activity, "showPictureSettings")
                        val dialog = field<PictureSettingsDialog>(activity, "pictureDialog").dialog
                        assertTrue(dialog.window!!.decorView.findViewWithTag<View>("picture-library").performClick())
                        assertTrue(dialog.window!!.decorView.findViewWithTag<View>(id).performClick())
                        invoke(activity, "dismissPictureSettings")
                    }
                    val expected = initial.copy(libraryShaderId = id)
                    await(scenario, "$engine must install $id without replacing the player") { activity ->
                        val active = field<Player?>(activity, "player")
                        assertSame("Changing a quality mode must keep the existing decoder/player", originalPlayer, active)
                        assertFalse("Changing quality must retain pause", originalPlayer.playWhenReady)
                        assertTrue("Changing quality must retain position", abs(originalPlayer.currentPosition - originalPosition) < 500)
                        if (field<PictureSettings>(activity, "pictureSettings") != expected) return@await false
                        if (engine == "mpv") {
                            val shader = androidQualityMpvShader(requireNotNull(androidQualityMode(id)))
                            MPVLib.getPropertyString("glsl-shaders").orEmpty().split(':').any { path ->
                                File(path).takeIf { it.isFile }?.readText()?.replace("\r\n", "\n") == shader
                            }
                        } else {
                            field<ExoAndroidQualityEffect?>(activity, "exoQualityEffect")?.mode == androidQualityMode(id)
                        }
                    }
                    // Force newly decoded frames through the selected program. A cached paused
                    // frame alone cannot prove that MPV parsed and compiled its new GLSL passes.
                    scenario.onActivity { originalPlayer.play() }
                    await(scenario, "$engine must render new frames with $id") { activity ->
                        assertSame(originalPlayer, field<Player?>(activity, "player"))
                        val progressed = originalPlayer.playbackState == Player.STATE_READY &&
                            originalPlayer.currentPosition > originalPosition + 80
                        if (progressed) {
                            originalPlayer.pause()
                            originalPosition = originalPlayer.currentPosition
                        }
                        progressed
                    }
                    assertVisibleFrame(scenario)
                    scenario.onActivity { activity ->
                        assertSame(originalPlayer, field<Player>(activity, "player"))
                        assertNull("A compiled effect must not report a playback error", originalPlayer.playerError)
                        assertFalse(originalPlayer.playWhenReady)
                        assertTrue(abs(originalPlayer.currentPosition - originalPosition) < 500)
                        assertEquals(expected, field<PictureSettings>(activity, "pictureSettings"))
                        if (engine == "mpv") {
                            assertEquals(6.0, requireNotNull(MPVLib.getPropertyDouble("brightness")), .01)
                            assertEquals(4.0, requireNotNull(MPVLib.getPropertyDouble("contrast")), .01)
                            assertEquals(-5.0, requireNotNull(MPVLib.getPropertyDouble("saturation")), .01)
                        } else {
                            assertArrayEquals(exoPictureColorMatrix(expected),
                                field<ExoPictureEffect>(activity, "exoPictureEffect").getMatrix(0, false), 0f)
                        }
                    }
                    assertEquals(id, decodePictureSettings(preferences.getString("picture_settings_v1", null)).libraryShaderId)
                    assertEquals(engine, preferences.getString("playback_engine", null))
                }
            }
        } finally {
            sessions.clear(server)
            encrypted.edit().apply {
                if (previousSession == null) remove(server) else putString(server, previousSession)
                if (previousServer == null) remove("last_server") else putString("last_server", previousServer)
            }.commit()
            preferences.edit().apply {
                for ((key, value) in previous) when (value) {
                    null -> remove(key)
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is Long -> putLong(key, value)
                    is Float -> putFloat(key, value)
                    is String -> putString(key, value)
                }
            }.commit()
            clip.delete()
        }
    }

    private fun await(scenario: ActivityScenario<NativePlayerActivity>, reason: String,
        predicate: (NativePlayerActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            scenario.onActivity { activity ->
                val active = field<Player?>(activity, "player")
                assertNull("$reason; error code=${active?.playerError?.errorCode}", active?.playerError)
                ready = predicate(activity)
            }
            if (ready) return
            Thread.sleep(40)
        }
        fail(reason)
    }

    /** Capture only the video Surface, so a visible control overlay cannot hide black output. */
    private fun assertVisibleFrame(scenario: ActivityScenario<NativePlayerActivity>) {
        val bitmap = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
        try {
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (SystemClock.elapsedRealtime() < deadline) {
                val completed = CountDownLatch(1)
                val result = AtomicInteger(-1)
                scenario.onActivity { activity ->
                    val surface = field<PlayerView>(activity, "playerView").videoSurfaceView as SurfaceView
                    if (surface.holder.surface.isValid) {
                        PixelCopy.request(surface, bitmap, { status -> result.set(status); completed.countDown() },
                            Handler(Looper.getMainLooper()))
                    } else completed.countDown()
                }
                assertTrue("Video capture must complete", completed.await(3, TimeUnit.SECONDS))
                if (result.get() == PixelCopy.SUCCESS) {
                    var visible = 0
                    for (y in 9 until 81 step 6) for (x in 16 until 144 step 8) {
                        val color = bitmap.getPixel(x, y)
                        if (maxOf(Color.red(color), Color.green(color), Color.blue(color)) > 24) visible++
                    }
                    if (visible > 15) return
                }
                Thread.sleep(50)
            }
            fail("The selected quality shader must produce visible video pixels")
        } finally { bitmap.recycle() }
    }

    private fun invoke(activity: NativePlayerActivity, method: String) =
        NativePlayerActivity::class.java.getDeclaredMethod(method).apply { isAccessible = true }.invoke(activity)

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NativePlayerActivity, name: String): T =
        NativePlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
}
