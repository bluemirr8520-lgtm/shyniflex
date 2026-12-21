package io.mirr.shynigsy.player

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.player.mpv.MpvPlaybackProfile
import io.mirr.shynigsy.player.mpv.MpvPlayer
import `is`.xyz.mpv.MPVLib
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Compare native routes in fresh instances. "auto" goes through the production MPV player.
 * Optional fixture is a synthetic file name under the debug app's files/ directory.
 * Use -e modes retry -e fixture uhd.mkv -e seconds 6 to isolate the HEVC Surface method.
 */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class TabletUhdPlaybackTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private fun report(line: String) {
        Log.i("TabletUhdQA", line)
        instrumentation.sendStatus(2, Bundle().apply { putString("tablet_uhd", line) })
    }

    @Test fun compareRoutes() {
        val ctx = instrumentation.targetContext
        check(ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val name = args.getString("fixture")
        val file = if (name == null) {
            File.createTempFile("uhd-", ".mkv", ctx.cacheDir).also { target ->
                instrumentation.context.assets.open("media3/hdr-korean-subrip.mkv").use { input ->
                    target.outputStream().use { input.copyTo(it) }
                }
            }
        } else {
            require(name.matches(Regex("[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,127}")))
            File(ctx.filesDir, name).canonicalFile.also { require(it.parentFile == ctx.filesDir.canonicalFile) }
        }
        val failures = mutableListOf<String>()
        try {
            require(file.isFile && file.length() > 0) { "Missing synthetic fixture under files/" }
            args.getString("modes", "auto").split(',').forEachIndexed { index, mode ->
                require(mode in setOf("copy", "gpu", "embed", "auto", "sw", "retry"))
                val label = "run=${index + 1} mode=$mode"
                report("$label start")
                if (!runRoute(file, mode, label)) failures += mode
            }
        } finally {
            if (name == null) file.delete()
        }
        assertTrue("No sustained, visible playback in $failures", failures.isEmpty())
    }

    private fun runRoute(file: File, mode: String, label: String): Boolean {
        var healthy = false
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var view: PlayerView
            lateinit var surface: SurfaceView
            var player: MpvPlayer? = null
            var native = false
            var attached = false
            try {
                scenario.onActivity { activity ->
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    view = PlayerView(activity).apply { useController = false }
                    activity.setContentView(view)
                    surface = view.videoSurfaceView as SurfaceView
                }
                val deadline = SystemClock.elapsedRealtime() + 5_000
                while (!surface.holder.surface.isValid && SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
                check(surface.holder.surface.isValid)
                val started = SystemClock.elapsedRealtime()
                scenario.onActivity { activity ->
                    if (mode == "auto") {
                        val active = MpvPlayer(activity)
                        player = active
                        active.volume = 0f
                        active.setAudioAttributes(AudioAttributes.DEFAULT, false)
                        active.nativeSubtitleVisibility = false
                        active.setVideoLayout(true, false, 1f)
                        view.player = active
                        active.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                        active.prepare()
                        active.play()
                    } else {
                        val vo = if (mode == "embed") "mediacodec_embed" else "gpu"
                        val profile = MpvPlaybackProfile.forDevice(activity)
                        val hw = when (mode) {
                            "copy" -> "mediacodec-copy"
                            "retry" -> profile.hardwareDecoder.split(',').single { it.startsWith("hevc_") }
                            "sw" -> "no"
                            else -> "mediacodec"
                        }
                        MPVLib.create(activity.applicationContext)
                        val options = profile.mpvOptions().toMutableMap()
                        options.putAll(mapOf("config" to "no", "load-scripts" to "no", "ytdl" to "no",
                            "msg-level" to "all=no", "terminal" to "no", "idle" to "yes",
                            "keep-open" to "always", "vo" to "null", "gpu-context" to "android",
                            "opengl-es" to "yes", "ao" to "audiotrack,opensles", "volume" to "0",
                            "sub-auto" to "no", "sub-visibility" to "no", "hwdec" to hw))
                        if (mode == "gpu") args.getString("interop")?.let { options["gpu-hwdec-interop"] = it }
                        args.getString("checkProfile")?.let { options["vd-lavc-check-hw-profile"] = it }
                        options.forEach { (key, value) ->
                            val code = MPVLib.setOptionString(key, value)
                            if (code < 0) Log.w("TabletUhdQA", "$label option=$key error=$code")
                        }
                        MPVLib.init()
                        native = true
                        MPVLib.attachSurface(surface.holder.surface)
                        attached = true
                        MPVLib.setPropertyString("vo", vo)
                        MPVLib.setPropertyBoolean("force-window", true)
                        MPVLib.setPropertyString("android-surface-size", "${surface.width}x${surface.height}")
                        MPVLib.command(arrayOf("loadfile", file.path, "replace"))
                    }
                }
                healthy = measure(scenario, surface, label, started, mode == "retry")
            } finally {
                scenario.onActivity {
                    view.player = null
                    player?.release()
                    if (native) {
                        if (attached) {
                            MPVLib.setPropertyString("vo", "null")
                            MPVLib.setPropertyBoolean("force-window", false)
                            MPVLib.detachSurface()
                        }
                        MPVLib.destroy()
                    }
                }
            }
        }
        return healthy
    }

    private fun measure(scenario: ActivityScenario<ComponentActivity>, surface: SurfaceView,
        label: String, started: Long, requireSurfaceDecoder: Boolean): Boolean {
        val warmup = args.getString("warmupMs")?.toLong()?.coerceIn(0, 10_000) ?: 1_100L
        val duration = (args.getString("seconds")?.toLong()?.coerceIn(1, 60) ?: 6L) * 1000
        var first = 0L
        var begin = 0L
        var initial = 0.0
        var position = 0.0
        var maxSync = 0.0
        var voDrops = 0
        var decoderDrops = 0
        var details = ""
        var configured = false
        var surfaceDecoder = false
        var ended = false
        var now: Long
        do {
            scenario.onActivity {
                configured = MPVLib.getPropertyBoolean("vo-configured") == true
                position = MPVLib.getPropertyDouble("time-pos") ?: 0.0
                ended = MPVLib.getPropertyBoolean("eof-reached") == true
                if (begin != 0L) maxSync = maxOf(maxSync, kotlin.math.abs(MPVLib.getPropertyDouble("avsync") ?: 0.0))
            }
            now = SystemClock.elapsedRealtime()
            if (first == 0L && configured && position > 0.0) first = now
            if (begin == 0L && first > 0 && now - first >= warmup) {
                begin = now
                initial = position
                scenario.onActivity {
                    voDrops = MPVLib.getPropertyInt("frame-drop-count") ?: 0
                    decoderDrops = MPVLib.getPropertyInt("decoder-frame-drop-count") ?: 0
                }
            }
            if (ended || (begin != 0L && now - begin >= duration) || (first == 0L && now - started >= 10_000)) break
            Thread.sleep(120)
        } while (true)
        val elapsed = if (begin == 0L) 0L else now - begin
        val advance = position - initial
        scenario.onActivity {
            fun p(key: String) = MPVLib.getPropertyString(key)
            val drops = MPVLib.getPropertyInt("frame-drop-count")
            val skipped = MPVLib.getPropertyInt("decoder-frame-drop-count")
            val fps = MPVLib.getPropertyDouble("container-fps")
            val estimate = if (elapsed > 0 && fps != null && drops != null && skipped != null)
                (advance * fps - (drops - voDrops) - (skipped - decoderDrops)) * 1000 / elapsed else null
            val decoder = p("hwdec-current")
            surfaceDecoder = decoder == "mediacodec"
            details = "vo=${p("current-vo")} hw=$decoder dv=${p("current-tracks/video/dolby-vision-profile")} " +
                "size=${p("video-params/w")}x${p("video-params/h")} pix=${p("video-params/pixelformat")} " +
                "gamma=${p("video-params/gamma")} prim=${p("video-params/primaries")} matrix=${p("video-params/colormatrix")} " +
                "sourceFps=$fps filterFps=${p("estimated-vf-fps")} estimatedFps=${estimate?.let(::fmt)} " +
                "voDrops=$drops decoderDrops=$skipped maxAvSync=${fmt(maxSync)}"
        }
        val peak = if (configured) sample(surface) else -1
        val healthy = elapsed >= duration * 0.8 && advance > 0.5 && peak > 8 &&
            (!requireSurfaceDecoder || surfaceDecoder)
        report("$label $details configured=$configured firstMs=${if (first > 0) first-started else -1} " +
            "elapsedMs=$elapsed start=${fmt(initial)} end=${fmt(position)} peak=$peak ended=$ended visibleProgress=$healthy")
        return healthy
    }

    private fun fmt(value: Double) = String.format(Locale.ROOT, "%.3f", value)

    private fun sample(surface: SurfaceView): Int {
        val frame = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        var status = -1
        PixelCopy.request(surface, frame, { status = it; done.countDown() }, Handler(Looper.getMainLooper()))
        if (!done.await(2, TimeUnit.SECONDS)) return -1
        try {
            if (status != PixelCopy.SUCCESS) return -status
            val pixels = IntArray(frame.width * frame.height)
            frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
            return pixels.maxOf { maxOf(it and 255, (it ushr 8) and 255, (it ushr 16) and 255) }
        } finally { frame.recycle() }
    }
}
