package io.mirr.shynigsy.player.mpv

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.MainActivity
import `is`.xyz.mpv.MPVLib
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class HdrReferenceGridTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun report(value: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("hdr_probe", value) })
    }

    private fun layer(packageName: String): String {
        val dump = instrumentation.uiAutomation.executeShellCommand("dumpsys SurfaceFlinger").use {
            FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText() }
        }
        val block = dump.split(Regex("(?m)(?=^\\* Layer )")).firstOrNull { record ->
            val title = record.lineSequence().firstOrNull().orEmpty()
            title.contains("SurfaceView") && title.contains(packageName) &&
                Regex("buffer: slot=[0-9]+ buffer=0x(?!0(?:\\s|$))[0-9a-fA-F]+").containsMatchIn(record) &&
                (Regex("alpha=([0-9.]+)").find(record)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f) > 0f
        }.orEmpty()
        val space = Regex("dataspace=([^\\s,]+)").find(block)?.groupValues?.get(1)
        val hdr = Regex("(?i)hdr metadata types=([0-9]+)").find(block)?.groupValues?.get(1)
        val output = Regex("colorMode=([A-Za-z0-9_]+)").findAll(dump).map { it.groupValues[1] }.distinct().joinToString("/")
        return "space=$space hdr=$hdr output=$output"
    }

    private fun readGrid(view: SurfaceView): Pair<Int, List<Float>> {
        val target = Bitmap.createBitmap(80, 48, Bitmap.Config.RGBA_F16, false,
            ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB))
        val done = CountDownLatch(1)
        var status = -1
        try {
            PixelCopy.request(view, target, { status = it; done.countDown() }, Handler(Looper.getMainLooper()))
            assertTrue(done.await(3, TimeUnit.SECONDS))
            if (status != PixelCopy.SUCCESS) return status to emptyList()
            val result = ArrayList<Float>()
            for (row in 0..1) for (column in 0..3) {
                val c = target.getColor(10 + column * 20, 12 + row * 24)
                result.add(c.red()); result.add(c.green()); result.add(c.blue())
            }
            return status to result
        } finally { target.recycle() }
    }

    private fun compositorGrid(): List<Int> = instrumentation.uiAutomation.takeScreenshot()?.let { shot ->
        try {
            (0..1).flatMap { row -> (0..3).flatMap { col ->
                val p = shot.getPixel(shot.width * (2*col+1)/8, shot.height * (2*row+1)/4)
                listOf(Color.red(p), Color.green(p), Color.blue(p))
            } }
        } finally { shot.recycle() }
    }.orEmpty()

    @Test fun compareSameDecodedGrid() {
        val ctx = instrumentation.targetContext
        assertEquals("io.mirr.shyniflex.renewed.hdrqa", ctx.packageName)
        val packageInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        report("QA package=${ctx.packageName} version=${packageInfo.versionName} code=${packageInfo.longVersionCode}")
        val file = File(ctx.cacheDir, "reference-grid.mkv")
        instrumentation.context.assets.open("hdrqa/reference-grid.mkv").use { input ->
            file.outputStream().use(input::copyTo)
        }
        val sdr = File(ctx.cacheDir, "gesture-av.mp4")
        instrumentation.context.assets.open("media3/gesture-av.mp4").use { input ->
            sdr.outputStream().use(input::copyTo)
        }
        var exoPixels = emptyList<Float>()
        var exoScreen = emptyList<Int>()
        var exoSignal = ""
        try {
            val modes = InstrumentationRegistry.getArguments().getString("modes", "exo,gpu,software,candidate").split(',')
            for (mode in modes) {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    lateinit var view: PlayerView
                    var player: Player? = null
                    try {
                        scenario.onActivity { activity ->
                            view = PlayerView(activity).apply { useController = false }
                            activity.setContentView(view)
                        }
                        val surface = view.videoSurfaceView as SurfaceView
                        val deadline = SystemClock.elapsedRealtime() + 7000
                        while (!surface.holder.surface.isValid && SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
                        assertTrue(surface.holder.surface.isValid)
                        scenario.onActivity { activity ->
                            player = if (mode == "exo") ExoPlayer.Builder(activity).build()
                                else MpvPlayer(activity, preferSoftwareDecode = mode == "software").apply {
                                    allowHdrMidtones = false // Keep this transport comparison uncorrected.
                                    nativeSubtitleVisibility = false
                                    if (mode == "candidate") setVideoLayout(true, false, 1f)
                                }
                            player!!.apply {
                                volume = 0f
                                view.player = this
                                view.subtitleView?.visibility = View.GONE
                                setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                                prepare()
                                play()
                            }
                        }
                        val until = SystemClock.elapsedRealtime() + 8000
                        var frame = false
                        var details = ""
                        do {
                            scenario.onActivity {
                                if (mode == "exo") {
                                    val exo = player as ExoPlayer
                                    frame = exo.currentPosition in 600..9000 && exo.playbackState == Player.STATE_READY
                                    details = "formatTransfer=${exo.videoFormat?.colorInfo?.colorTransfer} codec=${exo.videoDecoderCounters?.decoderInitCount}"
                                } else {
                                    val vo = MPVLib.getPropertyString("current-vo")
                                    val hw = MPVLib.getPropertyString("hwdec-current")
                                    val time = MPVLib.getPropertyDouble("time-pos") ?: 0.0
                                    frame = time in 0.6..9.0 && vo == (if (mode == "candidate") "mediacodec_embed" else "gpu")
                                    if (mode == "candidate") frame = frame && hw == "mediacodec" && MPVLib.getPropertyString("sid") == "1"
                                    if (mode != "candidate") frame = frame && MPVLib.getPropertyString("target-trc") == "pq"
                                    fun p(key: String) = MPVLib.getPropertyString(key)
                                    details = "vo=$vo hw=$hw t=$time pix=${p("video-params/pixelformat")} gamma=${p("video-params/gamma")} prim=${p("video-params/primaries")} matrix=${p("video-params/colormatrix")} range=${p("video-params/colorlevels")} sid=${p("sid")} rot=${p("video-params/rotate")} d=${p("dwidth")}x${p("dheight")} surface=${surface.width}x${surface.height}"
                                }
                            }
                            if (!frame) Thread.sleep(100)
                        } while (!frame && SystemClock.elapsedRealtime() < until)
                        assertTrue("$mode $details did not render", frame)
                        Thread.sleep(if (mode == "candidate") 1500 else 500)
                        val sampled = readGrid(surface)
                        val again = readGrid(surface)
                        val repeatError = sampled.second.zip(again.second).maxOfOrNull { kotlin.math.abs(it.first - it.second) }
                        val grid = sampled.second.chunked(3).joinToString("/") { rgb ->
                            rgb.joinToString(",") { String.format(Locale.US, "%.4f", it) }
                        }
                        val space = layer(ctx.packageName)
                        assertFalse("No QA Surface", space.contains("space=null"))
                        val composite = compositorGrid()
                        Thread.sleep(250)
                        val secondComposite = compositorGrid()
                        val secondSpace = layer(ctx.packageName)
                        val repeatScreen = composite.zip(secondComposite).maxOfOrNull { kotlin.math.abs(it.first-it.second) }
                        val stateStable = space.substringAfter(" hdr=") == secondSpace.substringAfter(" hdr=")
                        report("$mode $details $space copy=${sampled.first} repeat=$repeatError repeatScreen=$repeatScreen signalStable=$stateStable rgb=$grid composite=${composite.chunked(3).joinToString("/") { it.joinToString(",") }}")
                        assertEquals(PixelCopy.SUCCESS, sampled.first)
                        assertEquals(24, composite.size)
                        if (mode == "exo") {
                            exoPixels = sampled.second
                            exoScreen = composite
                            exoSignal = space
                            // SHIELD may present its MediaCodec plane in a vendor dataspace with
                            // an SDR HDMI signal for PQ input. The HEVC SPS was independently
                            // verified; compare to the actual reference output on this run.
                            assertTrue("No usable Exo reference", sampled.second.maxOrNull()!! > 0.05f &&
                                composite.maxOrNull()!! - composite.minOrNull()!! > 64 && repeatScreen != null && repeatScreen<=8 && stateStable)
                        }
                        if (mode == "candidate") {
                            val pixelsDelta = exoPixels.zip(sampled.second).maxOf { kotlin.math.abs(it.first - it.second) }
                            val screenDelta = exoScreen.zip(composite).maxOf { kotlin.math.abs(it.first - it.second) }
                            val sameOutput = space.substringAfter(" hdr=") == exoSignal.substringAfter(" hdr=")
                            report("direct vs Exo maxF16=$pixelsDelta maxScreen=$screenDelta sameMetadataAndDisplay=$sameOutput")
                            lateinit var mpv: MpvPlayer
                            scenario.onActivity { mpv = player as MpvPlayer; mpv.pause(); mpv.seekTo(2500) }
                            Thread.sleep(800)
                            scenario.onActivity { view.player = null }
                            Thread.sleep(150)
                            scenario.onActivity { view.player = mpv }
                            Thread.sleep(1250)
                            val pausedPixels = readGrid(view.videoSurfaceView as SurfaceView)
                            val pausedPosition = longArrayOf(-1)
                            var paused = false
                            scenario.onActivity { pausedPosition[0] = mpv.currentPosition; paused = !mpv.playWhenReady }
                            report("pausedRetained=$paused position=${pausedPosition[0]} nonBlack=${(pausedPixels.second.maxOrNull()?:0f)>0.05f}")
                            assertTrue("Paused redraw or position failed", paused && pausedPosition[0] in 2300..2750 && pausedPixels.first == 0 && (pausedPixels.second.maxOrNull()?:0f)>0.05f)
                            scenario.onActivity {
                                mpv.setMediaItem(MediaItem.fromUri(Uri.fromFile(sdr)))
                                mpv.prepare(); mpv.play()
                            }
                            val end = SystemClock.elapsedRealtime()+5000
                            var sdrBack = false
                            do {
                                scenario.onActivity {
                                    val gamma = MPVLib.getPropertyString("video-params/gamma")
                                    sdrBack = MPVLib.getPropertyString("current-vo") == "gpu" && !gamma.isNullOrBlank() && gamma != "pq" && mpv.currentPosition>100
                                }
                                if (!sdrBack) Thread.sleep(100)
                            } while (!sdrBack && SystemClock.elapsedRealtime()<end)
                            report("sdrRestored=$sdrBack")
                            assertTrue("SDR source did not restore GPU", sdrBack)
                            scenario.onActivity { activity ->
                                view.player = null
                                mpv.release()
                                mpv = MpvPlayer(activity).apply {
                                    allowHdrMidtones = false
                                    volume = 0f; nativeSubtitleVisibility = false
                                    setVideoLayout(true, false, 1f)
                                }
                                player = mpv
                                view.player = mpv
                                mpv.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                                mpv.prepare(); mpv.play()
                            }
                            val reopenDeadline = SystemClock.elapsedRealtime()+7000
                            var reopened = false
                            do {
                                scenario.onActivity {
                                    reopened = MPVLib.getPropertyString("current-vo") == "mediacodec_embed" &&
                                        MPVLib.getPropertyString("hwdec-current") == "mediacodec" && mpv.currentPosition>400
                                }
                                if (!reopened) Thread.sleep(120)
                            } while (!reopened && SystemClock.elapsedRealtime()<reopenDeadline)
                            report("directReopened=$reopened")
                            assertTrue("Direct output failed on reopen", reopened)
                            assertTrue("Direct output differs from Exo: F16 $pixelsDelta screen $screenDelta metadata=$sameOutput", pixelsDelta<=0.01f && screenDelta<=8 && sameOutput && repeatScreen != null && repeatScreen<=8 && stateStable)
                        }
                    } finally {
                        scenario.onActivity {
                            view.player = null
                            player?.release()
                        }
                    }
                }
            }
        } finally { file.delete(); sdr.delete() }
    }
}
