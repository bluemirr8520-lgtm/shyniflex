package io.mirr.shynigsy.player.mpv

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `is`.xyz.mpv.MPVLib
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@UnstableApi
@RunWith(AndroidJUnit4::class)
class MpvAudioPassthroughTest {
    @Test fun defaultAndLivePreferenceUseSupportedNativeOptionAndReleaseCleanly() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync {
            repeat(2) {
                val player = MpvPlayer(context)
                try {
                    assertEquals("", MPVLib.getPropertyString("options/audio-spdif"))
                    player.setAudioPassthroughEnabled(true)
                    val audio = context.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
                    val monitor = MpvAudioOutputMonitor(context, audio, Handler(Looper.getMainLooper())) {}
                    try {
                        val expected = MpvAudioPassthroughPolicy.plan(true, 1f, monitor.snapshot()).audioSpdif
                        assertEquals(expected, MPVLib.getPropertyString("options/audio-spdif"))
                    } finally { monitor.close() }
                    player.setPlaybackSpeed(1.5f)
                    assertEquals("", MPVLib.getPropertyString("options/audio-spdif"))
                    assertEquals(1.5, MPVLib.getPropertyDouble("speed") ?: 0.0, 0.001)
                    player.setAudioPassthroughEnabled(false)
                    player.setPlaybackSpeed(1f)
                    assertEquals("", MPVLib.getPropertyString("options/audio-spdif"))
                } finally { player.release() }
            }
        }
        instrumentation.waitForIdleSync()
    }

    @Test fun requestedPassthroughAtNonNormalSpeedDecodesCompressedAudioToPcm() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = File(context.cacheDir, "passthrough-speed-fixture.ac3")
        instrumentation.context.assets.open("media3/tone-ac3.ac3").use { input -> fixture.outputStream().use(input::copyTo) }
        lateinit var player: MpvPlayer
        instrumentation.runOnMainSync {
            player = MpvPlayer(context, passthroughEnabled = true)
            player.setAudioAttributes(AudioAttributes.DEFAULT, false)
            player.volume = 0f
            player.setPlaybackSpeed(1.5f)
            player.setMediaItem(MediaItem.fromUri(Uri.fromFile(fixture)))
            player.prepare()
            player.play()
        }
        try {
            val deadline = SystemClock.elapsedRealtime() + 15_000
            var pcm = false
            var progressed = false
            do {
                instrumentation.runOnMainSync {
                    assertNull(player.playerError)
                    assertEquals("", MPVLib.getPropertyString("options/audio-spdif"))
                    val format = MPVLib.getPropertyString("audio-out-params/format")
                    pcm = format != null && !format.startsWith("spdif", ignoreCase = true)
                    progressed = player.currentPosition > 100
                }
                if (!pcm || !progressed) Thread.sleep(50)
            } while ((!pcm || !progressed) && SystemClock.elapsedRealtime() < deadline)
            assertTrue("Compressed fixture must produce PCM and advance at 1.5x", pcm && progressed)
        } finally {
            instrumentation.runOnMainSync { player.release() }
            fixture.delete()
        }
    }
}
