package io.mirr.shynigsy.player

import androidx.media3.common.C
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class PlexBufferedSeekTest {
    @Test fun exactTargetAdvancesSelectedStreamsWithoutCallingTheMkvExtractorSeek() {
        val fixture = Fixture()
        val owner = fixture.owner
        assertFalse(owner.arm(10_000) { fail() })
        fixture.select()
        assertFalse(owner.arm(0) { fail() })
        assertFalse(owner.arm(Long.MAX_VALUE) { fail() })
        assertTrue(owner.arm(10_000) { fail() })
        assertFalse(owner.arm(11_000) { fail() })
        assertEquals(10_000_000L, fixture.period.getAdjustedSeekPositionUs(10_000_000, SeekParameters.EXACT))
        assertEquals(10_000_000L, fixture.period.seekToUs(10_000_000))
        assertEquals(listOf("video", "audio", "text"), fixture.skips)
        assertEquals(0, fixture.nativeSeeks)
        assertEquals(0, fixture.nativeAdjustments)
        // Ordinary unarmed requests still go to the underlying period.
        assertEquals(0L, fixture.period.getAdjustedSeekPositionUs(7_000_000, SeekParameters.EXACT))
        assertEquals(0L, fixture.period.seekToUs(7_000_000))
        assertEquals(1, fixture.nativeSeeks)
        assertEquals(1, fixture.nativeAdjustments)
    }

    @Test fun failedOrStaleQueueMoveRequestsExactlyOneServerReplacementAndNeverSeeksToZero() {
        fun miss(change: Fixture.() -> Unit) {
            val fixture = Fixture()
            var misses = 0
            fixture.select()
            assertTrue(fixture.owner.arm(10_000) { misses++ })
            fixture.change()
            assertEquals(10_000_000L, fixture.period.seekToUs(10_000_000))
            assertEquals(1, misses)
            assertEquals(0, fixture.nativeSeeks)
        }
        miss { end = C.TIME_UNSET }
        miss { end = 11_999_999 }
        miss { audioReady = false }
        miss { audioSkip = 0 }
        miss { throwOnVideoSkip = true }
        miss { select() } // The selected queues changed between UI and playback threads.
    }

    @Test fun cancellationDoesNotSendOldCommandsToTheExtractorOrStealTheNextMove() {
        val fixture = Fixture()
        fixture.select()
        assertTrue(fixture.owner.arm(9_000) { fail() })
        fixture.owner.cancel()
        assertTrue(fixture.owner.arm(10_000) { fail() })
        assertEquals(9_000_000L, fixture.period.seekToUs(9_000_000))
        assertTrue(fixture.skips.isEmpty())
        fixture.end = C.TIME_END_OF_SOURCE
        assertEquals(10_000_000L, fixture.period.seekToUs(10_000_000))
        assertEquals(3, fixture.skips.size)
        assertEquals(0, fixture.nativeSeeks)
        fixture.period.detach()
        assertFalse(fixture.owner.arm(12_000) { fail() })
    }

    @Test fun callbacksExposeWrapperIdentityAndMultiplePeriodsAreNotEligible() {
        val fixture = Fixture()
        val callbacks = mutableListOf<MediaPeriod>()
        fixture.period.prepare(object : MediaPeriod.Callback {
            override fun onPrepared(mediaPeriod: MediaPeriod) { callbacks += mediaPeriod }
            override fun onContinueLoadingRequested(source: MediaPeriod) { callbacks += source }
        }, 0)
        assertEquals(listOf(fixture.period, fixture.period), callbacks)
        fixture.select()
        val other = fixture.owner.BufferedPeriod(fixture.child)
        assertFalse(fixture.owner.arm(10_000) { fail() })
        other.detach()
        assertTrue(fixture.owner.arm(10_000) { fail() })
        fixture.period.detach()
        assertFalse(fixture.owner.arm(12_000) { fail() })
    }

    private class Fixture {
        // Avoid Android TextUtils inside TrackGroup when testing the sample queues on the JVM.
        val owner = PlexBufferedSeek { it.type }
        var end = 12_000_000L
        var nativeSeeks = 0
        var nativeAdjustments = 0
        var audioReady = true
        var audioSkip = 2
        var throwOnVideoSkip = false
        val skips = mutableListOf<String>()
        val child = fake<MediaPeriod> { method, args ->
            when (method) {
                "prepare" -> (args[0] as MediaPeriod.Callback).run {
                    onPrepared(periodChild())
                    onContinueLoadingRequested(periodChild())
                }
                "selectTracks" -> 0L
                "getAdjustedSeekPositionUs" -> { nativeAdjustments++; 0L }
                "seekToUs" -> { nativeSeeks++; 0L }
                "getBufferedPositionUs" -> end
                else -> error(method)
            }
        }
        private fun periodChild(): MediaPeriod = child
        val period = owner.BufferedPeriod(child)

        fun select() {
            val selections = arrayOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT).map { type ->
                fake<ExoTrackSelection> { name, _ ->
                    if (name == "getType") type else error(name)
                }
            }
            val streams = listOf("video", "audio", "text").map { kind ->
                fake<SampleStream> { name, args ->
                    when (name) {
                        "isReady" -> kind != "audio" || audioReady
                        "skipData" -> {
                            assertEquals(10_000_000L, args[0])
                            skips += kind
                            when (kind) {
                                "audio" -> audioSkip
                                "video" -> { check(!throwOnVideoSkip); 5 }
                                else -> 0 // Sparse text can have no samples to skip.
                            }
                        }
                        else -> error(name)
                    }
                }
            }
            period.selectTracks(selections.toTypedArray(), BooleanArray(3), streams.toTypedArray(), BooleanArray(3), 0)
        }

        private inline fun <reified T> fake(crossinline call: (String, Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                call(method.name, args ?: emptyArray())
            } as T
    }
}
