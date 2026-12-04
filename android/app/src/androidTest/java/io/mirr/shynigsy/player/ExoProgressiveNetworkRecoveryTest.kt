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
import android.security.NetworkSecurityPolicy
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.data.SubtitleTrack
import io.mirr.shynigsy.player.subtitles.PlexSubtitleOverlayView
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Real HTTP/Range failures through the production Activity, without a real account or media server. */
@RunWith(AndroidJUnit4::class)
class ExoProgressiveNetworkRecoveryTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun exhaustedSourceRetryRecoversOnTheSameExoWithPositionSpeedAndSubtitle() = withFixture { fixture ->
        launch(fixture).use { scenario ->
            val observation = awaitVideo(scenario)
            val source = snapshot(scenario)
            fixture.disconnect()
            await(scenario, "A real network error must exhaust Media3 source retries and schedule recovery") { activity ->
                observation.errors.isNotEmpty() && field<Runnable?>(activity, "pendingExoNetworkRecovery") != null
            }
            val failedPosition = observation.errors.first().position
            assertTrue(observation.errors.first().code in NETWORK_ERRORS)
            assertTrue("The fixture must have forced real Range reconnects", fixture.failedConnections.get() > 0)
            assertTrue("A source retry must not reset to zero", failedPosition >= source.position - 200)
            fixture.recover()
            await(scenario, "Same-engine prepare must resume real frames from the failed source position") { activity ->
                val active = field<Player?>(activity, "player")
                active != null && active === source.player && active.playerError == null && active.playbackState == Player.STATE_READY &&
                    active.isPlaying && active.currentPosition >= failedPosition + 300 && observation.frames.get() > 0
            }
            assertPlaybackIdentity(scenario, source, playing = true)
            assertPixels(scenario)
            assertTrue("At least one resumed request must use a byte range", fixture.rangeStarts.any { it > 0 })
            scenario.onActivity { activity ->
                assertFalse(field<View>(activity, "errorPanel").isShown)
                field<Player>(activity, "player").pause()
            }
        }
    }

    @Test fun pausingDuringPendingRecoveryCancelsItWithoutResumingPlayback() = withFixture { fixture ->
        launch(fixture).use { scenario ->
            val observation = awaitVideo(scenario)
            val source = snapshot(scenario)
            fixture.disconnect()
            awaitPendingRecovery(scenario, observation)
            scenario.onActivity { field<Player>(it, "player").pause() }
            await(scenario, "Explicit pause must cancel the scheduled automatic prepare") { activity ->
                !field<Player>(activity, "player").playWhenReady &&
                    field<Runnable?>(activity, "pendingExoNetworkRecovery") == null
            }
            val requests = fixture.mediaRequests.get()
            fixture.recover()
            assertStable(scenario, 4_200) { activity ->
                assertSame(source.player, field<Player>(activity, "player"))
                assertFalse(field<Player>(activity, "player").playWhenReady)
                assertFalse(field<Player>(activity, "player").isPlaying)
                assertNull(field<Runnable?>(activity, "pendingExoNetworkRecovery"))
            }
            assertEquals("Pause must not leave a delayed network prepare", requests, fixture.mediaRequests.get())
            assertPlaybackIdentity(scenario, source, playing = false, requireCaption = false)
        }
    }

    @Test fun truncatedFixedLengthResponseRecoversOnTheSameExoAfterRealFrames() = withFixture { fixture ->
        launch(fixture).use { scenario ->
            val observation = awaitVideo(scenario)
            val source = snapshot(scenario)
            // FIN after fewer bytes than Content-Length, not a socket reset or
            // a synthetic Player callback. Subsequent Range responses also
            // truncate until Media3's own loading retries have been exhausted.
            fixture.truncate()
            awaitPendingRecovery(scenario, observation)
            val failure = observation.errors.first()
            assertEquals(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, failure.code)
            assertEquals(HttpDataSource.HttpDataSourceException.TYPE_READ, failure.httpOperation ?: -1)
            assertTrue("OkHttp must report the actual fixed-length body truncation", failure.truncatedBody)
            assertTrue("The real response must end before its declared length", fixture.truncatedResponses.get() > 0)
            assertTrue("A truncated source must preserve its playback position", failure.position >= source.position - 200)
            fixture.recover()
            await(scenario, "A resumed Range response must restore video on the original Exo instance") { activity ->
                val active = field<Player?>(activity, "player")
                active != null && active === source.player && active.playerError == null && active.playbackState == Player.STATE_READY &&
                    active.isPlaying && active.currentPosition >= failure.position + 300 && observation.frames.get() > 0
            }
            assertPlaybackIdentity(scenario, source, playing = true)
            assertPixels(scenario)
            assertTrue("Recovery must request the source with a nonzero byte offset", fixture.rangeStarts.any { it > 0 })
            scenario.onActivity { activity ->
                assertFalse(field<View>(activity, "errorPanel").isShown)
                field<Player>(activity, "player").pause()
            }
        }
    }

    @Test fun repeatedDisconnectsExhaustTheBoundedBudgetAndExposeTheRetryUi() = withFixture { fixture ->
        launch(fixture).use { scenario ->
            val observation = awaitVideo(scenario)
            val source = snapshot(scenario)
            fixture.disconnect()
            await(scenario, "Persistent network failure must stop after two automatic prepares", timeoutMs = 90_000) { activity ->
                observation.errors.size >= 3 && field<Runnable?>(activity, "pendingExoNetworkRecovery") == null &&
                    field<View>(activity, "errorPanel").isShown
            }
            assertEquals("One original failure plus exactly two retries", 3, observation.errors.size)
            assertTrue(observation.errors.all { it.code in NETWORK_ERRORS })
            val requests = fixture.mediaRequests.get()
            assertStable(scenario, 4_200) { activity ->
                assertSame(source.player, field<Player>(activity, "player"))
                assertTrue(field<View>(activity, "errorPanel").isShown)
                assertNull(field<Runnable?>(activity, "pendingExoNetworkRecovery"))
                assertEquals(3, observation.errors.size)
            }
            assertEquals("Retry exhaustion must not loop network requests", requests, fixture.mediaRequests.get())
        }
    }

    @Test fun httpForbiddenAfterTheFirstFrameNeverSchedulesAutomaticRecovery() = withFixture { fixture ->
        launch(fixture).use { scenario ->
            val observation = awaitVideo(scenario)
            val source = snapshot(scenario)
            fixture.forbid()
            await(scenario, "The real HTTP authorization refusal must reach the error UI") { activity ->
                observation.errors.isNotEmpty() && field<View>(activity, "errorPanel").isShown
            }
            assertEquals(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, observation.errors.single().code)
            assertTrue(fixture.forbiddenResponses.get() > 0)
            val requests = fixture.mediaRequests.get()
            assertStable(scenario, 4_200) { activity ->
                assertSame(source.player, field<Player>(activity, "player"))
                assertNull(field<Runnable?>(activity, "pendingExoNetworkRecovery"))
                assertTrue(field<View>(activity, "errorPanel").isShown)
            }
            assertEquals("Authorization failure must not be retried by the Activity", requests, fixture.mediaRequests.get())
        }
    }

    @Test fun backgroundAndReturnCancelsRecoveryAndRestoresTheManualErrorNotice() = withFixture { fixture ->
        launch(fixture).use { scenario ->
            val observation = awaitVideo(scenario)
            val source = snapshot(scenario)
            fixture.disconnect()
            awaitPendingRecovery(scenario, observation)
            scenario.onActivity { activity ->
                assertTrue("The test must background an actually scheduled recovery",
                    field<TextView>(activity, "errorText").text.contains("자동 재시도"))
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            val requests = fixture.mediaRequests.get()
            fixture.recover()
            // Cross the first retry deadline while the screen is in the background.
            Thread.sleep(1_500)
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertStable(scenario, 4_200) { activity ->
                val active = field<Player>(activity, "player")
                assertSame(source.player, active)
                assertFalse("Returning from Home must not restart failed playback", active.isPlaying)
                assertNotNull(active.playerError)
                assertNull(field<Runnable?>(activity, "pendingExoNetworkRecovery"))
                assertTrue(field<View>(activity, "errorPanel").isShown)
                val message = field<TextView>(activity, "errorText").text
                assertFalse("A cancelled retry must not leave its automatic countdown forever", message.contains("자동 재시도"))
                assertTrue("The user must still receive a manual retry explanation", message.isNotBlank())
            }
            assertEquals("Background or foreground must not silently reconnect", requests, fixture.mediaRequests.get())
        }
    }

    @Test fun leavingTheActivityCancelsAnAlreadyScheduledRecovery() = withFixture { fixture ->
        val scenario = launch(fixture)
        try {
            val observation = awaitVideo(scenario)
            fixture.disconnect()
            awaitPendingRecovery(scenario, observation)
            scenario.close()
            val requests = fixture.mediaRequests.get()
            fixture.recover()
            Thread.sleep(4_200)
            assertEquals("A closed Activity must not reopen the source", requests, fixture.mediaRequests.get())
        } finally { scenario.close() }
    }

    private data class ErrorObservation(val code: Int, val position: Long,
        val httpOperation: Int?, val truncatedBody: Boolean)
    private class Observation : Player.Listener {
        lateinit var player: Player
        val errors = CopyOnWriteArrayList<ErrorObservation>()
        val frames = AtomicInteger()
        override fun onPlayerError(error: PlaybackException) {
            val chain = generateSequence<Throwable>(error) { it.cause }.take(16).toList()
            errors += ErrorObservation(error.errorCode, player.currentPosition,
                chain.filterIsInstance<HttpDataSource.HttpDataSourceException>().firstOrNull()?.type,
                chain.filterIsInstance<ProtocolException>().any { it.message == "unexpected end of stream" })
        }
        override fun onRenderedFirstFrame() { frames.incrementAndGet() }
    }
    private data class Snapshot(val player: Player, val position: Long, val speed: Float, val subtitle: Int?)

    private fun snapshot(scenario: ActivityScenario<NativePlayerActivity>): Snapshot {
        lateinit var result: Snapshot
        scenario.onActivity { activity ->
            val active = field<Player>(activity, "player")
            result = Snapshot(active, active.currentPosition, active.playbackParameters.speed,
                field<Int?>(activity, "externalSubtitleId"))
        }
        return result
    }

    private fun awaitVideo(scenario: ActivityScenario<NativePlayerActivity>): Observation {
        await(scenario, "The original Exo must render video and the selected real caption before disconnection", 20_000) { activity ->
            val active = field<Player?>(activity, "player")
            active?.volume = 0f
            active is ExoPlayer && active.isPlaying && active.currentPosition >= 1_100 &&
                field<Boolean>(activity, "playbackFirstFrameReported") && field<Boolean>(activity, "exoValidated") &&
                field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText == CAPTION
        }
        assertPixels(scenario)
        val observation = Observation()
        scenario.onActivity { activity ->
            observation.player = field<Player>(activity, "player")
            observation.player.addListener(observation)
        }
        return observation
    }

    private fun awaitPendingRecovery(scenario: ActivityScenario<NativePlayerActivity>, observation: Observation) =
        await(scenario, "An actual network error must leave a pending recovery") { activity ->
            observation.errors.isNotEmpty() && field<Runnable?>(activity, "pendingExoNetworkRecovery") != null
        }

    private fun assertPlaybackIdentity(scenario: ActivityScenario<NativePlayerActivity>, source: Snapshot,
        playing: Boolean, requireCaption: Boolean = true) {
        scenario.onActivity { activity ->
            val active = field<Player>(activity, "player")
            assertSame("Reconnection must retain the selected Exo instance", source.player, active)
            assertTrue(active is ExoPlayer)
            assertEquals(playing, active.playWhenReady)
            assertEquals(source.speed, active.playbackParameters.speed, .001f)
            assertEquals(source.subtitle, field<Int?>(activity, "externalSubtitleId"))
            assertTrue(field<Boolean>(activity, "subtitlesEnabled"))
            assertEquals(PlaybackEnginePreference.EXO, field<PlaybackEnginePreference>(activity, "enginePreferenceForContent"))
            assertEquals("exo", activity.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE).getString("playback_engine", null))
            assertEquals(PART, field<PlaybackSpec>(activity, "spec").partId)
            if (requireCaption) assertEquals(CAPTION, field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText)
        }
    }

    private fun await(scenario: ActivityScenario<NativePlayerActivity>, reason: String, timeoutMs: Long = 45_000,
        predicate: (NativePlayerActivity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        var state = "not sampled"
        while (SystemClock.elapsedRealtime() < end) {
            var success = false
            scenario.onActivity { activity ->
                val active = field<Player?>(activity, "player")
                state = "engine=${active?.javaClass?.simpleName}, state=${active?.playbackState}, " +
                    "position=${active?.currentPosition}, error=${active?.playerError?.errorCode}, " +
                    "pending=${field<Runnable?>(activity, "pendingExoNetworkRecovery") != null}"
                success = predicate(activity)
            }
            if (success) return
            Thread.sleep(25)
        }
        fail("$reason; $state")
    }

    private fun assertStable(scenario: ActivityScenario<NativePlayerActivity>, durationMs: Long,
        check: (NativePlayerActivity) -> Unit) {
        val end = SystemClock.elapsedRealtime() + durationMs
        do { scenario.onActivity { check(it) }; Thread.sleep(50) } while (SystemClock.elapsedRealtime() < end)
    }

    private fun assertPixels(scenario: ActivityScenario<NativePlayerActivity>) {
        val bitmap = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
        try {
            val done = CountDownLatch(1)
            val status = AtomicInteger(-1)
            scenario.onActivity { activity ->
                val surface = field<PlayerView>(activity, "playerView").videoSurfaceView as SurfaceView
                PixelCopy.request(surface, bitmap, { value -> status.set(value); done.countDown() }, Handler(Looper.getMainLooper()))
            }
            assertTrue("Surface capture must complete", done.await(3, TimeUnit.SECONDS))
            assertEquals(PixelCopy.SUCCESS, status.get())
            var colored = 0
            for (y in 12 until 78 step 6) for (x in 16 until 144 step 8) {
                val pixel = bitmap.getPixel(x, y)
                if (maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) > 35) colored++
            }
            assertTrue("Decoded pixels must be visible, not only an advancing clock", colored > 20)
        } finally { bitmap.recycle() }
    }

    private fun launch(fixture: Fixture): ActivityScenario<NativePlayerActivity> {
        val item = MediaItem(ITEM, LIBRARY, "합성 네트워크 복구 검사", "movie", durationMs = DURATION,
            viewItemId = VIEW, playbackPartId = PART, productionCountries = listOf("US"), originalLanguage = "en")
        val spec = PlaybackSpec(item.title, "${fixture.origin}/stream/$PART?ticket=synthetic-network-ticket",
            itemId = ITEM, libraryId = LIBRARY, partId = PART, viewItemId = VIEW,
            resumeMs = 1_000, durationMs = DURATION, decision = "direct_play",
            sessionId = "synthetic-network-session", progressToken = "synthetic-network-context", sourceItem = item,
            sourceContainer = "mp4", sourceVideoCodec = "h264", subtitlesPending = false,
            subtitles = listOf(SubtitleTrack(CAPTION_ID, "Synthetic network caption", "${fixture.origin}/caption.srt",
                mimeType = "application/x-subrip", source = "external", language = "eng", format = "srt")),
            selectedSubtitleId = CAPTION_ID)
        return ActivityScenario.launch<NativePlayerActivity>(Intent(instrumentation.targetContext, NativePlayerActivity::class.java)
            .putExtra("server", fixture.origin).putExtra("spec", spec.toJson())).also { scenario ->
            scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val context = instrumentation.targetContext
        assertTrue("Use only the isolated synthetic test application", context.packageName in setOf(
            "io.mirr.shyniflex.spoilerqa", "io.mirr.shyniflex.renewed.spoilerqa",
            "io.mirr.shyniflex.plex.spoilerqa", "io.mirr.shyniflex.plex.renewed.spoilerqa"))
        assertFalse((context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val keys = setOf("playback_engine", "playback_speed", "picture_settings_v1", "subtitle_vertical")
        val old = keys.associateWith { settings.all[it] }
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val previousServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        Fixture(instrumentation.context.assets.open("media3/picture-perf-1080-h264.mp4").use { it.readBytes() }).use { fixture ->
            try {
                settings.edit().putString("playback_engine", "exo").putFloat("playback_speed", 1.25f)
                    .putString("picture_settings_v1", encodePictureSettings(PictureSettings()))
                    .putBoolean("subtitle_vertical", false).commit()
                sessions.save(fixture.origin, "synthetic-network-account", "합성 검사")
                test(fixture)
                fixture.assertHealthy()
            } finally {
                sessions.clear(fixture.origin)
                encrypted.edit().apply { if (previousServer == null) remove("last_server") else putString("last_server", previousServer) }.commit()
                settings.edit().apply { for ((key, value) in old) when (value) {
                    null -> remove(key); is Boolean -> putBoolean(key, value); is Float -> putFloat(key, value)
                    is Int -> putInt(key, value); is String -> putString(key, value)
                } }.commit()
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NativePlayerActivity, name: String): T =
        NativePlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private class Fixture(private val video: ByteArray) : AutoCloseable {
        private enum class Mode { PRIME, DISCONNECTED, OPEN, FORBIDDEN, TRUNCATED }
        private val mode = AtomicReference(Mode.PRIME)
        private val listener = ServerSocket(0, 24, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
        private val workers = Executors.newFixedThreadPool(8)
        private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
        private val mediaSockets = Collections.synchronizedSet(mutableSetOf<Socket>())
        private val failure = AtomicReference<Throwable?>()
        val mediaRequests = AtomicInteger()
        val failedConnections = AtomicInteger()
        val forbiddenResponses = AtomicInteger()
        val truncatedResponses = AtomicInteger()
        val rangeStarts = CopyOnWriteArrayList<Int>()
        val origin get() = "http://127.0.0.1:${listener.localPort}"
        private val accept = thread(name = "synthetic-network-accept", isDaemon = true) {
            while (!listener.isClosed) try {
                val socket = listener.accept(); sockets += socket
                workers.execute { respond(socket) }
            } catch (_: SocketTimeoutException) { }
            catch (error: SocketException) { if (!listener.isClosed) failure.compareAndSet(null, error) }
            catch (error: Exception) { if (!listener.isClosed) failure.compareAndSet(null, error) }
        }

        fun disconnect() { mode.set(Mode.DISCONNECTED); interruptStreams() }
        fun truncate() { mode.set(Mode.TRUNCATED) }
        fun forbid() { mode.set(Mode.FORBIDDEN); interruptStreams() }
        fun recover() { mode.set(Mode.OPEN) }
        private fun interruptStreams() = synchronized(mediaSockets) {
            mediaSockets.toList().forEach { runCatching { it.setSoLinger(true, 0); it.close() } }
        }
        fun assertHealthy() { failure.get()?.let { throw AssertionError("Synthetic HTTP fixture failed", it) } }

        private fun respond(socket: Socket) {
            var media = false
            try {
                socket.use { connection ->
                    connection.soTimeout = 3_000
                    val input = BufferedInputStream(connection.getInputStream())
                    val request = line(input)?.split(' ') ?: return
                    check(request.size == 3)
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val row = line(input) ?: error("Incomplete synthetic headers")
                        if (row.isEmpty()) break
                        check(headers.size < 64)
                        val colon = row.indexOf(':'); check(colon > 0)
                        headers[row.substring(0, colon).lowercase()] = row.substring(colon + 1).trim()
                    }
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    check(length in 0..65_536)
                    repeat(length) { check(input.read() >= 0) }
                    when (Uri.parse(request[1]).path) {
                        "/stream/$PART" -> {
                            media = true; mediaSockets += connection; mediaRequests.incrementAndGet()
                            stream(connection, request[0], headers["range"])
                        }
                        "/caption.srt" -> bytes(connection, "application/x-subrip", "1\n00:00:00,000 --> 00:00:12,000\n$CAPTION\n".toByteArray())
                        "/playback/progress" -> bytes(connection, "application/json", "{\"ok\":true}".toByteArray())
                        "/libraries/$LIBRARY/media_info/$PART" -> bytes(connection, "application/json", JSONObject()
                            .put("item", JSONObject().put("id", ITEM)).put("markers", JSONArray())
                            .put("parts", JSONArray().put(JSONObject().put("id", PART).put("metadata_item_id", ITEM)
                                .put("file_path", "/synthetic/network/fixture.mp4").put("container", "mp4")
                                .put("video_codec", "h264").put("width", 1920).put("height", 1080).put("duration_ms", DURATION)))
                            .toString().toByteArray())
                        else -> bytes(connection, "application/json", "{}".toByteArray())
                    }
                }
            } catch (error: IOException) { if (!media && !listener.isClosed) failure.compareAndSet(null, error) }
            catch (error: Exception) { if (!listener.isClosed) failure.compareAndSet(null, error) }
            finally { sockets -= socket; mediaSockets -= socket; runCatching { socket.close() } }
        }

        private fun stream(socket: Socket, method: String, range: String?) {
            when (mode.get()) {
                Mode.DISCONNECTED -> { failedConnections.incrementAndGet(); socket.setSoLinger(true, 0); return }
                Mode.FORBIDDEN -> { forbiddenResponses.incrementAndGet(); bytes(socket, "text/plain", byteArrayOf(), "403 Forbidden"); return }
                else -> Unit
            }
            val match = range?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) ?: error("Invalid synthetic Range") }
            val start = match?.groupValues?.get(1)?.toInt() ?: 0
            val end = match?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(video.lastIndex) ?: video.lastIndex
            rangeStarts += start
            if (start !in video.indices || end < start) { bytes(socket, "text/plain", byteArrayOf(), "416 Range Not Satisfiable"); return }
            val output = socket.getOutputStream()
            val contentRange = if (match == null) "" else "Content-Range: bytes $start-$end/${video.size}\r\n"
            output.write(("HTTP/1.1 ${if (match == null) "200 OK" else "206 Partial Content"}\r\n" +
                "Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n" +
                contentRange + "Connection: close\r\n\r\n").toByteArray())
            if (method == "HEAD") { output.flush(); return }
            if (mode.get() == Mode.TRUNCATED) {
                // Graceful EOF with intact headers and deliberately incomplete body.
                output.flush(); truncatedResponses.incrementAndGet(); return
            }
            var position = start
            // Enough for Exo's real startup buffer at 1.25x, but well below the
            // complete 5.4 MB/12s file so a disconnect cannot be hidden by EOF.
            val primeEnd = minOf(end + 1, start + 2_000_000)
            while (position <= end) {
                when (mode.get()) {
                    Mode.TRUNCATED -> { output.flush(); truncatedResponses.incrementAndGet(); return }
                    Mode.DISCONNECTED, Mode.FORBIDDEN -> { socket.setSoLinger(true, 0); return }
                    Mode.PRIME -> if (position >= primeEnd) { Thread.sleep(10); continue }
                    else -> Unit
                }
                val limit = if (mode.get() == Mode.PRIME) minOf(end + 1, primeEnd) else end + 1
                val count = minOf(32_768, limit - position)
                if (count <= 0) continue
                output.write(video, position, count); output.flush(); position += count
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
                if (value < 0) return if (data.size() == 0) null else data.toString("UTF-8").trimEnd('\r')
                if (value == 10) return data.toString("UTF-8").trimEnd('\r')
                data.write(value)
            }
            error("Synthetic header too long")
        }
        override fun close() {
            listener.close()
            synchronized(sockets) { sockets.toList().forEach { runCatching { it.close() } } }
            workers.shutdownNow(); accept.join(1_000)
        }
    }

    companion object {
        private const val ITEM = 11
        private const val LIBRARY = 5
        private const val VIEW = 17
        private const val PART = 77
        private const val CAPTION_ID = 787
        private const val CAPTION = "Network recovery caption"
        private const val DURATION = 12_000L
        private val NETWORK_ERRORS = setOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
    }
}
