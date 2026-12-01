package io.mirr.shynigsy.player.mpv

/** The embedded MediaCodec VO writes to the whole Android Surface. It has no
 * scaler, subtitle compositor, or retained frame for a paused surface redraw. */
internal object MpvDirectHdr {
    fun fitsSurface(videoWidth: Int, videoHeight: Int, surfaceWidth: Int, surfaceHeight: Int): Boolean {
        if (minOf(videoWidth, videoHeight, surfaceWidth, surfaceHeight) <= 0) return false
        val expectedWidth = videoWidth.toDouble() * surfaceHeight / videoHeight
        return kotlin.math.abs(expectedWidth - surfaceWidth) <= 1.0
    }

    fun allowsCaption(selected: List<String>, showNative: Boolean): Boolean {
        if (selected.isEmpty()) return true
        return !showNative && selected.size == 1 && selected.single() in
            setOf("subrip", "srt", "text", "ass", "ssa", "webvtt", "mov_text")
    }
}

internal class MpvDirectHdrOutput(
    private val previousDecoder: String,
    private val write: (String, String) -> Unit,
    private val releaseGpuHdr: () -> Unit,
) {
    var active = false
        private set
    var rejected = false
        private set

    fun enter() {
        if (active || rejected) return
        write("vo", "null")
        releaseGpuHdr()
        active = true
        write("hwdec", "mediacodec")
        write("vo", "mediacodec_embed")
    }

    fun leave(attached: Boolean, failed: Boolean) {
        if (!active) return
        active = false
        if (failed) rejected = true
        write("vo", "null")
        write("hwdec", previousDecoder)
        if (attached) write("vo", "gpu")
    }

    fun newSource() { rejected = false }
}
