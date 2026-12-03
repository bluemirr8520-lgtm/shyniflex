package io.mirr.shynigsy.player

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.WindowManager
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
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
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * A measurement runner compatible with the pre-fix 1.0.129 QA APK. Uses only its
 * existing Activity fields and Media3 APIs; there is no production test hook.
 *
 * Six nine-second cases normally take about a minute. Optional instrumentation:
 * benchmarkLabel=baseline|candidate, pictureCase=1080-neutral|4k-spatial, or all.
 * The first three seconds and subsequent six seconds are reported separately.
 * Slow/drop-heavy playback is RECORDED, not failed, so baseline data survives.
 * Only wrong engine, playback errors, no advancing video, or no visible/changing
 * pixels fail after all case reports have been saved. No real account/server.
 */
@RunWith(AndroidJUnit4::class)
class ExoPicturePerformanceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun compareNeutralColorAndSpatialAt1080And4k() {
        val context = instrumentation.targetContext
        assertEquals("Only the isolated synthetic QA package may run", "io.mirr.shyniflex.renewed.spoilerqa", context.packageName)
        assertFalse("Unlock the device first", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val args = InstrumentationRegistry.getArguments()
        val label = args.getString("benchmarkLabel").orEmpty().takeIf { Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,31}").matches(it) } ?: "unlabeled"
        val requested = args.getString("pictureCase") ?: "all"
        val cases = listOf(Source("1080", "media3/picture-perf-1080-h264.mp4", 1920, 1080, "h264", 8),
            Source("4k", "media3/synthetic-4k-hevc-main10.mp4", 3840, 2160, "hevc", 10)).flatMap { source ->
            listOf(Case(source, "neutral", PictureSettings()), Case(source, "color", PictureSettings(8, 2, 2)),
                Case(source, "spatial", PictureSettings(darkNoise = 2, balanced = true)))
        }.filter { requested == "all" || it.id == requested }
        assertTrue("Unknown pictureCase", cases.isNotEmpty())
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val saved = HashMap(settings.all)
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val lastServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        val results = JSONArray()
        val failures = mutableListOf<String>()
        val output = File(context.cacheDir, "exo-picture-performance").apply { mkdirs() }
        try {
            for (case in cases) {
                val bytes = instrumentation.context.assets.open(case.source.asset).use { it.readBytes() }
                Fixture(bytes, case.source).use { fixture ->
                    settings.edit().putString("playback_engine", "exo").putFloat("playback_speed", 1f)
                        .putInt("resize_mode", 0).putFloat("resize_scale", 1f).putBoolean("continuous_playback", false)
                        .putString("picture_settings_v1", encodePictureSettings(case.picture))
                        .remove("picture_selected_preset_v1").commit()
                    sessions.save(fixture.origin, "picture-performance-synthetic", "합성 성능 검사")
                    val result = try { measure(context, fixture, case) } finally { sessions.clear(fixture.origin) }
                    result.put("label", label).put("case", case.id).put("assetSha256", sha256(bytes))
                        .put("assetBytes", bytes.size).put("sourceWidth", case.source.width).put("sourceHeight", case.source.height)
                        .put("sourceCodec", case.source.codec).put("sourceBitDepth", case.source.depth)
                        .put("sourceFps", 24).put("scope", "Synthetic SDR loopback only; excludes WAN, real servers, HDR and DRM")
                    val info = context.packageManager.getPackageInfo(context.packageName, 0)
                    result.put("applicationVersion", info.versionName).put("applicationVersionCode", if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong())
                    result.put("sdk", Build.VERSION.SDK_INT)
                    File(output, "$label-${case.id}.json").writeText(result.toString(2))
                    results.put(result)
                    // Only synthetic labels, numeric counters and closed status codes are logged.
                    Log.i("ExoPicturePerformance", JSONObject().put("label", label).put("case", case.id)
                        .put("firstFrameMs", result.getLong("launchToFirstFrameMs"))
                        .put("initial", result.getJSONObject("initial")).put("steady", result.getJSONObject("steady"))
                        .put("functionalFailures", result.getJSONArray("functionalFailures")).toString())
                    val issues = result.getJSONArray("functionalFailures")
                    if (issues.length() > 0) failures += "${case.id}:${(0 until issues.length()).joinToString(",") { issues.getString(it) }}"
                    fixture.assertHealthy()
                }
            }
        } finally {
            File(output, "$label-summary.json").writeText(JSONObject().put("cases", results).toString(2))
            restore(settings, saved)
            encrypted.edit().apply { if (lastServer == null) remove("last_server") else putString("last_server", lastServer) }.commit()
        }
        assertTrue("Functional failures (performance remains report-only): ${failures.joinToString("; ")}", failures.isEmpty())
    }

    private fun measure(context: Context, fixture: Fixture, case: Case): JSONObject {
        val launchAt = SystemClock.elapsedRealtime()
        val item = MediaItem(ITEM, LIBRARY, "합성 성능 검사", "movie", durationMs = 11_958,
            viewItemId = VIEW_ITEM, playbackPartId = PART)
        val spec = PlaybackSpec(item.title, "${fixture.origin}/stream/$PART?ticket=synthetic", itemId = ITEM,
            libraryId = LIBRARY, partId = PART, viewItemId = VIEW_ITEM, durationMs = 11_958,
            sessionId = "picture-performance-session", progressToken = "picture-performance-context", sourceItem = item,
            subtitlesPending = true)
        val samples = mutableListOf<Sample>()
        val frames = Frames()
        val issues = mutableListOf<String>()
        val firstFrameAt = AtomicLong(-1)
        val firstReadyAt = AtomicLong(-1)
        val states = States()
        var actualWidth = -1
        var actualHeight = -1
        var colorEffectPresent = false
        var spatialEffectPresent = false
        var effectsBypassed = false
        var attached: ExoPlayer? = null
        var firstPixels: IntArray? = null
        var secondPixels: IntArray? = null
        var firstPixelAttempted = false
        var secondPixelAttempted = false
        var pixelCopies = 0
        val thermalStart = thermal(context)
        ActivityScenario.launch<NativePlayerActivity>(Intent(context, NativePlayerActivity::class.java)
            .putExtra("server", fixture.origin).putExtra("spec", spec.toJson())).use { scenario ->
            scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            try {
                while (SystemClock.elapsedRealtime() - launchAt < RUN_MS) {
                    scenario.onActivity { activity ->
                        val active = field<Player?>(activity, "player")
                        if (active != null && active !is ExoPlayer) {
                            if ("wrong_engine" !in issues) issues += "wrong_engine"
                        }
                        if (active is ExoPlayer) {
                            active.volume = 0f
                            if (attached !== active) {
                                if (attached != null) issues += "unexpected_player_replacement"
                                attached = active
                                states.add(SystemClock.elapsedRealtime() - launchAt, active.playbackState)
                                active.addListener(object : Player.Listener {
                                    override fun onPlaybackStateChanged(playbackState: Int) {
                                        val time = SystemClock.elapsedRealtime() - launchAt
                                        states.add(time, playbackState)
                                        if (playbackState == Player.STATE_READY) firstReadyAt.compareAndSet(-1, time)
                                    }
                                    override fun onRenderedFirstFrame() {
                                        firstFrameAt.compareAndSet(-1, SystemClock.elapsedRealtime() - launchAt)
                                    }
                                })
                                active.setVideoFrameMetadataListener { pts, releaseNs, _, _ ->
                                    frames.add(SystemClock.elapsedRealtime() - launchAt, pts, releaseNs)
                                }
                            }
                            val elapsed = SystemClock.elapsedRealtime() - launchAt
                            // Very fast loopback can render before the first Activity probe attaches.
                            if (field<Boolean>(activity, "playbackFirstFrameReported")) firstFrameAt.compareAndSet(-1, elapsed)
                            if (active.playbackState == Player.STATE_READY) firstReadyAt.compareAndSet(-1, elapsed)
                            active.videoFormat?.let { actualWidth = it.width; actualHeight = it.height }
                            colorEffectPresent = field<Any?>(activity, "exoPictureEffect") != null
                            spatialEffectPresent = field<Any?>(activity, "exoNoiseEffect") != null
                            effectsBypassed = field<Any?>(activity, "exoPictureBypassContent") != null
                            active.videoDecoderCounters?.ensureUpdated()
                            val counters = active.videoDecoderCounters
                            samples += Sample(elapsed, active.playbackState, active.currentPosition, active.totalBufferedDuration,
                                active.isPlaying, active.playerError?.errorCode, COUNTERS.associateWith { key ->
                                    counters?.let { runCatching { (it.javaClass.getField(key).get(it) as Number).toLong() }.getOrNull() }
                                })
                        }
                    }
                    val elapsed = SystemClock.elapsedRealtime() - launchAt
                    if (!firstPixelAttempted && elapsed >= 3_200) {
                        firstPixelAttempted = true; firstPixels = pixels(scenario); pixelCopies++
                    }
                    if (!secondPixelAttempted && elapsed >= 7_200) {
                        secondPixelAttempted = true; secondPixels = pixels(scenario); pixelCopies++
                    }
                    Thread.sleep(80)
                }
            } finally {
                scenario.onActivity { activity ->
                    (field<Player?>(activity, "player") as? ExoPlayer)?.let { active ->
                        active.pause()
                        // This runner owns the one metadata listener; no production listener exists.
                        active.setVideoFrameMetadataListener { _, _, _, _ -> }
                    }
                }
            }
        }
        val colored = listOfNotNull(firstPixels, secondPixels).maxOfOrNull { pixels ->
            pixels.count { Color.red(it) > 24 || Color.green(it) > 24 || Color.blue(it) > 24 }
        } ?: 0
        val changed = if (firstPixels != null && secondPixels != null) firstPixels!!.indices.count { i ->
            val a = firstPixels!![i]; val b = secondPixels!![i]
            abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b)) > 12
        } else 0
        if (firstFrameAt.get() < 0) issues += "no_first_frame"
        if (actualWidth != case.source.width || actualHeight != case.source.height) issues += "unexpected_decoded_dimensions"
        if (case.mode == "color" && !colorEffectPresent) issues += "requested_color_not_applied"
        if (case.mode == "spatial" && !spatialEffectPresent) issues += "requested_spatial_not_applied"
        if (case.mode != "neutral" && effectsBypassed) issues += "requested_effects_bypassed"
        if (colored < 20) issues += "no_visible_video_pixels"
        if (changed < 5) issues += "no_changing_video_pixels"
        if ((samples.lastOrNull()?.position ?: 0) - (samples.firstOrNull()?.position ?: 0) < 500) issues += "source_clock_not_advancing"
        if (samples.any { it.error != null }) issues += "playback_error"
        return JSONObject().put("launchToFirstFrameMs", firstFrameAt.get()).put("launchToReadyMs", firstReadyAt.get())
            .put("firstFrameTiming", "Listener event, or first native-first-frame observation when event preceded attachment")
            .put("decodedWidth", actualWidth).put("decodedHeight", actualHeight)
            .put("colorEffectPresent", colorEffectPresent).put("spatialEffectPresent", spatialEffectPresent)
            .put("effectsBypassed", effectsBypassed)
            .put("elapsedMs", SystemClock.elapsedRealtime() - launchAt).put("measurementWindowMs", RUN_MS)
            .put("initial", phase(samples, frames, states, 0, INITIAL_MS))
            .put("steady", phase(samples, frames, states, INITIAL_MS, RUN_MS))
            .put("pixelCopies", pixelCopies).put("coloredSamples", colored).put("changedSamples", changed)
            .put("networkBytesWritten", fixture.bytesWritten.get()).put("networkHoldMs", 0)
            .put("firstHttpMs", fixture.firstGetAt.get().takeIf { it > 0 }?.minus(launchAt) ?: -1)
            .put("lastByteMs", fixture.lastByteAt.get().takeIf { it > 0 }?.minus(launchAt) ?: -1)
            .put("thermalStart", thermalStart).put("thermalEnd", thermal(context))
            .put("functionalFailures", JSONArray(issues.distinct()))
            .put("frameMetricScope", "Exo VideoFrameMetadataListener release timestamps; PixelCopy separately verifies visible changing output")
            .put("samples", JSONArray(samples.map { it.json() }))
    }

    private fun phase(samples: List<Sample>, frames: Frames, states: States, from: Long, to: Long): JSONObject {
        val selected = samples.filter { it.time in from until to }
        val before = samples.lastOrNull { it.time < from }
        val last = selected.lastOrNull()
        val deltas = JSONObject()
        for (key in COUNTERS.filterNot { it == "maxConsecutiveDroppedBufferCount" }) {
            val end = last?.counters?.get(key)
            val begin = if (from == 0L) 0L else before?.counters?.get(key)
            // Video processing offset is signed. A negative value is valid, not unavailable.
            deltas.put(key, if (end != null && begin != null) end - begin else JSONObject.NULL)
        }
        val caches = selected.map { it.cache }.filter { it >= 0 }.sorted()
        return JSONObject().put("fromMs", from).put("toMs", to).put("sampleCount", selected.size)
            .put("buffering", states.summary(from, to))
            .put("cacheMinMs", caches.firstOrNull() ?: -1).put("cacheMedianMs", caches.getOrNull(caches.size / 2) ?: -1)
            .put("cacheLastMs", last?.cache ?: -1).put("positionLastMs", last?.position ?: -1)
            .put("decoderCounterDelta", deltas)
            .put("maxConsecutiveDroppedOverall", last?.counters?.get("maxConsecutiveDroppedBufferCount") ?: JSONObject.NULL)
            .put("frameIntervals", frames.summary(from, to))
    }

    private fun pixels(scenario: ActivityScenario<NativePlayerActivity>): IntArray? {
        val bitmap = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        val status = AtomicReference<Int>()
        scenario.onActivity { activity ->
            val view = field<PlayerView>(activity, "playerView").videoSurfaceView as? SurfaceView
            if (view?.holder?.surface?.isValid != true) done.countDown() else
                PixelCopy.request(view, bitmap, { status.set(it); done.countDown() }, Handler(Looper.getMainLooper()))
        }
        val arrived = done.await(1, TimeUnit.SECONDS)
        if (!arrived) return null // The asynchronous copy may still own the bitmap.
        return try {
            if (status.get() != PixelCopy.SUCCESS) null else {
                val all = IntArray(160 * 90); bitmap.getPixels(all, 0, 160, 0, 0, 160, 90)
                // Sample the interior; avoid aspect-ratio bars and Surface edges.
                (12 until 78 step 3).flatMap { y -> (16 until 144 step 4).map { x -> all[y * 160 + x] } }.toIntArray()
            }
        } finally { bitmap.recycle() }
    }

    private data class Source(val name: String, val asset: String, val width: Int, val height: Int, val codec: String, val depth: Int)
    private data class Case(val source: Source, val mode: String, val picture: PictureSettings) { val id get() = "${source.name}-$mode" }
    private data class Sample(val time: Long, val state: Int, val position: Long, val cache: Long, val playing: Boolean,
        val error: Int?, val counters: Map<String, Long?>) {
        fun json() = JSONObject().put("ms", time).put("state", state).put("positionMs", position).put("cacheMs", cache)
            .put("playing", playing).put("errorCode", error ?: JSONObject.NULL).put("counters", JSONObject(counters))
    }
    private class States {
        private val values = mutableListOf<Pair<Long, Int>>()
        @Synchronized fun add(time: Long, state: Int) {
            if (values.lastOrNull()?.second != state) values += time to state
        }
        @Synchronized fun summary(from: Long, to: Long): JSONObject {
            var duration = 0L
            var count = 0
            for ((index, value) in values.withIndex()) {
                if (value.second != Player.STATE_BUFFERING) continue
                val end = values.getOrNull(index + 1)?.first ?: to
                duration += (minOf(end, to) - maxOf(value.first, from)).coerceAtLeast(0)
                if (value.first in from until to) count++
            }
            return JSONObject().put("durationMs", duration).put("enteredCount", count)
                .put("firstObservedStateMs", values.firstOrNull()?.first ?: -1)
        }
    }
    private class Frames {
        private data class Frame(val time: Long, val pts: Long, val releaseNs: Long)
        private val frames = mutableListOf<Frame>()
        @Synchronized fun add(time: Long, pts: Long, releaseNs: Long) { frames += Frame(time, pts, releaseNs) }
        @Synchronized fun summary(from: Long, to: Long): JSONObject {
            val selected = frames.filter { it.time in from until to }
            val release = selected.filter { it.releaseNs > 0 && it.releaseNs != C.TIME_UNSET }
                .zipWithNext { a, b -> (b.releaseNs - a.releaseNs) / 1_000.0 }.filter { it >= 0 }.sorted()
            val pts = selected.zipWithNext { a, b -> (b.pts - a.pts).toDouble() }.filter { it >= 0 }.sorted()
            fun percentile(values: List<Double>, fraction: Double): Double = if (values.isEmpty()) -1.0 else values[((values.size - 1) * fraction).toInt()]
            return JSONObject().put("metadataCallbacks", selected.size).put("releaseGapP50Us", percentile(release, .5))
                .put("releaseGapP95Us", percentile(release, .95)).put("releaseGapMaxUs", release.lastOrNull() ?: -1)
                .put("releaseGapsOver250Ms", release.count { it > 250_000 }).put("ptsGapP95Us", percentile(pts, .95))
        }
    }

    private class Fixture(private val clip: ByteArray, private val source: Source) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
        private val workers = Executors.newFixedThreadPool(6)
        private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
        private val failure = AtomicReference<Throwable?>()
        val bytesWritten = AtomicLong()
        val firstGetAt = AtomicLong()
        val lastByteAt = AtomicLong()
        val origin get() = "http://127.0.0.1:${server.localPort}"
        private val listener = thread(name = "picture-perf-http", isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); sockets += socket
                workers.execute { respond(socket) }
            } catch (_: SocketTimeoutException) { } catch (e: SocketException) { if (!server.isClosed) failure.compareAndSet(null, e) }
        }
        fun assertHealthy() { assertNull("Synthetic fixture error type=${failure.get()?.javaClass?.simpleName}", failure.get()) }
        private fun respond(socket: Socket) {
            var video = false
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
                        val split = row.indexOf(':'); check(split > 0)
                        headers[row.substring(0, split).lowercase()] = row.substring(split + 1).trim()
                    }
                    val length = headers["content-length"]?.toInt() ?: 0
                    check(length in 0..65_536); repeat(length) { check(input.read() >= 0) }
                    when (Uri.parse(request[1]).path) {
                        "/stream/$PART" -> { video = true; firstGetAt.compareAndSet(0, SystemClock.elapsedRealtime()); stream(connection, request[0], headers["range"]) }
                        "/subtitles/$PART" -> json(connection, JSONArray())
                        "/libraries/$LIBRARY/media_info/$PART" -> json(connection, JSONObject().put("item", JSONObject().put("id", ITEM))
                            .put("markers", JSONArray()).put("parts", JSONArray().put(JSONObject().put("id", PART).put("metadata_item_id", ITEM)
                                .put("file_path", "/synthetic/performance.mp4").put("container", "mp4").put("video_codec", source.codec)
                                .put("video_bit_depth", source.depth).put("hdr_format", "sdr").put("width", source.width).put("height", source.height)
                                .put("fps", 24).put("subtitles", JSONArray()))))
                        "/libraries/$LIBRARY/movies" -> json(connection, JSONArray())
                        "/playback/progress" -> json(connection, JSONObject().put("ok", true))
                        else -> bytes(connection, "{}".toByteArray(), "404 Not Found")
                    }
                }
            } catch (e: SocketException) { if (!video && !server.isClosed) failure.compareAndSet(null, e) }
            catch (e: Throwable) { if (!server.isClosed) failure.compareAndSet(null, e) }
            finally { sockets -= socket }
        }
        private fun stream(socket: Socket, method: String, rangeHeader: String?) {
            val range = rangeHeader?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) ?: error("Invalid synthetic range") }
            val start = range?.groupValues?.get(1)?.toInt() ?: 0
            val end = range?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(clip.lastIndex) ?: clip.lastIndex
            val output = socket.getOutputStream()
            if (start !in clip.indices || end < start) {
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${clip.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return
            }
            val contentRange = if (range == null) "" else "Content-Range: bytes $start-$end/${clip.size}\r\n"
            output.write("HTTP/1.1 ${if (range == null) "200 OK" else "206 Partial Content"}\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n${contentRange}Connection: close\r\n\r\n".toByteArray())
            if (method != "HEAD") {
                var offset = start
                while (offset <= end) {
                    val length = minOf(32_768, end - offset + 1)
                    output.write(clip, offset, length); bytesWritten.addAndGet(length.toLong())
                    lastByteAt.set(SystemClock.elapsedRealtime()); offset += length
                }
            }
            output.flush()
        }
        private fun json(socket: Socket, value: Any) = bytes(socket, value.toString().toByteArray())
        private fun bytes(socket: Socket, data: ByteArray, status: String = "200 OK") {
            socket.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(data); flush()
            }
        }
        private fun line(input: BufferedInputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (bytes.size() < 8_192) {
                val value = input.read()
                if (value < 0) return if (bytes.size() == 0) null else error("Incomplete synthetic request")
                if (value == 10) return bytes.toString("US-ASCII").trimEnd('\r')
                bytes.write(value)
            }
            error("Oversized synthetic request")
        }
        override fun close() {
            server.close(); synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
            listener.join(500); workers.shutdownNow(); workers.awaitTermination(1, TimeUnit.SECONDS)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NativePlayerActivity, name: String): T = NativePlayerActivity::class.java
        .getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
    private fun restore(settings: SharedPreferences, saved: Map<String, *>) {
        settings.edit().clear().apply {
            for ((key, value) in saved) when (value) {
                is Boolean -> putBoolean(key, value); is Int -> putInt(key, value); is Long -> putLong(key, value)
                is Float -> putFloat(key, value); is String -> putString(key, value)
                is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }.commit()
    }
    private fun thermal(context: Context): Int = if (Build.VERSION.SDK_INT >= 29)
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus else -1
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private companion object {
        const val ITEM = 11; const val LIBRARY = 5; const val VIEW_ITEM = 17; const val PART = 77
        const val RUN_MS = 9_000L; const val INITIAL_MS = 3_000L
        val COUNTERS = listOf("renderedOutputBufferCount", "droppedBufferCount", "droppedInputBufferCount",
            "skippedOutputBufferCount", "maxConsecutiveDroppedBufferCount", "droppedToKeyframeCount",
            "totalVideoFrameProcessingOffsetUs", "videoFrameProcessingOffsetCount")
    }
}
