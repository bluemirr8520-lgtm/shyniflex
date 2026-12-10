package io.mirr.shynigsy.player

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.view.View
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.data.SubtitleTrack
import io.mirr.shynigsy.player.mpv.MpvPlayer
import io.mirr.shynigsy.player.subtitles.PlexSubtitleOverlayView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs

/** Real decoder lifecycle with generated media and a loopback-only synthetic account. */
@RunWith(AndroidJUnit4::class)
class SuspendPlaybackLifecycleTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val plex = false

    @Test fun healthyExoReopensAfterStopAtTheSamePosition() = checkStopResume("exo", paused = false)
    @Test fun healthyMpvReopensAfterStopAtTheSamePosition() = checkStopResume("mpv", paused = false)
    @Test fun pausedExoRemainsPausedAfterStopAndResume() = checkStopResume("exo", paused = true)
    @Test fun pausedMpvRemainsPausedAfterStopAndResume() = checkStopResume("mpv", paused = true)
    @Test fun healthyExoRecreationRestoresPositionSpeedAndSubtitle() = checkRecreation("exo")
    @Test fun healthyMpvRecreationRestoresPositionSpeedAndSubtitle() = checkRecreation("mpv")
    @Test fun failedExoRecreationRetainsManualRetryInsteadOfStartingAgain() = checkFailedRecreation("exo")
    @Test fun failedMpvRecreationRetainsManualRetryInsteadOfStartingAgain() = checkFailedRecreation("mpv")

    private fun checkStopResume(engine: String, paused: Boolean) = withFixture(engine) { fixture, clip ->
        launch(fixture, clip).use { scenario ->
            awaitReady(scenario, engine)
            if (paused) scenario.onActivity { field<Player>(it, "player").pause() }
            val before = snapshot(scenario)
            scenario.moveToState(Lifecycle.State.CREATED)
            var savedPosition = 0L
            scenario.onActivity { activity ->
                assertNull("A healthy suspended decoder must detach before waking", field<Player?>(activity, "player"))
                assertTrue(field<Boolean>(activity, "needsForegroundReconnect"))
                assertFalse(field<Boolean>(activity, "completed"))
                savedPosition = field(activity, "lastPosition")
                assertTrue("Suspension must preserve the current position", savedPosition >= before.position - 300)
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            awaitReady(scenario, engine, playing = !paused)
            scenario.onActivity { activity ->
                val replacement = field<Player>(activity, "player")
                assertNotSame("Wake must use a fresh decoder, never buffered frames from the old transport", before.player, replacement)
                assertTrue("Wake must not restart at zero", replacement.currentPosition >= savedPosition - 350)
                assertIdentity(activity, before, playing = !paused)
            }
            if (paused) {
                val restored = snapshot(scenario).position
                Thread.sleep(400)
                scenario.onActivity {
                    assertFalse(field<Player>(it, "player").isPlaying)
                    assertTrue(abs(field<Player>(it, "player").currentPosition - restored) < 120)
                    assertFalse(field<Boolean>(it, "completed"))
                }
            } else {
                await(scenario, "Reopened playback must advance beyond the saved position") {
                    field<Player?>(it, "player")?.let { active ->
                        active.isPlaying && active.currentPosition >= savedPosition + 250
                    } == true
                }
            }
        }
    }

    private fun checkRecreation(engine: String) = withFixture(engine) { fixture, clip ->
        launch(fixture, clip).use { scenario ->
            awaitReady(scenario, engine)
            val before = snapshot(scenario)
            scenario.recreate()
            awaitReady(scenario, engine)
            scenario.onActivity { activity ->
                val replacement = field<Player>(activity, "player")
                assertNotSame(before.player, replacement)
                assertTrue("Saved state must keep the current position", replacement.currentPosition >= before.position - 350)
                assertIdentity(activity, before, playing = true)
            }
        }
    }

    private fun checkFailedRecreation(engine: String) = withFixture(engine) { fixture, clip ->
        fixture.failVideo = true
        launch(fixture, File(clip.parentFile, "deliberately-missing-suspend-fixture.mp4")).use { scenario ->
            await(scenario, "The missing source must first reach the real manual error screen") {
                field<View>(it, "errorPanel").visibility == View.VISIBLE &&
                    field<TextView>(it, "errorText").text.isNotBlank()
            }
            var message = ""
            scenario.onActivity { message = field<TextView>(it, "errorText").text.toString() }
            val requests = fixture.mediaRequests.get()
            scenario.recreate()
            await(scenario, "Recreation must preserve the manual failure") {
                field<View>(it, "errorPanel").visibility == View.VISIBLE &&
                    field<TextView>(it, "errorText").text.toString() == message
            }
            Thread.sleep(400)
            scenario.onActivity {
                assertNull("An existing playback error must not silently retry on recreation", field<Player?>(it, "player"))
                assertFalse(field<Boolean>(it, "needsForegroundReconnect"))
                assertFalse(field<Boolean>(it, "completed"))
            }
            assertEquals("Restoring a manual failure must not request the media again", requests, fixture.mediaRequests.get())
        }
    }

    private data class Snapshot(val player: Player, val position: Long, val speed: Float, val subtitle: Int?)

    private fun snapshot(scenario: ActivityScenario<NativePlayerActivity>): Snapshot {
        lateinit var result: Snapshot
        scenario.onActivity {
            val player = field<Player>(it, "player")
            result = Snapshot(player, player.currentPosition, player.playbackParameters.speed, field(it, "externalSubtitleId"))
        }
        return result
    }

    private fun assertIdentity(activity: NativePlayerActivity, before: Snapshot, playing: Boolean) {
        val active = field<Player>(activity, "player")
        assertEquals(before.player is ExoPlayer, active is ExoPlayer)
        assertEquals(before.player is MpvPlayer, active is MpvPlayer)
        assertEquals(before.speed, active.playbackParameters.speed, 0.001f)
        assertEquals(before.subtitle, field<Int?>(activity, "externalSubtitleId"))
        assertTrue(field<Boolean>(activity, "subtitlesEnabled"))
        assertTrue(field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText.contains(CAPTION))
        assertEquals(playing, active.playWhenReady)
        assertFalse(field<Boolean>(activity, "completed"))
        assertFalse(field<View>(activity, "errorPanel").visibility == View.VISIBLE)
    }

    private fun awaitReady(scenario: ActivityScenario<NativePlayerActivity>, engine: String, playing: Boolean = true) =
        await(scenario, "The chosen decoder must render real video with the caption and preserved play intent") { activity ->
            val active = field<Player?>(activity, "player")
            active?.volume = 0f
            active?.playerError?.let { throw AssertionError("Synthetic playback error: ${it.errorCode}") }
            val chosen = if (engine == "exo") active is ExoPlayer else active is MpvPlayer
            chosen && active != null && active.playbackState == Player.STATE_READY &&
                active.playWhenReady == playing && (!playing || active.isPlaying) &&
                field<Boolean>(activity, "playbackFirstFrameReported") &&
                (engine != "exo" || field<Boolean>(activity, "exoValidated")) &&
                field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText.contains(CAPTION)
        }

    private fun await(scenario: ActivityScenario<NativePlayerActivity>, reason: String,
        predicate: (NativePlayerActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            scenario.onActivity { ready = predicate(it) }
            if (ready) return
            Thread.sleep(25)
        }
        fail(reason)
    }

    private fun launch(fixture: Fixture, clip: File): ActivityScenario<NativePlayerActivity> {
        val item = MediaItem(ITEM, LIBRARY, "합성 절전 복귀 검사", "movie", durationMs = DURATION,
            viewItemId = ITEM, playbackPartId = PART, productionCountries = listOf("US"), originalLanguage = "en")
        val url = if (plex) "${fixture.origin}/library/parts/$PART/fixture.mp4" else Uri.fromFile(clip).toString()
        val spec = PlaybackSpec(item.title, url, itemId = ITEM, libraryId = LIBRARY, partId = PART,
            viewItemId = ITEM, resumeMs = 2_000, durationMs = DURATION, decision = "direct_play",
            sessionId = "synthetic-suspend-session", sourceItem = item, sourceContainer = "mp4",
            sourceVideoCodec = "h264", subtitlesPending = false,
            subtitles = listOf(SubtitleTrack(CAPTION_ID, "Suspend caption", "${fixture.origin}/caption.srt",
                mimeType = "application/x-subrip", source = "external", language = "eng", format = "srt")),
            selectedSubtitleId = CAPTION_ID)
        return ActivityScenario.launch<NativePlayerActivity>(Intent(instrumentation.targetContext, NativePlayerActivity::class.java)
            .putExtra("server", fixture.origin).putExtra("spec", spec.toJson()))
    }

    private fun withFixture(engine: String, action: (Fixture, File) -> Unit) {
        val context = instrumentation.targetContext
        assertTrue("Run only in the isolated synthetic QA app", context.packageName.endsWith(".spoilerqa"))
        assertFalse("Unlock the test device", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val preferences = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val keys = setOf("playback_engine", "playback_speed", "picture_settings_v1", "picture_selected_preset_v1",
            "picture_plezy_default_migrated_v1", "subtitle_vertical", "continuous_playback", "audio_passthrough",
            "color_consistency_v1")
        val previous = keys.associateWith { preferences.all[it] }
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val previousServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        val clip = File.createTempFile("suspend-fixture-", ".mp4", context.cacheDir)
        instrumentation.context.assets.open("media3/picture-perf-1080-h264.mp4").use { input ->
            clip.outputStream().use { input.copyTo(it) }
        }
        Fixture(clip.readBytes()).use { fixture ->
            try {
                preferences.edit().putString("playback_engine", engine).putFloat("playback_speed", 1.25f)
                    .putString("picture_settings_v1", encodePictureSettings(PictureSettings())).remove("picture_selected_preset_v1")
                    .putBoolean("picture_plezy_default_migrated_v1", true).putBoolean("subtitle_vertical", false)
                    .putBoolean("continuous_playback", false).putBoolean("audio_passthrough", false)
                    .remove("color_consistency_v1").commit()
                sessions.save(fixture.origin, "synthetic-suspend-token", "합성 절전 검사")
                action(fixture, clip)
            } finally {
                sessions.clear(fixture.origin)
                encrypted.edit().apply {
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
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NativePlayerActivity, name: String): T =
        NativePlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private class Fixture(private val video: ByteArray) : AutoCloseable {
        private val listener = ServerSocket(0, 24, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
        private val workers = Executors.newFixedThreadPool(6)
        private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
        val mediaRequests = AtomicInteger()
        @Volatile var failVideo = false
        val origin get() = "http://127.0.0.1:${listener.localPort}"
        private val accept = thread(name = "suspend-fixture", isDaemon = true) {
            while (!listener.isClosed) try {
                val socket = listener.accept(); sockets += socket
                workers.execute { respond(socket) }
            } catch (_: SocketTimeoutException) { }
            catch (error: SocketException) { if (!listener.isClosed) throw error }
        }

        private fun respond(socket: Socket) {
            try {
                socket.use {
                    it.soTimeout = 3_000
                    val input = BufferedInputStream(it.getInputStream())
                    val request = line(input)?.split(' ') ?: return
                    if (request.size != 3) return
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val row = line(input) ?: return
                        if (row.isEmpty()) break
                        val colon = row.indexOf(':')
                        if (colon <= 0 || headers.size >= 64) return
                        headers[row.substring(0, colon).lowercase()] = row.substring(colon + 1).trim()
                    }
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    if (length !in 0..65_536) return
                    repeat(length) { if (input.read() < 0) return }
                    when (Uri.parse(request[1]).path) {
                        "/library/parts/$PART/fixture.mp4" -> {
                            mediaRequests.incrementAndGet()
                            if (failVideo) bytes(it, "text/plain", byteArrayOf(), "404 Not Found")
                            else stream(it, request[0], headers["range"])
                        }
                        "/caption.srt" -> bytes(it, "application/x-subrip", "1\n00:00:00,000 --> 00:00:12,000\n$CAPTION\n".toByteArray())
                        "/library/metadata/$ITEM" -> bytes(it, "application/json", METADATA.toByteArray())
                        else -> bytes(it, "application/json", "{\"ok\":true,\"MediaContainer\":{}}".toByteArray())
                    }
                }
            } catch (_: IOException) {
                // Decoder cancellation and the synthetic Activity's cleanup close sockets.
            } finally { sockets -= socket; runCatching { socket.close() } }
        }

        private fun stream(socket: Socket, method: String, range: String?) {
            val match = range?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
            val start = match?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val end = match?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(video.lastIndex) ?: video.lastIndex
            if (start !in video.indices || end < start) {
                bytes(socket, "text/plain", byteArrayOf(), "416 Range Not Satisfiable"); return
            }
            val contentRange = if (match == null) "" else "Content-Range: bytes $start-$end/${video.size}\r\n"
            socket.getOutputStream().apply {
                write(("HTTP/1.1 ${if (match == null) "200 OK" else "206 Partial Content"}\r\n" +
                    "Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n" +
                    contentRange + "Connection: close\r\n\r\n").toByteArray())
                if (method != "HEAD") write(video, start, end - start + 1)
                flush()
            }
        }

        private fun bytes(socket: Socket, type: String, data: ByteArray, status: String = "200 OK") {
            socket.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(data); flush()
            }
        }

        private fun line(input: BufferedInputStream): String? {
            val data = ByteArrayOutputStream()
            while (data.size() < 8_192) {
                val value = input.read()
                if (value < 0) return null
                if (value == 10) return data.toString("UTF-8").trimEnd('\r')
                data.write(value)
            }
            return null
        }

        override fun close() {
            listener.close()
            synchronized(sockets) { sockets.toList().forEach { runCatching { it.close() } } }
            workers.shutdownNow()
            accept.join(1_000)
        }
    }

    companion object {
        private const val ITEM = 701
        private const val LIBRARY = 37
        private const val PART = 702
        private const val CAPTION_ID = 703
        private const val DURATION = 12_000L
        private const val CAPTION = "Suspend playback caption"
        private val METADATA = """{"MediaContainer":{"Metadata":[{
            "ratingKey":"701","librarySectionID":"37","type":"movie","title":"Synthetic suspend fixture","duration":12000,
            "Media":[{"container":"mp4","videoCodec":"h264","width":1920,"height":1080,
                "Part":[{"id":702,"key":"/library/parts/702/fixture.mp4","container":"mp4","duration":12000,
                    "Stream":[{"id":704,"streamType":1,"index":0,"codec":"h264","width":1920,"height":1080},
                        {"id":703,"streamType":3,"key":"/caption.srt","codec":"srt","selected":1,"languageCode":"eng"}]}]}]
        }]}}"""
    }
}

