package io.mirr.shynigsy

import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.NativePlayerActivity
import io.mirr.shynigsy.player.PlaybackEnginePreference
import io.mirr.shynigsy.player.mpv.MpvPlayer
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvEngineRecoveryMenuTest {
    @Test fun menuReplacesStalledPlayerAndRetriesFromError() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.isTelevision())
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val previous = settings.getString("playback_engine", null)
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val lastServer = encrypted.getString("last_server", null)
        val store = SessionStore(context)
        // Connections are accepted by the TCP backlog, but the server never returns media headers.
        ServerSocket(0, 32, InetAddress.getByName("127.0.0.1")).use { server ->
            val origin = "http://127.0.0.1:${server.localPort}"
            try {
                store.save(origin, "engine-menu-fixture", "fixture")
                settings.edit().putString("playback_engine", "exo").commit()
                val item = MediaItem(4, 1, "Engine menu fixture", "movie", durationMs = 60_000,
                    viewItemId = 2, playbackPartId = 3)
                val spec = PlaybackSpec(item.title, "$origin/stream/3", itemId = 4, libraryId = 1,
                    partId = 3, viewItemId = 2, durationMs = 60_000, sourceItem = item,
                    sessionId = "engine-menu-fixture", progressToken = "engine-menu-fixture")
                val intent = Intent(context, NativePlayerActivity::class.java)
                    .putExtra("server", origin).putExtra("spec", spec.toJson())
                ActivityScenario.launch<NativePlayerActivity>(intent).use { scenario ->
                    scenario.onActivity { activity ->
                        val original = field<Player>(activity, "player")
                        assertTrue(original is ExoPlayer)
                        assertFalse(field<Boolean>(activity, "prepared"))
                        val firstDialog = openMenu(activity)
                        assertSame(firstDialog, openMenu(activity))
                        choose(firstDialog, PlaybackEnginePreference.MPV)
                        val replacement = field<Player>(activity, "player")
                        assertTrue(replacement is MpvPlayer)
                        assertNotSame(original, replacement)
                        assertEquals("mpv", settings.getString("playback_engine", null))

                        // The player is still waiting for headers, with a playback error overlay.
                        field<View>(activity, "errorPanel").visibility = View.VISIBLE
                        choose(openMenu(activity), PlaybackEnginePreference.MPV)
                        assertTrue(field<Player>(activity, "player") is MpvPlayer)
                        assertNotSame(replacement, field<Player>(activity, "player"))
                    }
                }
            } finally {
                store.clear(origin)
                encrypted.edit().putString("last_server", lastServer).commit()
                settings.edit().putString("playback_engine", previous).commit()
            }
        }
    }

    private fun openMenu(activity: NativePlayerActivity): AlertDialog {
        assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)))
        assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU)))
        return field<AlertDialog>(activity, "engineChoiceDialog").also { assertTrue(it.isShowing) }
    }

    private fun choose(dialog: AlertDialog, engine: PlaybackEnginePreference) {
        val list = dialog.listView
        val index = PlaybackEnginePreference.entries.indexOf(engine)
        val row = list.adapter.getView(index, null, list)
        assertTrue(list.performItemClick(row, index, list.adapter.getItemId(index)))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NativePlayerActivity, name: String): T =
        NativePlayerActivity::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(activity) as T
}
