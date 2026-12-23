package io.mirr.shynigsy.player.mpv

import android.opengl.EGL14
import android.view.Display

/** EGL fixes the window colorspace when the GPU output opens. Change the renderer
 * and its window options together, with the GPU detached throughout the update. */
internal class MpvHdrOutput(
    private val read: (String) -> String?,
    private val write: (String, String) -> Boolean,
) {
    private var original: Map<String, String>? = null
    private var rejected = false
    val active get() = original != null

    fun update(transfer: String?, primaries: String?, format: () -> String?, attached: Boolean) {
        // During a decoder reconfiguration video-params can briefly disappear.
        // A new source/surface explicitly resets output before its first frame.
        if (transfer.isNullOrBlank() || (transfer == "pq" && primaries.isNullOrBlank())) return
        if (transfer != "pq" || primaries != "bt.2020") {
            reset(attached)
            return
        }
        if (active || rejected || !attached) return
        val options = linkedMapOf("android-surface-colorspace" to "bt2020-pq",
            "egl-output-format" to "", "target-trc" to "pq", "target-prim" to "bt.2020")
        val defaults = options.keys.associateWith { read(it) ?: return }
        options["egl-output-format"] = format() ?: return
        if (!write("vo", "null")) return
        original = defaults
        if (!options.all { (key, value) -> write(key, value) } || !write("vo", "gpu")) {
            fallback(true)
        }
    }

    fun fallback(attached: Boolean) {
        rejected = true
        reset(attached)
    }

    fun reset(attached: Boolean) {
        val saved = original ?: return
        if (attached && !write("vo", "null")) return
        // Normally the exact values captured from this instance can be restored.
        // If the driver refuses one, disable future upgrades, align the render
        // target with the surface it actually accepted, and bring video back.
        var restored = true
        saved.forEach { (key, value) -> if (!write(key, value)) restored = false }
        if (!restored) {
            rejected = true
            val pq = read("android-surface-colorspace") == "bt2020-pq"
            write("target-trc", if (pq) "pq" else "auto")
            write("target-prim", if (pq) "bt.2020" else "auto")
        }
        original = null
        if (attached) write("vo", "gpu")
    }
}

internal object MpvHdrDisplay {
    // EGL config support is per GPU. Display HDR support can change on reconnection.
    private val eglFormat: String? by lazy { probeFormat() }

    @Suppress("DEPRECATION")
    fun format(display: Display?): String? {
        val types = display?.takeIf { it.isValid }?.hdrCapabilities?.supportedHdrTypes ?: return null
        return if (Display.HdrCapabilities.HDR_TYPE_HDR10 in types) eglFormat else null
    }

    private fun probeFormat(): String? {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY ||
            !EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0)) return null
        val extensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS)?.split(' ') ?: return null
        if ("EGL_EXT_gl_colorspace_bt2020_pq" !in extensions) return null
        fun hasConfig(bits: Int, extra: IntArray): Boolean {
            val attrs = intArrayOf(EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, bits, EGL14.EGL_GREEN_SIZE, bits, EGL14.EGL_BLUE_SIZE, bits) +
                extra + EGL14.EGL_NONE
            val count = IntArray(1)
            return EGL14.eglChooseConfig(display, attrs, 0, null, 0, 0, count, 0) && count[0] != 0
        }
        return when {
            hasConfig(10, intArrayOf(EGL14.EGL_ALPHA_SIZE, 2)) -> "rgb10_a2"
            "EGL_EXT_pixel_format_float" in extensions &&
                hasConfig(16, intArrayOf(0x3339, 0x333B)) -> "rgba16f"
            else -> null
        }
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
