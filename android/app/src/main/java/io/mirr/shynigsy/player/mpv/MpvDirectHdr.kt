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

/** Changing the VO can make MediaCodec perform an internal seek. A configured
 * decoder alone does not mean that playback restarted on the new surface. */
internal class MpvHdrTransition {
    private var resumeMs: Long? = null
    private var waitingSince: Long? = null
    val pending: Boolean get() = resumeMs != null
    var rejected = false
        private set

    fun newSource() {
        cancel()
        rejected = false
    }

    fun cancel() {
        resumeMs = null
        waitingSince = null
    }

    fun begin(positionMs: Long) {
        resumeMs = positionMs
        waitingSince = null
    }

    fun recoveryPosition(nowMs: Long, nativePositionMs: Long?, restartPending: Boolean,
        playingRequested: Boolean, bufferedMs: Long): Long? {
        val resume = resumeMs ?: return null
        // A single queued frame from the old output isn't sustained playback.
        if (!restartPending && nativePositionMs != null && nativePositionMs - resume >= 250L) {
            cancel()
            return null
        }
        // Never count network waits, a pause or loss of audio focus as a decoder stall.
        if (!playingRequested || bufferedMs < 2_000L) {
            waitingSince = null
            return null
        }
        val start = waitingSince
        if (start == null) waitingSince = nowMs
        if (start == null || nowMs - start < 6_000L) return null
        rejected = true
        cancel()
        return resume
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
