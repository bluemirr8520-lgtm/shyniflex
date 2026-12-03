package io.mirr.shynigsy

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.view.WindowManager
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.ExoServerHlsPlayer
import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.encodePictureSettings
import io.mirr.shynigsy.player.NativePlayerActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** No real account or server: existing synthetic MPEG-TS is served as a private EVENT playlist. */
@RunWith(AndroidJUnit4::class)
class ExoServerHlsPlaybackTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun hlsResumeSeekAndSavedProgressUseSourceClockWithoutSwitchingEngine() = verifyConversion(false)

    @Test fun disablingColorEffectsKeepsTheHlsSourcePositionAndPause() = verifyConversion(true)

    private fun verifyConversion(disableColorEffects: Boolean) {
        val context = instrumentation.targetContext
        assumeTrue("Only the isolated QA package may use this synthetic account", context.packageName.endsWith(".spoilerqa"))
        assertFalse("Unlock the device for video rendering", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val savedSettings = settings.all.toMap()
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val savedLastServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        // Four seconds of generated testsrc2 + sine, already shared by the legacy codec tests.
        val segment = instrumentation.context.assets.open("media3/legacy-h264.ts").use { it.readBytes() }
        HlsFixture(segment).use { fixture ->
            try {
                settings.edit().putString("playback_engine", "exo").putFloat("playback_speed", 1f)
                    .putBoolean("continuous_playback", false).putBoolean("language_study_auto_open", false)
                    .putInt("resize_mode", 0).putFloat("resize_scale", 1f)
                    .apply {
                        if (disableColorEffects) putString("picture_settings_v1", encodePictureSettings(PictureSettings(brightness = 8)))
                        else remove("picture_settings_v1")
                    }.commit()
                sessions.save(fixture.origin, TOKEN, "합성 HLS 검사")
                val item = MediaItem(ITEM, VIEW, "합성 HLS 회차", "episode", durationMs = DURATION,
                    viewItemId = VIEW_ITEM, playbackPartId = PART)
                val spec = PlaybackSpec(item.title, fixture.playlist(INITIAL_SESSION), itemId = ITEM,
                    libraryId = VIEW, partId = PART, viewItemId = VIEW_ITEM, durationMs = DURATION,
                    resumeMs = ORIGIN, streamStartPositionMs = ORIGIN, sourceItem = item,
                    sessionId = PLAYER_SESSION, progressToken = PROGRESS_TOKEN, decision = "video_transcode",
                    conversionHeight = 480, hlsSessionId = INITIAL_SESSION, hlsMode = "video",
                    hlsSegmentFormat = "mpegts", selectedAudioCodec = "aac", sourceVideoCodec = "h264",
                    selectedAudioStreamIndex = 1, selectedAudioStreamOrdinal = 0)
                val intent = Intent(context, NativePlayerActivity::class.java)
                    .putExtra("server", fixture.origin).putExtra("spec", spec.toJson())
                val firstFrame = AtomicBoolean()
                ActivityScenario.launch<NativePlayerActivity>(intent).use { scenario ->
                    assertTrue("Exo must request the HLS playlist", fixture.firstPlaylist.await(10, TimeUnit.SECONDS))
                    scenario.onActivity { activity ->
                        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        val player = field<Player>(activity, "player")
                        assertTrue(player is ExoPlayer)
                        assertTrue("The real Activity must install the source-clock adapter", player is ExoServerHlsPlayer)
                        assertFalse(field<Boolean>(activity, "mpvProbePending"))
                        player.volume = 0f
                        player.addListener(object : Player.Listener {
                            override fun onRenderedFirstFrame() { firstFrame.set(true) }
                        })
                    }
                    fixture.releaseSegments.countDown()
                    await(scenario, "Exo must render HLS and advance from the source resume position",
                        diagnostic = { "firstFrame=${firstFrame.get()} ${fixture.diagnostic()}" }) { activity ->
                        val player = field<Player?>(activity, "player")
                        firstFrame.get() && player is ExoServerHlsPlayer && player.isPlaying &&
                            player.currentPosition in (ORIGIN + 250)..(ORIGIN + 10_000) &&
                            player.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.isSelected } &&
                            player.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                    }
                    lateinit var initial: Player
                    scenario.onActivity { activity ->
                        initial = field(activity, "player")
                        initial.pause()
                        assertEquals(DURATION, initial.duration)
                        assertEquals(DURATION, initial.currentTimeline.getWindow(0, androidx.media3.common.Timeline.Window()).durationMs)
                        assertTrue(initial.bufferedPosition >= initial.currentPosition)
                        assertNull(initial.playerError)
                        postProgress(activity, "paused")
                    }
                    waitUntil("Initial saved progress must use the original clock") {
                        fixture.progress.any { it.optLong("position_ms") in ORIGIN..(ORIGIN + 10_000) && it.optLong("duration_ms") == DURATION }
                    }
                    scenario.onActivity { activity ->
                        field<Player>(activity, "player").seekTo(TARGET)
                    }
                    assertTrue("Seeking must create a new authorized server playlist", fixture.seekCreated.await(10, TimeUnit.SECONDS))
                    await(scenario, "The replacement must stay in Exo at the original seek position, paused") { activity ->
                        val player = field<Player?>(activity, "player")
                        player is ExoServerHlsPlayer && player !== initial && player.playbackState == Player.STATE_READY &&
                            !player.playWhenReady && kotlin.math.abs(player.currentPosition - TARGET) < 400
                    }
                    scenario.onActivity { activity ->
                        val player = field<Player>(activity, "player")
                        assertEquals(DURATION, player.duration)
                        assertEquals(PLAYER_SESSION, field<PlaybackSpec>(activity, "spec").sessionId)
                        assertEquals(TARGET, field<PlaybackSpec>(activity, "spec").streamStartPositionMs)
                        assertEquals("exo", settings.getString("playback_engine", null))
                        assertNull(player.playerError)
                        postProgress(activity, "paused")
                        player.play()
                    }
                    await(scenario, "The new HLS decoder must advance without losing its source origin") { activity ->
                        val player = field<Player?>(activity, "player")
                        player is ExoServerHlsPlayer && player.isPlaying && player.currentPosition in (TARGET + 250)..(TARGET + 8_000)
                    }
                    scenario.onActivity { activity ->
                        field<Player>(activity, "player").pause()
                        postProgress(activity, "paused")
                    }
                    waitUntil("Saved seek progress must retain the same session and source duration") {
                        fixture.progress.any { it.optLong("position_ms") in TARGET..(TARGET + 8_000) &&
                            it.optLong("duration_ms") == DURATION && it.optString("client_session_id") == PLAYER_SESSION }
                    }
                    assertEquals(listOf(TARGET), fixture.seekStarts.toList())
                    assertTrue("The fixed original HLS session must be retired by exact ID",
                        fixture.closedInitial.await(5, TimeUnit.SECONDS))
                    if (disableColorEffects) {
                        lateinit var corrected: Player
                        var sourcePosition = 0L
                        var previousTransport: String? = null
                        scenario.onActivity { activity ->
                            corrected = field(activity, "player")
                            corrected.pause()
                            sourcePosition = corrected.currentPosition
                            assertNotNull(field<ExoPlayer?>(activity, "exoPictureOwner"))
                            NativePlayerActivity::class.java.getDeclaredField("speed").apply { isAccessible = true }.setFloat(activity, 1.25f)
                            corrected.setPlaybackSpeed(1.25f)
                            previousTransport = field<PlaybackSpec>(activity, "spec").hlsSessionId
                            NativePlayerActivity::class.java.getDeclaredField("pictureSettings")
                                .apply { isAccessible = true }.set(activity, PictureSettings())
                            settings.edit().putString("picture_settings_v1", encodePictureSettings(PictureSettings())).commit()
                            NativePlayerActivity::class.java.getDeclaredMethod("applyPictureToPlayer")
                                .apply { isAccessible = true }.invoke(activity)
                        }
                        await(scenario, "Disabling effects must retain Exo, pause, speed and the original clock") { activity ->
                            val active = field<Player?>(activity, "player")
                            active is ExoPlayer && active !== corrected && active.playbackState == Player.STATE_READY &&
                                !active.playWhenReady && kotlin.math.abs(active.currentPosition - sourcePosition) < 400 &&
                                active.duration == DURATION && active.playbackParameters.speed == 1.25f &&
                                field<ExoPlayer?>(activity, "exoPictureOwner") == null &&
                                field<Boolean>(activity, "playbackFirstFrameReported")
                        }
                        scenario.onActivity { activity ->
                            assertEquals(sourcePosition, field<PlaybackSpec>(activity, "spec").streamStartPositionMs)
                            assertEquals("exo", settings.getString("playback_engine", null))
                            assertNotEquals(previousTransport, field<PlaybackSpec>(activity, "spec").hlsSessionId)
                            assertEquals(sourcePosition, fixture.seekStarts.last())
                            field<Player>(activity, "player").play()
                        }
                        await(scenario, "Direct output must resume from that same conversion source position") { activity ->
                            val active = field<Player?>(activity, "player")
                            active is ExoPlayer && active.isPlaying && active.currentPosition > sourcePosition + 200
                        }
                    }
                    fixture.assertHealthy()
                }
            } finally {
                fixture.releaseSegments.countDown()
                sessions.clear(fixture.origin)
                encrypted.edit().apply {
                    if (savedLastServer == null) remove("last_server") else putString("last_server", savedLastServer)
                }.commit()
                restore(settings, savedSettings)
            }
        }
    }

    private fun postProgress(activity: NativePlayerActivity, state: String) {
        NativePlayerActivity::class.java.getDeclaredMethod("enqueueProgress", String::class.java)
            .apply { isAccessible = true }.invoke(activity, state)
    }
    private fun await(scenario: ActivityScenario<NativePlayerActivity>, message: String,
        diagnostic: () -> String = { "" }, predicate: (NativePlayerActivity) -> Boolean) {
        var lastState = "no Activity snapshot"
        waitUntil(message, diagnostic = { "$lastState ${diagnostic()}" }) {
            var result = false
            scenario.onActivity { activity ->
                result = predicate(activity)
                val player = field<Player?>(activity, "player")
                // The fixture has synthetic identity only. Do not print URLs, request headers,
                // Throwable messages, media IDs or account data when this assertion fails.
                lastState = if (player == null) "player=null" else buildString {
                    append("player=${player.javaClass.simpleName} state=${player.playbackState}")
                    append(" playing=${player.isPlaying} intent=${player.playWhenReady}")
                    append(" pos=${player.currentPosition} duration=${player.duration} buffered=${player.bufferedPosition}")
                    append(" video=${player.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }}")
                    append(" audio=${player.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }}")
                    append(" tracks=${player.currentTracks.groups.size} error=${player.playerError?.errorCode}")
                    append(" cause=${player.playerError?.cause?.javaClass?.simpleName}")
                    append(" visible=${field<Boolean>(activity, "visible")} validated=${field<Boolean>(activity, "exoValidated")}")
                }
            }
            result
        }
    }
    private fun waitUntil(message: String, diagnostic: () -> String = { "" }, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 12_000
        while (SystemClock.elapsedRealtime() < end) {
            if (predicate()) return
            Thread.sleep(40)
        }
        fail("$message; ${diagnostic()}")
    }
    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NativePlayerActivity, name: String): T =
        NativePlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
    private fun restore(settings: SharedPreferences, previous: Map<String, Any?>) {
        settings.edit().clear().apply {
            previous.forEach { (key, value) -> when (value) {
                is String -> putString(key, value)
                is Boolean -> putBoolean(key, value)
                is Int -> putInt(key, value)
                is Long -> putLong(key, value)
                is Float -> putFloat(key, value)
                is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> Unit
            } }
        }.commit()
    }

    private class HlsFixture(private val segment: ByteArray) : AutoCloseable {
        private val listener = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
        private val workers = Executors.newCachedThreadPool { task -> Thread(task, "exo-hls-http").apply { isDaemon = true } }
        private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
        private val failure = AtomicReference<Throwable?>()
        private val created = AtomicInteger(1)
        private val playlistRequests = AtomicInteger()
        private val segmentRequests = AtomicInteger()
        private val servedSegments = AtomicInteger()
        val progress = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val seekStarts = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val firstPlaylist = CountDownLatch(1)
        val releaseSegments = CountDownLatch(1)
        val seekCreated = CountDownLatch(1)
        val closedInitial = CountDownLatch(1)
        val origin get() = "http://127.0.0.1:${listener.localPort}"
        fun playlist(session: String) = "$origin/transcode/hls/$session/index.m3u8?ticket=$TICKET"
        private val accept = thread(name = "exo-hls-accept", isDaemon = true) {
            while (!listener.isClosed) try {
                val socket = listener.accept(); sockets += socket; workers.execute { respond(socket) }
            } catch (_: SocketTimeoutException) { } catch (error: SocketException) {
                if (!listener.isClosed) failure.compareAndSet(null, error)
            }
        }
        fun assertHealthy() { failure.get()?.let { throw AssertionError("Synthetic HLS fixture failed", it) } }
        fun diagnostic() = "playlists=${playlistRequests.get()} segments=${segmentRequests.get()} served=${servedSegments.get()} fixtureError=${failure.get()?.javaClass?.simpleName}"

        private fun respond(socket: Socket) {
            var media = false
            try { socket.use { connection ->
                connection.soTimeout = 4_000
                val input = BufferedInputStream(connection.getInputStream())
                val request = line(input)?.split(' ') ?: return
                check(request.size == 3)
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val row = line(input) ?: error("Incomplete headers")
                    if (row.isEmpty()) break
                    val split = row.indexOf(':'); check(split > 0 && headers.size < 64)
                    headers[row.substring(0, split).lowercase()] = row.substring(split + 1).trim()
                }
                val length = headers["content-length"]?.toInt() ?: 0
                check(length in 0..65_536)
                val bytes = ByteArray(length)
                var read = 0
                while (read < length) { val count = input.read(bytes, read, length - read); check(count > 0); read += count }
                val uri = Uri.parse(request[1]); val path = uri.path.orEmpty()
                when {
                    path == "/playback/progress" -> {
                        check(headers["authorization"] == "Bearer $TOKEN")
                        val payload = JSONObject(String(bytes))
                        check(payload.optInt("part_id") == PART && payload.optInt("library_view_id") == VIEW)
                        check(payload.optString("playback_context_token") == PROGRESS_TOKEN)
                        progress += payload
                        json(connection, JSONObject().put("ok", true))
                    }
                    path == "/playback/transcode-ticket/$PART" || path == "/stream-ticket/$PART" -> {
                        check(headers["authorization"] == "Bearer $TOKEN")
                        json(connection, JSONObject().put("ticket", TICKET).put("library_view_id", VIEW)
                            .put("view_item_id", VIEW_ITEM).put("part_id", PART))
                    }
                    path == "/subtitles/$PART" -> json(connection, JSONArray())
                    path == "/transcode/$PART/hls" -> {
                        check(request[0] == "POST" && uri.getQueryParameter("ticket") == TICKET)
                        check(uri.getQueryParameter("client_session_id") == PLAYER_SESSION)
                        check(uri.getQueryParameter("max_height") == "480" && uri.getQueryParameter("mode") == "video")
                        val start = uri.getQueryParameter("start_ms")!!.toLong()
                        seekStarts += start
                        val id = created.incrementAndGet().toString(16).padStart(32, '0')
                        json(connection, JSONObject().put("session_id", id).put("playlist", "/transcode/hls/$id/index.m3u8")
                            .put("start_ms", start).put("segment_format", "mpegts").put("idle_ttl_sec", 90))
                        seekCreated.countDown()
                    }
                    path.startsWith("/transcode/hls/") && request[0] == "DELETE" -> {
                        check(uri.getQueryParameter("ticket") == TICKET)
                        if (path == "/transcode/hls/$INITIAL_SESSION") closedInitial.countDown()
                        reply(connection, "application/json", ByteArray(0), "204 No Content")
                    }
                    path.startsWith("/transcode/hls/") && path.endsWith("index.m3u8") -> {
                        media = true
                        playlistRequests.incrementAndGet()
                        check(uri.getQueryParameter("ticket") == TICKET)
                        firstPlaylist.countDown()
                        val playlist = buildString {
                            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:5\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:EVENT\n")
                            repeat(8) { index ->
                                if (index > 0) append("#EXT-X-DISCONTINUITY\n")
                                append("#EXTINF:4.021333,\nsegment$index.ts?ticket=$TICKET\n")
                            }
                        }
                        reply(connection, "application/vnd.apple.mpegurl", playlist.toByteArray())
                    }
                    path.startsWith("/transcode/hls/") && path.endsWith(".ts") -> {
                        segmentRequests.incrementAndGet()
                        media = true; check(uri.getQueryParameter("ticket") == TICKET)
                        check(releaseSegments.await(20, TimeUnit.SECONDS))
                        reply(connection, "video/mp2t", segment)
                        servedSegments.incrementAndGet()
                    }
                    else -> reply(connection, "application/json", "{}".toByteArray(), "404 Not Found")
                }
            } } catch (error: SocketException) {
                if (!media && !listener.isClosed) failure.compareAndSet(null, error)
            } catch (error: Throwable) { if (!listener.isClosed) failure.compareAndSet(null, error) }
            finally { sockets -= socket }
        }
        private fun json(socket: Socket, value: Any) = reply(socket, "application/json", value.toString().toByteArray())
        private fun reply(socket: Socket, type: String, bytes: ByteArray, status: String = "200 OK") {
            socket.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(bytes); flush()
            }
        }
        private fun line(input: BufferedInputStream): String? {
            val result = ByteArrayOutputStream()
            while (result.size() < 8_192) {
                val value = input.read()
                if (value < 0) return if (result.size() == 0) null else error("Incomplete request")
                if (value == 10) return result.toString("US-ASCII").trimEnd('\r')
                result.write(value)
            }
            error("Oversized request")
        }
        override fun close() {
            releaseSegments.countDown(); listener.close()
            synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
            accept.join(1_000); workers.shutdownNow(); workers.awaitTermination(2, TimeUnit.SECONDS)
        }
    }
    private companion object {
        const val ITEM = 31; const val VIEW = 5; const val VIEW_ITEM = 37; const val PART = 77
        const val DURATION = 100_000L; const val ORIGIN = 30_000L; const val TARGET = 60_000L
        const val INITIAL_SESSION = "00000000000000000000000000000001"
        const val PLAYER_SESSION = "synthetic-hls-player-session"
        const val PROGRESS_TOKEN = "synthetic-hls-progress-context"
        const val TOKEN = "synthetic-hls-token"
        const val TICKET = "synthetic-hls-ticket"
    }
}
