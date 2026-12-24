package io.mirr.shynigsy.player

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoFrameProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.player.mpv.MpvPlayer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Decode only bundled synthetic videos on a blank activity. Read the video surface, never the screen. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LivePicturePlaybackTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun pausedMpvHdr10RestoresAutomaticAfterManualPreview() {
        // F16 readback on this particular device represents linear intensity for GPU PQ.
        assumeTrue(Build.MODEL.contains("SHIELD", ignoreCase = true))
        verifyPausedPreview(hdr = true, exo = false)
    }

    @Test fun pausedMpvSdrBrightnessRepaints() = verifyPausedPreview(hdr = false, exo = false)

    @Test fun pausedExoSdrBrightnessRepaints() = verifyPausedPreview(hdr = false, exo = true)

    private fun verifyPausedPreview(hdr: Boolean, exo: Boolean) {
        val context = instrumentation.targetContext
        check(context.packageName in setOf("io.mirr.shyniflex.renewed.spoilerqa", "io.mirr.shyniflex.plex.renewed.spoilerqa"))
        val asset = if (hdr) "hdrqa/reference-grid.mkv" else "media3/picture-static-h264.mp4"
        val file = File.createTempFile("preview-", "." + asset.substringAfterLast('.'), context.cacheDir)
        try {
            instrumentation.context.assets.open(asset).use { source -> file.outputStream().use(source::copyTo) }
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                if (hdr) {
                    var hdr10 = false
                    scenario.onActivity { hdr10 = HdrMidtones.forDisplay(it.window.decorView.display) != null }
                    assumeTrue("Needs a connected HDR10 display", hdr10)
                }
                lateinit var view: PlayerView
                var player: Player? = null
                val matrix = ExoPictureEffect(PictureSettings())
                try {
                    scenario.onActivity { host ->
                        host.setTheme(io.mirr.shynigsy.R.style.Theme_ShyniFlix)
                        view = PlayerView(host).apply { useController = false; keepScreenOn = true }
                        host.setContentView(view)
                        val active: Player = if (exo) ExoPlayer.Builder(host)
                            .setRenderersFactory(ExoPictureRenderersFactory(host))
                            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
                            .build()
                        else MpvPlayer(host).apply {
                            nativeSubtitleVisibility = false
                            setVideoLayout(true, false, 1f)
                        }
                        player = active
                        active.volume = 0f
                        active.setAudioAttributes(AudioAttributes.DEFAULT, false)
                        if (active is ExoPlayer) active.setVideoEffects(listOf(matrix))
                        view.player = active
                        active.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                        active.prepare()
                        active.play()
                    }
                    val active = requireNotNull(player)
                    val deadline = SystemClock.elapsedRealtime() + 8000
                    var paused = false
                    do {
                        Thread.sleep(70)
                        scenario.onActivity {
                            assertNull(active.playerError)
                            if (active.playbackState == Player.STATE_READY && active.currentPosition >= 950 &&
                                (!hdr || (active as MpvPlayer).activeHdrMidtones)) {
                                active.pause()
                                paused = true
                            }
                        }
                    } while (!paused && SystemClock.elapsedRealtime() < deadline)
                    assertTrue("The fixture must reach its requested rendering path", paused)
                    Thread.sleep(260)
                    var position = 0L
                    scenario.onActivity { position = active.currentPosition }
                    val surface = view.videoSurfaceView as SurfaceView
                    fun change(level: Int?) = scenario.onActivity {
                        if (hdr) {
                            val mpv = active as MpvPlayer
                            assertNotNull(mpv.automaticHdrMidtones)
                            mpv.setHdrMidtonePercent(level)
                        } else {
                            val value = PictureSettings(brightness = requireNotNull(level))
                            if (active is MpvPlayer) active.setPictureSettings(value) else {
                                matrix.update(value)
                                (active as ExoPlayer).setVideoEffects(VideoFrameProcessor.REDRAW)
                            }
                        }
                    }
                    val original = sample(surface, hdr) { it > .001f }
                    change(if (hdr) 0 else -15)
                    val low = sample(surface, hdr) { it > 0f && it < original * .94f }
                    change(if (hdr) 40 else 25)
                    val high = sample(surface, hdr) { it > original * 1.03f && it > low * 1.15f }
                    change(if (hdr) null else 0)
                    val restored = sample(surface, hdr) { abs(it - original) < original * .025f }
                    scenario.onActivity {
                        assertSame(active, view.player)
                        assertFalse(active.playWhenReady)
                        assertNull(active.playerError)
                        assertTrue("Paused position moved", abs(active.currentPosition - position) <= 120L)
                        if (hdr) assertTrue((active as MpvPlayer).activeHdrMidtones)
                    }
                    instrumentation.sendStatus(2, Bundle().apply {
                        putString("live_preview", "exo=$exo hdr=$hdr pausedMs=$position initial=$original low=$low high=$high restored=$restored")
                    })
                } finally {
                    scenario.onActivity { player?.let { active ->
                        view.player = null
                        active.release()
                    } }
                }
            }
        } finally { file.delete() }
    }

    private fun sample(view: SurfaceView, hdr: Boolean, accept: (Float) -> Boolean): Float {
        val image = if (hdr) Bitmap.createBitmap(80, 48, Bitmap.Config.RGBA_F16, false,
            ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)) else Bitmap.createBitmap(80, 48, Bitmap.Config.ARGB_8888)
        val deadline = SystemClock.elapsedRealtime() + 2500
        try {
            var value = 0f
            do {
                val done = CountDownLatch(1)
                var result = -1
                PixelCopy.request(view, image, { result = it; done.countDown() }, Handler(Looper.getMainLooper()))
                assertTrue(done.await(2, TimeUnit.SECONDS))
                assertEquals(PixelCopy.SUCCESS, result)
                // The third patch in the HDR chart's top row is 100 nits. For SDR average
                // over every color bar to avoid depending on an individual channel clipping.
                value = if (hdr) image.getColor(50, 12).red() else {
                    (4 until 80 step 8).map { image.getColor(it, 16).green() }.average().toFloat()
                }
                if (accept(value)) return value
                Thread.sleep(80)
            } while (SystemClock.elapsedRealtime() < deadline)
            throw AssertionError("Paused surface did not reach the expected intensity, last sample $value")
        } finally { image.recycle() }
    }
}
