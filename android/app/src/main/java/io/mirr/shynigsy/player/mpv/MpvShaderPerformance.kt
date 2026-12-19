package io.mirr.shynigsy.player.mpv

/** The render target may be letterboxed. Use the video scale, not the window's total pixel count. */
internal data class ShaderFrameSize(val width: Int, val height: Int, val outputWidth: Int, val outputHeight: Int) {
    /** The Android upscaler requires enough space to enlarge both axes at the same scale. */
    fun allPassesInactive(id: String?, mayCropOrZoom: Boolean): Boolean {
        if (mayCropOrZoom || minOf(width, height, outputWidth, outputHeight) <= 0) return false
        return id == "plezy/quality_upscale" && (outputWidth <= width || outputHeight <= height)
    }
}
