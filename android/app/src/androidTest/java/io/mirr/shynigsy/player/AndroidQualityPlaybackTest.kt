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
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.mpv.MpvPlayer
import `is`.xyz.mpv.MPVLib
import java.io.File
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.concurrent.thread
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

    @Test fun firstNativeLaunchEnablesSmoothPlaybackButLaterOriginalChoiceIsRetained() {
        val context = instrumentation.targetContext
        assertTrue("Synthetic migration test requires the isolated QA app", context.packageName.endsWith(".spoilerqa"))
        assertFalse("Unlock the device first", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        val preferences = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val saved = HashMap(preferences.all)
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val fixture = if (context.packageName.contains(".plex.")) QualityFixture(
            instrumentation.context.assets.open("media3/gesture-av.mp4").use { it.readBytes() }) else null
        val server = fixture?.origin ?: "https://smooth-migration-test.invalid"
        val previousSession = encrypted.getString(server, null)
        val previousServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        val clip = File.createTempFile("smooth-migration-", ".mp4", context.cacheDir)
        val initial = PictureSettings(brightness = 6, contrast = 4, saturation = -5,
            libraryShaderId = "plezy/anime4k_fast_modeA", shaderRealtime = false)
        try {
            instrumentation.context.assets.open("media3/gesture-av.mp4").use { source ->
                clip.outputStream().use { target -> source.copyTo(target) }
            }
            preferences.edit().putString("playback_engine", "mpv").putFloat("playback_speed", 1f)
                .putString("picture_settings_v1", encodePictureSettings(initial)).remove("picture_selected_preset_v1")
                .putBoolean("picture_plezy_default_migrated_v1", true).remove("picture_smooth_playback_migrated_v1")
                .putBoolean("continuous_playback", false).putBoolean("audio_passthrough", false)
                .putInt("resize_mode", 0).putFloat("resize_scale", 1f).remove("color_consistency_v1").commit()
            sessions.save(server, "synthetic-migration-token", "합성 초기 설정 검사")
            val item = MediaItem(1, 1, "합성 초기 설정 검사", "movie", durationMs = 6_000, viewItemId = 1, playbackPartId = 1)
            val spec = PlaybackSpec(item.title, fixture?.let { "${it.origin}/library/parts/1/fixture.mp4" } ?: Uri.fromFile(clip).toString(),
                itemId = 1, libraryId = 1, partId = 1, viewItemId = 1, resumeMs = 1_000, durationMs = 6_000,
                decision = "direct_play", sourceItem = item, sourceContainer = "mp4", sourceVideoCodec = "h264",
                sessionId = "synthetic-migration-session", subtitlesPending = false)
            val intent = Intent(context, NativePlayerActivity::class.java).putExtra("server", server).putExtra("spec", spec.toJson())
            fun verify(scenario: ActivityScenario<NativePlayerActivity>, realtime: Boolean) {
                await(scenario, "Native launch must use the requested original/light path and preserve the shader and colors") { activity ->
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val active = field<Player?>(activity, "player") as? MpvPlayer ?: return@await false
                    active.volume = 0f
                    if (active.playbackState != Player.STATE_READY || !field<Boolean>(activity, "playbackFirstFrameReported")) return@await false
                    active.pause()
                    assertEquals(initial.copy(shaderRealtime = realtime), field<PictureSettings>(activity, "pictureSettings"))
                    val expected = if (realtime) listOf(io.mirr.shynigsy.player.mpv.realtimeShaderSource(requireNotNull(initial.libraryShaderId)).toByteArray())
                        else requireNotNull(BundledShaderCatalog.from(activity).find(initial.libraryShaderId)).assetPaths.map {
                            activity.assets.open(it).use { source -> source.readBytes() }
                        }
                    val paths = MPVLib.getPropertyString("glsl-shaders").orEmpty().split(':').filter(String::isNotBlank)
                    active.usesRealtimeShader == realtime && paths.size == expected.size && paths.zip(expected).all { (path, bytes) ->
                        File(path).takeIf(File::isFile)?.readBytes()?.contentEquals(bytes) == true
                    }
                }
                assertVisibleFrame(scenario)
            }
            ActivityScenario.launchActivityForResult<NativePlayerActivity>(intent).use { first ->
                verify(first, true)
                assertTrue(preferences.getBoolean("picture_smooth_playback_migrated_v1", false))
                assertEquals(initial.copy(shaderRealtime = true), decodePictureSettings(preferences.getString("picture_settings_v1", null)))
                first.onActivity { activity ->
                    invoke(activity, "showPictureSettings")
                    val dialog = field<PictureSettingsDialog>(activity, "pictureDialog").dialog
                    assertTrue(dialog.window!!.decorView.findViewWithTag<View>("picture-shader-realtime").performClick())
                    invoke(activity, "dismissPictureSettings")
                }
                verify(first, false)
            }
            assertEquals(initial, decodePictureSettings(preferences.getString("picture_settings_v1", null)))
            ActivityScenario.launchActivityForResult<NativePlayerActivity>(intent).use { second -> verify(second, false) }
            assertEquals(initial, decodePictureSettings(preferences.getString("picture_settings_v1", null)))
        } finally {
            sessions.clear(server)
            encrypted.edit().apply {
                if (previousSession == null) remove(server) else putString(server, previousSession)
                if (previousServer == null) remove("last_server") else putString("last_server", previousServer)
            }.commit()
            preferences.edit().clear().apply {
                for ((key, value) in saved) when (value) {
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is Long -> putLong(key, value)
                    is Float -> putFloat(key, value)
                    is String -> putString(key, value)
                    is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }.commit()
            clip.delete()
            fixture?.close()
        }
    }

    private fun checkModes(engine: String) {
        val context = instrumentation.targetContext
        assertTrue("Run synthetic playback only in the isolated QA app", context.packageName.endsWith(".spoilerqa"))
        assertFalse("Unlock the device before checking video output",
            (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        val preferences = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val keys = setOf("playback_engine", "playback_speed", "picture_settings_v1", "picture_selected_preset_v1",
            "picture_plezy_default_migrated_v1", "picture_smooth_playback_migrated_v1", "resize_mode", "resize_scale", "subtitle_vertical",
            "audio_passthrough", "continuous_playback", "color_consistency_v1")
        val previous = keys.associateWith { preferences.all[it] }
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val fixture = if (context.packageName.contains(".plex.")) QualityFixture(
            instrumentation.context.assets.open("media3/gesture-av.mp4").use { it.readBytes() }) else null
        val server = fixture?.origin ?: "https://android-quality-test.invalid"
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
                .putBoolean("picture_plezy_default_migrated_v1", true).putBoolean("picture_smooth_playback_migrated_v1", true)
                .putInt("resize_mode", 0).putFloat("resize_scale", 1f)
                .putBoolean("subtitle_vertical", false).putBoolean("audio_passthrough", false)
                .putBoolean("continuous_playback", false).remove("color_consistency_v1").commit()
            sessions.save(server, "synthetic-quality-token", "합성 화질 검사")
            val item = MediaItem(1, 1, "합성 화질 검사", "movie", durationMs = 6_000, viewItemId = 1, playbackPartId = 1)
            val spec = PlaybackSpec(item.title, fixture?.let { "${it.origin}/library/parts/1/fixture.mp4" } ?: Uri.fromFile(clip).toString(),
                itemId = 1, libraryId = 1, partId = 1, viewItemId = 1, resumeMs = 1_000, durationMs = 6_000,
                decision = "direct_play", sourceItem = item, sourceContainer = "mp4", sourceVideoCodec = "h264",
                sessionId = "synthetic-quality-session", subtitlesPending = false)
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
                    await(scenario, "$engine must install $id and retain playback state") { activity ->
                        val active = field<Player?>(activity, "player")
                        if (active == null || active.playbackState != Player.STATE_READY ||
                            !field<Boolean>(activity, "playbackFirstFrameReported")) return@await false
                        assertEquals("Changing quality must retain the selected engine", engine == "mpv", active is MpvPlayer)
                        if (engine == "mpv") assertSame(originalPlayer, active)
                        else if (!field<Boolean>(activity, "exoValidated")) return@await false
                        assertFalse("Changing quality must retain pause", active.playWhenReady)
                        assertTrue("Changing quality must retain position", abs(active.currentPosition - originalPosition) < 500)
                        assertEquals(1f, active.playbackParameters.speed, .001f)
                        if (field<PictureSettings>(activity, "pictureSettings") != expected) return@await false
                        val installed = if (engine == "mpv") {
                            val shader = androidQualityMpvShader(requireNotNull(androidQualityMode(id)))
                            MPVLib.getPropertyString("glsl-shaders").orEmpty().split(':').any { path ->
                                File(path).takeIf { it.isFile }?.readText()?.replace("\r\n", "\n") == shader
                            }
                        } else {
                            field<ExoAndroidQualityEffect?>(activity, "exoQualityEffect")?.mode == androidQualityMode(id)
                        }
                        if (installed) originalPlayer = active
                        installed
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
            fixture?.close()
        }
    }

    private fun await(scenario: ActivityScenario<NativePlayerActivity>, reason: String,
        predicate: (NativePlayerActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            scenario.onActivity { activity ->
                val active = field<Player?>(activity, "player")
                active?.playerError?.let { error ->
                    throw AssertionError("$reason; error code=${error.errorCode}", error)
                }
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

    /** Plex requires a server-relative part URL; every request stays on this loopback fixture. */
    private class QualityFixture(private val video: ByteArray) : AutoCloseable {
        private val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
        private val workers = Executors.newFixedThreadPool(4)
        private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
        val origin get() = "http://127.0.0.1:${listener.localPort}"
        private val accept = thread(name = "quality-loopback", isDaemon = true) {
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
                    if (Uri.parse(request[1]).path == "/library/parts/1/fixture.mp4") {
                        stream(it, request[0], headers["range"])
                    } else {
                        val body = if (Uri.parse(request[1]).path == "/library/metadata/1") METADATA
                            else "{\"ok\":true,\"MediaContainer\":{}}"
                        val bytes = body.toByteArray()
                        it.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes); flush()
                        }
                    }
                }
            } catch (_: IOException) {
                // Playback restarts and test cleanup can cancel in-flight local requests.
            } finally { sockets -= socket }
        }

        private fun stream(socket: Socket, method: String, range: String?) {
            val match = range?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
            val start = match?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val end = match?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(video.lastIndex) ?: video.lastIndex
            if (start !in video.indices || end < start) {
                socket.getOutputStream().apply {
                    write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${video.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    flush()
                }
                return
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

        companion object {
            private val METADATA = """{"MediaContainer":{"Metadata":[{"ratingKey":"1","librarySectionID":"1","type":"movie",
                "title":"Synthetic quality fixture","duration":6000,"Media":[{"container":"mp4","videoCodec":"h264",
                "width":160,"height":90,"Part":[{"id":1,"key":"/library/parts/1/fixture.mp4","container":"mp4","duration":6000,
                "Stream":[{"id":2,"streamType":1,"index":0,"codec":"h264","width":160,"height":90},
                {"id":3,"streamType":2,"index":1,"codec":"aac","channels":2}]}]}]}]}}"""
        }
    }
}
