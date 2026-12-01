package io.mirr.shynigsy.player.mpv

import org.junit.Assert.*
import org.junit.Test

class MpvDirectHdrTest {
    @Test fun directSurfaceMustAlreadyMatchDisplayAspect() {
        assertTrue(MpvDirectHdr.fitsSurface(3840, 2160, 1920, 1080))
        assertFalse(MpvDirectHdr.fitsSurface(3840, 1608, 1920, 1080))
        assertFalse(MpvDirectHdr.fitsSurface(0, 0, 1920, 1080))
    }

    @Test fun nativeOrUnknownSubtitleNeedsGpuCompositing() {
        assertTrue(MpvDirectHdr.allowsCaption(emptyList(), true))
        assertTrue(MpvDirectHdr.allowsCaption(listOf("subrip"), false))
        assertFalse(MpvDirectHdr.allowsCaption(listOf("hdmv_pgs_subtitle"), true))
        assertFalse(MpvDirectHdr.allowsCaption(listOf("newcodec"), false))
    }

    @Test fun failureRestoresCopyDecoderAndGpuOnlyOnceForThisMovie() {
        val events = mutableListOf<String>()
        val output = MpvDirectHdrOutput("mediacodec-copy", { key, value -> events += "$key=$value" }, { events += "reset-egl" })
        output.enter()
        output.enter()
        output.leave(attached = true, failed = true)
        output.enter()
        assertEquals(listOf("vo=null", "reset-egl", "hwdec=mediacodec", "vo=mediacodec_embed",
            "vo=null", "hwdec=mediacodec-copy", "vo=gpu"), events)
        assertFalse(output.active)
        assertTrue(output.rejected)
        output.newSource()
        output.enter()
        assertTrue(output.active)
        events.clear()
        output.leave(attached = false, failed = false)
        assertEquals(listOf("vo=null", "hwdec=mediacodec-copy"), events)
        assertFalse(output.rejected)
    }
}
