package io.mirr.shynigsy.player

import android.app.ActivityManager
import android.content.Context
import android.os.Build

internal enum class SpatialLoadMode { FULL, LIGHT, BYPASS }

/** A starting budget in megapixels/sec, not a benchmark. Runtime frame loss takes precedence. */
internal enum class SpatialCapacity(val budget: Int) {
    LIMITED(35), STANDARD(95), HIGH(190);

    companion object {
        fun estimate(lowRam: Boolean, memoryMiB: Long, cores: Int, mediaClass: Int): SpatialCapacity = when {
            lowRam || memoryMiB in 1L..2048L || cores in 1..2 -> LIMITED
            mediaClass >= 31 || (cores >= 6 && memoryMiB >= 5400L) -> HIGH
            else -> STANDARD
        }
    }
}

/** Per player. Never changes PictureSettings, the selected library shader, or the video track. */
internal class SpatialLoadPolicy(private val capacity: SpatialCapacity) {
    var mode = SpatialLoadMode.FULL
        private set
    private var base = SpatialLoadMode.FULL
    private var width = 0
    private var height = 0
    private var checkedAt: Long? = null
    private var lastDrops: Long? = null
    private var badWindows = 0
    private var stableMs = 0L

    fun due(nowMs: Long): Boolean = checkedAt?.let { nowMs - it >= INTERVAL_MS } ?: true

    /** Pause, seek and buffering interrupt the observation window, not the chosen quality. */
    fun interrupt() {
        checkedAt = null
        clearHistory()
    }

    private fun clearHistory() {
        lastDrops = null
        badWindows = 0
        stableMs = 0
    }

    private fun effectiveRate(fps: Double?, speed: Float) =
        (fps?.takeIf { it.isFinite() && it > 0 } ?: 30.0) *
            (speed.takeIf { it.isFinite() && it > 0 } ?: 1f)

    /** Use the same budget before the first MPV shader is compiled and during playback. */
    fun initialMode(width: Int, height: Int, fps: Double?, speed: Float): SpatialLoadMode =
        if (width.toDouble() * height * effectiveRate(fps, speed) > capacity.budget * 1_000_000.0)
            SpatialLoadMode.LIGHT else SpatialLoadMode.FULL

    fun observe(nowMs: Long, width: Int, height: Int, fps: Double?, speed: Float, dropped: Long?) {
        val elapsed = checkedAt?.let { nowMs - it }
        checkedAt = nowMs
        if (width <= 0 || height <= 0) {
            this.width = 0
            this.height = 0
            mode = SpatialLoadMode.FULL
            base = mode
            clearHistory()
            return
        }
        val rate = effectiveRate(fps, speed)
        val target = initialMode(width, height, fps, speed)
        if (this.width != width || this.height != height) {
            this.width = width
            this.height = height
            mode = target
            clearHistory()
        } else if (target != base) {
            // An estimated fps can fluctuate. Don't immediately undo a runtime downshift.
            if (target == SpatialLoadMode.LIGHT && mode == SpatialLoadMode.FULL) mode = target
        }
        base = target
        if (dropped == null || dropped < 0) {
            clearHistory()
            return
        }
        val previous = lastDrops
        if (previous == null || elapsed == null || elapsed !in INTERVAL_MS..(INTERVAL_MS * 2) ||
            dropped < previous) {
            clearHistory()
            lastDrops = dropped
            return
        }
        lastDrops = dropped
        val missed = dropped - previous
        val overloaded = missed >= 3 && missed >= rate * elapsed / 1000.0 * 0.04
        badWindows = if (overloaded) badWindows + 1 else 0
        stableMs = if (missed == 0L && mode != base) stableMs + elapsed else 0L
        if (badWindows >= 2) {
            mode = if (mode == SpatialLoadMode.FULL) SpatialLoadMode.LIGHT else SpatialLoadMode.BYPASS
            badWindows = 0
        } else if (stableMs >= 16_000L) {
            mode = if (mode == SpatialLoadMode.BYPASS) SpatialLoadMode.LIGHT else base
            stableMs = 0
        }
    }

    companion object {
        private const val INTERVAL_MS = 2_000L

        fun forDevice(context: Context): SpatialLoadPolicy {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memory = ActivityManager.MemoryInfo()
            manager?.getMemoryInfo(memory)
            val mediaClass = if (Build.VERSION.SDK_INT >= 31) Build.VERSION.MEDIA_PERFORMANCE_CLASS else 0
            return SpatialLoadPolicy(SpatialCapacity.estimate(manager?.isLowRamDevice == true,
                memory.totalMem / (1024 * 1024), Runtime.getRuntime().availableProcessors(), mediaClass))
        }
    }
}
