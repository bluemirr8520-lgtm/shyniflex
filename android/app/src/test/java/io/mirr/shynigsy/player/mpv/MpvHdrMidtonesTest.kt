package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.HdrMidtones
import org.junit.Assert.*
import org.junit.Test

class MpvHdrMidtonesTest {
    private val source = mapOf(
        "video-params/gamma" to "pq", "video-params/primaries" to "bt.2020",
        "video-params/colormatrix" to "bt.2020-ncl", "hwdec-current" to "mediacodec-copy",
        "current-tracks/video/codec" to "hevc",
    )
    private val window = mapOf(
        "current-vo" to "gpu", "vo-configured" to "yes",
        "android-surface-colorspace" to "bt2020-pq", "egl-output-format" to "rgb10_a2",
        "target-prim" to "bt.2020", "target-trc" to "pq",
    )

    @Test fun hdrMidtonesRequireHardwareStaticPqAndAConfiguredWindow() {
        val codecs = listOf("hevc", "vp9", "h264", "av1")
        fun eligible(values: Map<String, String>) = mpvMidtoneVideo(true, codecs, values::get)
        assertFalse(mpvMidtoneVideo(false, codecs) { error("Disabled source must be left alone") })
        assertFalse(mpvMidtoneVideo(true, emptyList(), source::get))
        assertTrue(eligible(source))
        assertTrue(eligible(source + ("blend-subtitles" to "no")))
        assertFalse(eligible(source + ("blend-subtitles" to "yes")))
        assertFalse(eligible(source + ("blend-subtitles" to "video")))
        for (k in source.keys) assertFalse("missing $k", eligible(source - k))
        for (codec in codecs) assertTrue(eligible(source + ("current-tracks/video/codec" to codec)))
        assertTrue(eligible(source - "current-tracks/video/codec" + ("video-format" to "hevc")))
        assertTrue(eligible(source + ("hwdec-current" to "mediacodec") + ("video-params/colormatrix" to "rgb")))
        assertTrue(eligible(source + ("video-params/scene-avg" to "0.0") + ("video-params/scene-max-r" to "0")))
        for (change in listOf(
            "video-params/gamma" to "hlg", "video-params/gamma" to "bt.1886",
            "hwdec-current" to "no", "current-tracks/video/codec" to "dvhe",
            "video-params/primaries" to "bt.709", "video-params/colormatrix" to "dolbyvision",
            "current-tracks/video/dolby-vision-profile" to "8",
            "video-params/scene-avg" to "0.1", "video-params/scene-max-r" to "200",
            "video-params/scene-max-b" to "12",
        )) assertFalse(change.toString(), eligible(source + change))
        assertTrue(mpvMidtoneOutput(window::get))
        for (key in window.keys) assertFalse(key, mpvMidtoneOutput((window - key)::get))
        assertTrue(mpvMidtoneOutput((window + ("egl-output-format" to "rgba16f"))::get))
        for (change in listOf(
            "current-vo" to "mediacodec_embed", "vo-configured" to "no", "target-trc" to "auto",
            "android-surface-colorspace" to "auto", "egl-output-format" to "rgba8",
        )) assertFalse(change.toString(), mpvMidtoneOutput((window + change)::get))
    }

    @Test fun pqPassRunsBeforeSubtitlesAndPreservesAlpha() {
        val profile = HdrMidtones.Profile(24)
        val shader = mpvMidtoneSource(profile)
        assertTrue(shader.startsWith("//!HOOK OUTPUT\n//!BIND HOOKED"))
        assertTrue(shader.contains(HdrMidtones.pqGlsl(profile)))
        assertEquals(1, shader.split("HOOKED_tex").size - 1)
        assertTrue(shader.contains("vec4(liftPqMidtones(c.rgb), c.a)"))
        assertNotEquals(shader, mpvMidtoneSource(HdrMidtones.Profile(20)))
    }

    @Test fun liveHdrPreviewCoalescesRepeatsAndLosesAccessWithTheWindow() {
        var now = 1000L
        val scheduled = mutableMapOf<Runnable, Long>()
        val gains = mutableListOf<Int?>()
        val preview = MpvHdrPreview({ now }, { job, at -> scheduled[job] = at },
            { scheduled.remove(it) }, { gains.add(it?.gainPercent) })
        fun tick() {
            val job = scheduled.keys.single()
            now = scheduled.remove(job)!!
            job.run()
        }
        preview.adjust(0) // Saved value before prepare cannot turn on HDR.
        assertTrue(gains.isEmpty())
        preview.output(HdrMidtones.Profile(20))
        assertEquals(listOf(0), gains)
        assertEquals(20, preview.automatic?.gainPercent)
        preview.adjust(1)
        assertEquals(listOf(0, 1), gains)
        for (v in 2..40) {
            now++
            preview.adjust(v)
            preview.output(HdrMidtones.Profile(20)) // Repeated window callback.
        }
        assertEquals(1100L, scheduled.values.single())
        assertEquals(2, gains.size)
        tick()
        assertEquals(listOf(0, 1, 40), gains)
        preview.adjust(28)
        preview.adjust(null) // Automatic is a real final edit.
        tick()
        assertEquals(20, gains.last())
        preview.adjust(32)
        preview.output(null) // SDR, loss bypass, or surface detached.
        assertTrue(scheduled.isEmpty())
        assertNull(preview.automatic)
        assertNull(gains.last())
        preview.adjust(34)
        assertNull(gains.last())
        preview.output(HdrMidtones.Profile(30))
        assertEquals(34, gains.last())
        preview.adjust(null)
        assertEquals(30, gains.last())
        preview.output(HdrMidtones.Profile(24))
        assertEquals(24, gains.last())
    }

    @Test fun liveHdrEditsCannotMaskSustainedFrameLoss() {
        val guard = MpvHdrDropGuard()
        for (ms in 0L..7000L step 100L) {
            guard.installed(ms)
            if (ms % 1000L == 0L) {
                assertEquals(ms == 7000L, guard.observe(ms, ms / 500, 24.0, 1f))
            }
        }
    }

    @Test fun sustainedHdrLossFallsBackAfterWarmupButInterruptionsDoNotCount() {
        val guard = MpvHdrDropGuard()
        fun sample(timeMs: Long, drops: Long?, rate: Double = 24.0) =
            guard.observe(timeMs, drops, rate, 1f)
        guard.reset(0)
        assertFalse(guard.due(2999))
        assertFalse(sample(3000, 32)) // Ignore startup losses.
        assertFalse(guard.due(4000))
        assertFalse(sample(5000, 36))
        assertFalse(sample(7000, 37))
        assertFalse(sample(9000, 41))
        assertTrue(sample(11000, 45))

        guard.reset() // Pause, rebuffer, seek or new file.
        assertFalse(sample(12000, 250))
        assertFalse(guard.due(14999))
        assertFalse(sample(15000, 300))
        assertFalse(sample(17000, 320))
        guard.reset()
        assertFalse(sample(19000, 340))
        assertFalse(sample(22000, 360))
        assertFalse(sample(24000, 390))
        assertFalse(sample(26000, 1)) // Decoder counter reset.
        assertFalse(sample(29000, 40))
        assertFalse(sample(31000, 50))
        assertFalse(sample(33000, null))
        assertFalse(sample(36000, 100))
        assertFalse(sample(38000, 110))
        assertFalse(sample(43000, 130)) // Long suspension.
        assertFalse(sample(46000, 152))
        assertFalse(sample(48000, 156, 60.0))
        assertFalse(sample(50000, 160, 60.0)) // Only 3.3% at 60 fps.
        assertFalse(sample(52000, 168, 60.0))
        assertTrue(sample(54000, 176, 60.0))
    }

    @Test fun blockedHdrWindowRecoversOnlyAfterSustainedBufferedPlayback() {
        val probe = MpvHdrTransition()
        probe.begin(7000)
        assertNull(probe.recoveryPosition(0, 7000, true, true, 3500))
        assertNull(probe.recoveryPosition(6100, null, true, false, 3500))
        assertNull(probe.recoveryPosition(9000, 7000, true, true, 3500))
        assertEquals(7000L, probe.recoveryPosition(15000, 7000, true, true, 3500))
        assertTrue(probe.rejected)
        assertNull(probe.recoveryPosition(24000, 7000, true, true, 3500))
        probe.newSource()
        assertFalse(probe.rejected)
        probe.begin(0)
        assertNull(probe.recoveryPosition(0, 260, false, true, 3500))
        assertFalse(probe.pending)
    }
}
