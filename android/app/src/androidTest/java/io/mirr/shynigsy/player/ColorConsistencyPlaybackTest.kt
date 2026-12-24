package io.mirr.shynigsy.player

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.WindowManager
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.mpv.MpvPlayer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/** Real decoder/surface tests, restricted to isolated QA packages and generated loopback video. */
@RunWith(AndroidJUnit4::class)
class ColorConsistencyPlaybackTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun exoCompletesAutomaticMatchingWithoutReplacingThePlayerOrSeeking() = verifyPlayback("exo")

    @Test fun mpvCompletesAutomaticMatchingWithoutReplacingThePlayerOrSeeking() = verifyPlayback("mpv")

    @Test fun openPanelShowsMatchingAndCanReanalyzeWhilePlaying() = verifyPlayback("mpv", openPanel = true)

    private fun verifyPlayback(engine: String, openPanel: Boolean = false) = withFixture(engine) { fixture, preferences ->
        val launchedAt = SystemClock.elapsedRealtime()
        launch(fixture).use { scenario ->
            await(scenario, "The selected engine must render the synthetic SDR video") { activity ->
                val active = field<Player?>(activity, "player")
                active?.volume = 0f
                matchesEngine(active, engine) && active!!.isPlaying &&
                    field<Boolean>(activity, "playbackFirstFrameReported") && colorSupport(activity) == null &&
                    (active !is MpvPlayer || active.colorMatchingReady())
            }
            val firstFrameMs = SystemClock.elapsedRealtime() - launchedAt
            lateinit var initial: Player
            var initialPosition = 0L
            var previousPosition = 0L
            var droppedBefore = -1
            scenario.onActivity { activity ->
                initial = field(activity, "player")
                initialPosition = initial.currentPosition
                previousPosition = initialPosition
                assertEquals(DEVICE, field<ColorConsistencySettings>(activity, "colorSettings").effectiveDevice())
                assertNull(initial.playerError)
                if (initial is ExoPlayer) {
                    val effect = field<ExoPictureEffect?>(activity, "exoPictureEffect")
                    assertNotNull("Device matching must use the real Exo color graph", effect)
                    assertArrayEquals(deviceColorMatrix(DEVICE), effect!!.getMatrix(0, false), .00001f)
                    (initial as ExoPlayer).videoDecoderCounters?.also { it.ensureUpdated(); droppedBefore = it.droppedBufferCount }
                } else {
                    assertTrue("MPV must finish installing the device shader", (initial as MpvPlayer).colorMatchingReady())
                }
            }
            val before = pixels(scenario)
            assertTrue("The video surface must contain visible synthetic pixels", before.visible > 40)
            assertTrue("Positive temperature must warm neutral reference pixels on the video surface", before.neutralWarmth > 2.0)
            if (openPanel) scenario.onActivity { activity ->
                activity.javaClass.getDeclaredMethod("showColorConsistency").apply { isAccessible = true }.invoke(activity)
                val panel = field<ColorConsistencyDialog>(activity, "colorDialog")
                assertTrue(panel.dialog.isShowing)
                assertTrue(panel.dialog.window!!.decorView.findViewWithTag<android.view.View>("color-reanalyze").performClick())
            }
            var lowestBufferedMs = Long.MAX_VALUE
            await(scenario, "Three useful samples must complete one bounded color adjustment", 35_000) { activity ->
                val active = field<Player>(activity, "player")
                assertSame("Matching must never replace the selected decoder", initial, active)
                assertTrue("Matching must not reset or seek playback", active.currentPosition >= previousPosition - 100)
                previousPosition = active.currentPosition
                lowestBufferedMs = minOf(lowestBufferedMs, active.totalBufferedDuration)
                field<VideoColorMatchProgress?>(activity, "colorProgress")?.complete == true
            }
            val completedMs = SystemClock.elapsedRealtime() - launchedAt
            var finalPosition = 0L
            var droppedAfter = -1
            lateinit var completed: VideoColorMatchProgress
            scenario.onActivity { activity ->
                val active = field<Player>(activity, "player")
                completed = requireNotNull(field<VideoColorMatchProgress?>(activity, "colorProgress"))
                assertFalse("The gray/color bars provide enough useful samples", completed.insufficient)
                assertEquals(3, completed.acceptedSamples)
                assertTrue(completed.attempts in 3..8)
                assertTrue("The rich SMPTE fixture should receive mild saturation reduction", completed.adjustment.saturation < 0)
                assertTrue(abs(completed.adjustment.brightness) <= 6)
                assertEquals(0, completed.adjustment.contrast)
                assertTrue(abs(completed.adjustment.saturation) <= 12)
                assertNull("Sampling must stop once its result is applied", field<VideoColorSampler?>(activity, "colorSampler"))
                assertSame(initial, active)
                assertNull(active.playerError)
                assertTrue(active.isPlaying)
                finalPosition = active.currentPosition
                if (openPanel) {
                    val panel = field<ColorConsistencyDialog>(activity, "colorDialog")
                    assertTrue(panel.dialog.isShowing)
                    assertNotNull(completed.levels)
                    assertTrue(finalPosition > initialPosition + 500)
                } else assertTrue(finalPosition > initialPosition + 5_000)
                assertEquals(engine, preferences.getString("playback_engine", null))
                assertEquals(ColorConsistencySettings(2, true, DEVICE), ColorConsistencyStore(preferences).read())
                assertEquals(PictureSettings(), PictureSettingsStore(preferences).readCurrent())
                (active as? ExoPlayer)?.videoDecoderCounters?.also { it.ensureUpdated(); droppedAfter = it.droppedBufferCount }
            }
            val after = pixels(scenario)
            assertTrue("Video must remain visible after the update", after.visible > 40)
            assertTrue("Automatic color matching must change actual pixels", after.meanChroma < before.meanChroma - 1.0)
            await(scenario, "The same player must continue advancing after matching") { activity ->
                val active = field<Player>(activity, "player")
                assertSame(initial, active)
                assertEquals(completed, field<VideoColorMatchProgress?>(activity, "colorProgress"))
                active.currentPosition > finalPosition + 500
            }
            // Record performance without inventing a device-independent dropped-frame threshold.
            Log.i("ColorConsistencyQA", JSONObject().put("engine", engine).put("firstFrameMs", firstFrameMs)
                .put("matchingCompleteMs", completedMs).put("positionAdvancedMs", finalPosition - initialPosition)
                .put("droppedBefore", droppedBefore).put("droppedAfter", droppedAfter)
                .put("lowestBufferedMs", lowestBufferedMs).put("attempts", completed.attempts).toString())
        }
    }

    @Test fun pausedPlaybackDoesNotAnalyzeAndStoppedSamplerCannotDeliverLateResults() = withFixture("exo") { fixture, _ ->
        launch(fixture).use { scenario ->
            await(scenario, "Synthetic Exo playback must start before pause") { activity ->
                val active = field<Player?>(activity, "player")
                active?.volume = 0f
                if (active is ExoPlayer && active.isPlaying && field<Boolean>(activity, "playbackFirstFrameReported")) {
                    active.pause(); true
                } else false
            }
            var pausePosition = 0L
            scenario.onActivity { pausePosition = field<Player>(it, "player").currentPosition }
            Thread.sleep(5_000)
            lateinit var customSampler: VideoColorSampler
            val callbacks = AtomicInteger()
            scenario.onActivity { activity ->
                val active = field<Player>(activity, "player")
                assertFalse(active.isPlaying)
                assertTrue(abs(active.currentPosition - pausePosition) < 200)
                assertNull("A paused movie must not be sampled", field<VideoColorMatchProgress?>(activity, "colorProgress"))
                assertNull(field<VideoColorSampler?>(activity, "colorSampler"))
                val surface = field<PlayerView>(activity, "playerView").videoSurfaceView as SurfaceView
                customSampler = VideoColorSampler(Handler(Looper.getMainLooper()), 2, DEVICE,
                    surface = { surface }, canSample = { true }, onProgress = { callbacks.incrementAndGet() })
                customSampler.start()
                customSampler.stop()
                active.play()
            }
            Thread.sleep(4_300)
            assertEquals("A stopped sampler must not deliver a delayed copy result", 0, callbacks.get())
            lateinit var activeSampler: VideoColorSampler
            await(scenario, "Resuming must create a fresh sampler") { activity ->
                val sampler = field<VideoColorSampler?>(activity, "colorSampler")
                if (sampler != null) { activeSampler = sampler; true } else false
            }
            scenario.close()
            assertTrue("Closing playback must stop the sampler", privateField<Boolean>(activeSampler, "closed"))
        }
    }

    private fun launch(fixture: Fixture): ActivityScenario<NativePlayerActivity> {
        val item = MediaItem(ITEM, LIBRARY, "합성 색감 검사", "movie", durationMs = DURATION,
            viewItemId = ITEM, playbackPartId = PART)
        val spec = PlaybackSpec(item.title, "${fixture.origin}/stream/$PART", itemId = ITEM,
            libraryId = LIBRARY, partId = PART, viewItemId = ITEM, durationMs = DURATION,
            sessionId = "color-synthetic-session", progressToken = "color-synthetic-progress", sourceItem = item,
            subtitlesPending = false)
        return ActivityScenario.launch<NativePlayerActivity>(Intent(instrumentation.targetContext, NativePlayerActivity::class.java)
            .putExtra("server", fixture.origin).putExtra("spec", spec.toJson())).also { scenario ->
            scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
    }

    private fun withFixture(engine: String, action: (Fixture, SharedPreferences) -> Unit) {
        val context = instrumentation.targetContext
        assertTrue("Only isolated QA applications may run generated fixtures", context.packageName in setOf(
            "io.mirr.shyniflex.renewed.spoilerqa", "io.mirr.shyniflex.plex.renewed.spoilerqa"))
        assertFalse("Unlock the test device", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val preferences = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val saved = HashMap(preferences.all)
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val lastServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        Fixture(longSyntheticVideo(context)).use { fixture ->
            try {
                preferences.edit().putString("playback_engine", engine).putFloat("playback_speed", 1f)
                    .putBoolean("continuous_playback", false).putBoolean("language_study_auto_open", false)
                    .putInt("resize_mode", 0).putFloat("resize_scale", 1f)
                    .putString("picture_settings_v1", encodePictureSettings(PictureSettings()))
                    .commit()
                ColorConsistencyStore(preferences).write(ColorConsistencySettings(2, true, DEVICE))
                sessions.save(fixture.origin, "synthetic-color-token", "합성 색감 검사")
                action(fixture, preferences)
                fixture.assertHealthy()
            } finally {
                sessions.clear(fixture.origin)
                encrypted.edit().apply { if (lastServer == null) remove("last_server") else putString("last_server", lastServer) }.commit()
                restore(preferences, saved)
            }
        }
    }

    /** Remux only the existing generated video track with slower timestamps; no external codec or downloaded media. */
    private fun longSyntheticVideo(context: Context): ByteArray {
        val source = instrumentation.context.assets.open("media3/picture-static-h264.mp4").use { it.readBytes() }
        val sha = MessageDigest.getInstance("SHA-256").digest(source).joinToString("") { "%02x".format(it) }
        assertEquals("Expected generated SMPTE asset", "d1b145f1b50adb29e8653b079a70c2249e4ece32aba0100ad9d5194efc2bbb9d", sha)
        val input = File.createTempFile("color-qa-source-", ".mp4", context.cacheDir)
        val output = File.createTempFile("color-qa-video-", ".mp4", context.cacheDir)
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            input.writeBytes(source)
            extractor.setDataSource(input.absolutePath)
            val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track).apply {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setLong(MediaFormat.KEY_DURATION, DURATION * 1_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 3)
            }
            val writer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = writer
            val outputTrack = writer.addTrack(format)
            writer.start(); started = true
            val bytes = ByteBuffer.allocateDirect(1_048_576)
            val info = MediaCodec.BufferInfo()
            while (true) {
                bytes.clear()
                val size = extractor.readSampleData(bytes, 0)
                if (size < 0) break
                info.set(0, size, extractor.sampleTime * 8,
                    if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                writer.writeSampleData(outputTrack, bytes, info)
                extractor.advance()
            }
            writer.stop(); started = false
            return output.readBytes()
        } finally {
            if (started) runCatching { muxer?.stop() }
            muxer?.release(); extractor.release()
            input.delete(); output.delete()
        }
    }

    private fun await(scenario: ActivityScenario<NativePlayerActivity>, message: String, timeout: Long = 15_000,
        predicate: (NativePlayerActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        var diagnostic = "not sampled"
        while (SystemClock.elapsedRealtime() < deadline) {
            var done = false
            scenario.onActivity { activity ->
                val active = field<Player?>(activity, "player")
                val progress = field<VideoColorMatchProgress?>(activity, "colorProgress")
                diagnostic = "engine=${active?.javaClass?.simpleName}, state=${active?.playbackState}, " +
                    "position=${active?.currentPosition}, error=${active?.playerError?.errorCode}, " +
                    "samples=${progress?.acceptedSamples}, attempts=${progress?.attempts}, support=${colorSupport(activity)}"
                assertNull("$message; $diagnostic", active?.playerError)
                done = predicate(activity)
            }
            if (done) return
            Thread.sleep(35)
        }
        fail("$message; $diagnostic")
    }

    private data class PixelSummary(val visible: Int, val meanChroma: Double, val neutralWarmth: Double)
    private fun pixels(scenario: ActivityScenario<NativePlayerActivity>): PixelSummary {
        val bitmap = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
        val copied = CountDownLatch(1)
        val status = AtomicInteger(-1)
        try {
            scenario.onActivity { activity ->
                val surface = field<PlayerView>(activity, "playerView").videoSurfaceView as SurfaceView
                PixelCopy.request(surface, bitmap, { value -> status.set(value); copied.countDown() }, Handler(Looper.getMainLooper()))
            }
            assertTrue("The synthetic video surface copy must complete", copied.await(5, TimeUnit.SECONDS))
            assertEquals(PixelCopy.SUCCESS, status.get())
            var count = 0; var chroma = 0.0; var neutralCount = 0; var warmth = 0.0
            for (y in 5 until 80 step 3) for (x in 3 until 157 step 3) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel); val g = Color.green(pixel); val b = Color.blue(pixel)
                val high = maxOf(r, g, b); val low = minOf(r, g, b)
                if (high <= 20) continue
                count++; chroma += high - low
                if (low in 80..230 && high - low < 40) { neutralCount++; warmth += r - b }
            }
            assertTrue("Reference neutral patches must remain visible", neutralCount > 5)
            return PixelSummary(count, chroma / maxOf(count, 1), warmth / neutralCount)
        } finally { bitmap.recycle() }
    }

    private fun colorSupport(activity: NativePlayerActivity): String? = NativePlayerActivity::class.java
        .getDeclaredMethod("colorSupportNote").apply { isAccessible = true }.invoke(activity) as? String

    private fun matchesEngine(player: Player?, engine: String) = if (engine == "exo") player is ExoPlayer else player is MpvPlayer

    @Suppress("UNCHECKED_CAST")
    private fun <T> privateField(owner: Any, name: String): T = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner) as T
    private fun <T> field(activity: NativePlayerActivity, name: String): T = privateField(activity, name)

    private fun restore(preferences: SharedPreferences, saved: Map<String, *>) {
        preferences.edit().clear().apply { saved.forEach { (key, value) -> when (value) {
            is Boolean -> putBoolean(key, value); is Int -> putInt(key, value); is Long -> putLong(key, value)
            is Float -> putFloat(key, value); is String -> putString(key, value)
            is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
        } } }.commit()
    }

    private class Fixture(private val video: ByteArray) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
        private val workers = Executors.newFixedThreadPool(4) { job -> Thread(job, "color-qa-http").apply { isDaemon = true } }
        private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
        private val failure = AtomicReference<Throwable?>()
        val origin get() = "http://127.0.0.1:${server.localPort}"
        private val listener = thread(name = "color-qa-loopback", isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); sockets += socket; workers.execute { respond(socket) }
            } catch (_: SocketTimeoutException) { }
            catch (error: SocketException) { if (!server.isClosed) failure.compareAndSet(null, error) }
        }
        fun assertHealthy() { assertNull("Synthetic fixture failure=${failure.get()?.javaClass?.simpleName}", failure.get()) }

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
                    val length = headers["content-length"]?.toInt() ?: 0
                    check(length in 0..65_536); repeat(length) { check(input.read() >= 0) }
                    when (Uri.parse(request[1]).path) {
                        "/stream/$PART" -> { media = true; stream(connection, request[0], headers["range"]) }
                        "/subtitles/$PART" -> json(connection, JSONArray())
                        "/libraries/$LIBRARY/media_info/$PART" -> json(connection, JSONObject().put("item", JSONObject().put("id", ITEM))
                            .put("markers", JSONArray()).put("parts", JSONArray().put(JSONObject().put("id", PART).put("metadata_item_id", ITEM)
                                .put("file_path", "/synthetic/color-bars.mp4").put("container", "mp4").put("video_codec", "h264")
                                .put("video_bit_depth", 8).put("hdr_format", "sdr").put("width", 160).put("height", 90)
                                .put("fps", 3).put("subtitles", JSONArray()))))
                        "/library/metadata/$ITEM" -> json(connection, plexMetadata())
                        "/libraries/$LIBRARY/movies" -> json(connection, JSONArray())
                        else -> json(connection, JSONObject().put("ok", true))
                    }
                }
            } catch (error: SocketException) { if (!media && !server.isClosed) failure.compareAndSet(null, error) }
            catch (error: Throwable) { if (!server.isClosed) failure.compareAndSet(null, error) }
            finally { sockets -= socket }
        }

        private fun plexMetadata(): JSONObject {
            val stream = JSONObject().put("id", 1).put("streamType", 1).put("codec", "h264")
                .put("bitDepth", 8).put("width", 160).put("height", 90)
            val part = JSONObject().put("id", PART).put("key", "/stream/$PART")
                .put("duration", DURATION).put("container", "mp4").put("Stream", JSONArray().put(stream))
            val media = JSONObject().put("id", 1).put("videoCodec", "h264").put("container", "mp4")
                .put("width", 160).put("height", 90).put("Part", JSONArray().put(part))
            val item = JSONObject().put("ratingKey", ITEM.toString()).put("type", "movie").put("title", "Synthetic color")
                .put("duration", DURATION).put("Media", JSONArray().put(media))
            return JSONObject().put("MediaContainer", JSONObject().put("Metadata", JSONArray().put(item)))
        }

        private fun stream(socket: Socket, method: String, rangeHeader: String?) {
            val range = rangeHeader?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) ?: error("Invalid range") }
            val start = range?.groupValues?.get(1)?.toInt() ?: 0
            val end = range?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(video.lastIndex) ?: video.lastIndex
            val output = socket.getOutputStream()
            if (start !in video.indices || end < start) {
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\nContent-Range: bytes */${video.size}\r\nConnection: close\r\n\r\n".toByteArray()); return
            }
            val contentRange = if (range == null) "" else "Content-Range: bytes $start-$end/${video.size}\r\n"
            output.write("HTTP/1.1 ${if (range == null) "200 OK" else "206 Partial Content"}\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n${contentRange}Connection: close\r\n\r\n".toByteArray())
            if (method != "HEAD") output.write(video, start, end - start + 1)
            output.flush()
        }
        private fun json(socket: Socket, value: Any) {
            val bytes = value.toString().toByteArray()
            socket.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(bytes); flush()
            }
        }
        private fun line(input: BufferedInputStream): String? {
            val result = ByteArrayOutputStream()
            while (result.size() < 8_192) {
                val byte = input.read()
                if (byte < 0) return if (result.size() == 0) null else error("Incomplete request")
                if (byte == 10) return result.toString("US-ASCII").trimEnd('\r')
                result.write(byte)
            }
            error("Oversized request")
        }
        override fun close() {
            server.close(); synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
            listener.join(1_000); workers.shutdownNow(); workers.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    private companion object {
        const val ITEM = 9011; const val LIBRARY = 905; const val PART = 9077
        const val DURATION = 48_000L
        val DEVICE = DeviceColorCalibration(temperature = 12, tint = -6)
    }
}
