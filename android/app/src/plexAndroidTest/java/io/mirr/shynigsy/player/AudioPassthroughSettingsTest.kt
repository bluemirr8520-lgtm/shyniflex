package io.mirr.shynigsy.player

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.ListView
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.R
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.mpv.MpvPlayer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/** Tests the real settings menu with local synthetic media; receiver hardware is not required. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class AudioPassthroughSettingsTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun mpvPassthroughDefaultsOffPersistsAndKeepsTheSelectedEngine() = checkSettings("mpv")

    @Test fun exoPassthroughDefaultsOffPersistsAndKeepsTheSelectedEngine() = checkSettings("exo")

    private fun checkSettings(engine: String) {
        val context = instrumentation.targetContext
        assertTrue("Synthetic settings tests require the isolated QA application",
            context.packageName.endsWith(".spoilerqa"))
        assertFalse("Unlock the device before checking the player menu",
            (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val keys = setOf("audio_passthrough", "playback_engine", "playback_speed", "picture_settings_v1",
            "picture_selected_preset_v1", "resize_mode", "resize_scale", "subtitle_vertical")
        val previousSettings = keys.associateWith { settings.all[it] }
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val server = "https://audio-passthrough-test.invalid"
        val previousSession = encrypted.getString(server, null)
        val previousServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        val clip = File(context.cacheDir, "audio-passthrough-gesture-av.mp4")
        try {
            settings.edit().remove("audio_passthrough").putString("playback_engine", engine)
                .putFloat("playback_speed", 1f).putString("picture_settings_v1", encodePictureSettings(PictureSettings()))
                .remove("picture_selected_preset_v1").putInt("resize_mode", 0).putFloat("resize_scale", 1f)
                .putBoolean("subtitle_vertical", false).commit()
            instrumentation.context.assets.open("media3/gesture-av.mp4").use { source ->
                clip.outputStream().use { source.copyTo(it) }
            }
            sessions.save(server, "synthetic-audio-test-only", "합성 오디오 검사")
            val spec = PlaybackSpec("합성 오디오 설정 검사", Uri.fromFile(clip).toString(),
                itemId = 1, libraryId = 1, partId = 1, viewItemId = 1, resumeMs = 1_500, durationMs = 6_000)
            val intent = Intent(context, NativePlayerActivity::class.java)
                .putExtra("server", server).putExtra("spec", spec.toJson())

            ActivityScenario.launchActivityForResult<NativePlayerActivity>(intent).use { scenario ->
                awaitReady(scenario, engine, pause = true)
                assertFalse("A missing preference must keep encoded output disabled",
                    settings.getBoolean("audio_passthrough", false))
                openChoices(scenario, expectedChecked = 0)
                val beforePosition = position(scenario)
                choose(scenario, 1)
                awaitReady(scenario, engine, pause = false)
                assertTrue(settings.getBoolean("audio_passthrough", false))
                assertEquals(engine, settings.getString("playback_engine", null))
                assertTrue("Changing audio output must retain the paused position",
                    abs(position(scenario) - beforePosition) < 750)
            }

            ActivityScenario.launchActivityForResult<NativePlayerActivity>(intent).use { scenario ->
                awaitReady(scenario, engine, pause = true)
                openChoices(scenario, expectedChecked = 1)
                val beforePosition = position(scenario)
                choose(scenario, 0)
                awaitReady(scenario, engine, pause = false)
                assertFalse(settings.getBoolean("audio_passthrough", true))
                assertEquals(engine, settings.getString("playback_engine", null))
                assertTrue("Returning to decoded audio must retain the paused position",
                    abs(position(scenario) - beforePosition) < 750)
            }

            ActivityScenario.launchActivityForResult<NativePlayerActivity>(intent).use { scenario ->
                awaitReady(scenario, engine, pause = true)
                openChoices(scenario, expectedChecked = 0)
                // Reopening must display the saved choice without replacing the user's engine.
                choose(scenario, 0)
                assertEquals(engine, settings.getString("playback_engine", null))
            }
        } finally {
            sessions.clear(server)
            encrypted.edit().apply {
                if (previousSession == null) remove(server) else putString(server, previousSession)
                if (previousServer == null) remove("last_server") else putString("last_server", previousServer)
            }.commit()
            settings.edit().apply {
                for ((key, value) in previousSettings) when (value) {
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

    private fun openChoices(scenario: ActivityScenario<NativePlayerActivity>, expectedChecked: Int) {
        scenario.onActivity { activity ->
            assertTrue(activity.findViewById<View>(R.id.player_settings).performClick())
        }
        instrumentation.waitForIdleSync()
        scenario.onActivity {
            val row = WindowInspector.getGlobalWindowViews().asReversed().firstNotNullOfOrNull { root ->
                find(root) { view -> view.isClickable && view.contentDescription?.contains("패스스루") == true }
            }
            assertNotNull("The real player settings must expose audio passthrough", row)
            assertTrue(requireNotNull(row).performClick())
        }
        instrumentation.waitForIdleSync()
        scenario.onActivity {
            val choices = choices()
            assertEquals("The menu must expose off and on", 2, choices.count)
            assertEquals("The dialog must reflect the persisted output preference", expectedChecked, choices.checkedItemPosition)
        }
    }

    private fun choose(scenario: ActivityScenario<NativePlayerActivity>, index: Int) {
        scenario.onActivity {
            val list = choices()
            assertTrue(list.performItemClick(requireNotNull(list.getChildAt(index - list.firstVisiblePosition)),
                index, list.adapter.getItemId(index)))
        }
        instrumentation.waitForIdleSync()
    }

    private fun choices(): ListView {
        val root = requireNotNull(WindowInspector.getGlobalWindowViews().firstOrNull {
            it.tag == "audio-passthrough-choice" && it.isShown
        }) { "The production audio output dialog must be visible" }
        return requireNotNull(find(root) { it is ListView }) as ListView
    }

    private fun awaitReady(scenario: ActivityScenario<NativePlayerActivity>, engine: String, pause: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            scenario.onActivity { activity ->
                val active = player(activity) ?: return@onActivity
                active.playerError?.let { throw AssertionError("Synthetic audio settings playback failed: ${it.errorCodeName}") }
                if (active.playbackState == Player.STATE_READY) {
                    assertEquals("Audio output must preserve the chosen playback engine", engine == "exo", active is ExoPlayer)
                    assertEquals(engine == "mpv", active is MpvPlayer)
                    if (pause) active.pause()
                    active.volume = 0f
                    ready = !active.playWhenReady
                }
            }
            if (ready) return
            Thread.sleep(25)
        }
        fail("The selected engine must become ready and preserve paused playback after changing audio output")
    }

    private fun position(scenario: ActivityScenario<NativePlayerActivity>): Long {
        var result = 0L
        scenario.onActivity { result = requireNotNull(player(it)).currentPosition }
        return result
    }

    private fun player(activity: NativePlayerActivity): Player? = NativePlayerActivity::class.java
        .getDeclaredField("player").apply { isAccessible = true }.get(activity) as? Player

    private fun find(root: View, predicate: (View) -> Boolean): View? {
        if (predicate(root)) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) {
            find(root.getChildAt(index), predicate)?.let { return it }
        }
        return null
    }
}
