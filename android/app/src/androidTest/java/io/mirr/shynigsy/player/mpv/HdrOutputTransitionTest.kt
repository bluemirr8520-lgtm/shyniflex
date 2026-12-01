package io.mirr.shynigsy.player.mpv

import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.MainActivity
import `is`.xyz.mpv.MPVLib
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@UnstableApi
@RunWith(AndroidJUnit4::class)
class HdrOutputTransitionTest {
    @Test fun pqSdrPqOnSamePlayer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        assertEquals("io.mirr.shyniflex.renewed.hdrqa", target.packageName)
        fun copyAsset(name: String) = File(target.cacheDir, name.substringAfterLast('/')).also { file ->
            instrumentation.context.assets.open(name).use { input -> file.outputStream().use(input::copyTo) }
        }
        val hdr = copyAsset("hdrqa/synthetic-hevc-pq-vui.mkv")
        val sdr = copyAsset("media3/gesture-av.mp4")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var player: MpvPlayer
            lateinit var view: PlayerView
            scenario.onActivity { activity ->
                view = PlayerView(activity).apply { useController = false }
                activity.setContentView(view)
                player = MpvPlayer(activity).apply { volume = 0f }
                view.player = player
            }
            try {
                for (file in listOf(hdr, sdr, hdr)) {
                    val wantHdr = file == hdr
                    scenario.onActivity {
                        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                        player.prepare()
                        player.play()
                    }
                    val deadline = SystemClock.elapsedRealtime() + 15_000
                    var matches = false
                    var transfer: String? = null
                    var targetTrc: String? = null
                    var displayPq = false
                    var layerPq = false
                    var pathMatches = false
                    do {
                        scenario.onActivity {
                            val path = MPVLib.getPropertyString("path")
                            pathMatches = path == file.absolutePath || path == Uri.fromFile(file).toString()
                            transfer = MPVLib.getPropertyString("video-params/gamma")
                            targetTrc = MPVLib.getPropertyString("target-trc")
                        }
                        if (pathMatches && transfer != null && (transfer == "pq") == wantHdr) {
                            val dump = instrumentation.uiAutomation.executeShellCommand("dumpsys SurfaceFlinger").use {
                                FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText() }
                            }
                            displayPq = dump.lineSequence().any {
                                it.contains("colorMode=BT2100_PQ") && it.contains("dataspace=BT2020_PQ")
                            }
                            val surface = dump.split(Regex("(?m)(?=^\\* Layer )")).firstOrNull { block ->
                                val header = block.lineSequence().firstOrNull().orEmpty()
                                header.contains("SurfaceView") && header.contains(target.packageName) &&
                                    Regex("buffer: slot=[0-9]+ buffer=0x(?!0(?:\\s|$))[0-9a-fA-F]+").containsMatchIn(block) &&
                                    (Regex("alpha=([0-9.]+)").find(block)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f) > 0f
                            }
                            layerPq = surface?.let { Regex("dataspace=BT2020[^\\r\\n]*(?:PQ|2084)").containsMatchIn(it) } == true
                            matches = surface != null && displayPq == wantHdr && layerPq == wantHdr
                        }
                        if (!matches) Thread.sleep(125)
                    } while (!matches && SystemClock.elapsedRealtime() < deadline)
                    assertTrue("HDR=$wantHdr path=$pathMatches transfer=$transfer target=$targetTrc displayPQ=$displayPq layerPQ=$layerPq", matches)
                    val frame = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
                    val ready = CountDownLatch(1)
                    var copyStatus = -1
                    scenario.onActivity {
                        PixelCopy.request(view.videoSurfaceView as SurfaceView, frame, {
                            copyStatus = it
                            ready.countDown()
                        }, Handler(Looper.getMainLooper()))
                    }
                    assertTrue(ready.await(4, TimeUnit.SECONDS))
                    assertEquals(PixelCopy.SUCCESS, copyStatus)
                    val pixels = IntArray(frame.width * frame.height)
                    frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
                    frame.recycle()
                    assertTrue(pixels.any { it and 0xffffff != 0 })
                }
            } finally {
                scenario.onActivity { view.player = null; player.release() }
                hdr.delete()
                sdr.delete()
            }
        }
    }
}
