package io.mirr.shynigsy.player.mpv

/** The embedded MediaCodec VO writes to the whole Android Surface. It has no
 * scaler, subtitle compositor, or retained frame for a paused surface redraw. */
internal object MpvDirectHdr {
    enum class Layout { GPU, WAIT_FOR_FIT, DIRECT }

    fun layout(eligible: Boolean, videoWidth: Int, videoHeight: Int, surfaceWidth: Int, surfaceHeight: Int): Layout {
        if (!eligible || minOf(videoWidth, videoHeight) <= 0) return Layout.GPU
        if (minOf(surfaceWidth, surfaceHeight) <= 0) return Layout.WAIT_FOR_FIT
        val videoAspect = videoWidth.toDouble() / videoHeight
        val surfaceAspect = surfaceWidth.toDouble() / surfaceHeight
        // AspectRatioFrameLayout.FIT tolerates 1% deformation and rounds the
        // constrained dimension down to a physical pixel.
        val fits = kotlin.math.abs(videoAspect / surfaceAspect - 1) <= 0.01 ||
            kotlin.math.abs(surfaceWidth / videoAspect - surfaceHeight) <= 1.0 ||
            kotlin.math.abs(surfaceHeight * videoAspect - surfaceWidth) <= 1.0
        return if (fits) Layout.DIRECT else Layout.WAIT_FOR_FIT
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
