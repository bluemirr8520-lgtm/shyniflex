package io.mirr.shynigsy.player

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.view.PixelCopy
import android.view.SurfaceView
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Results contain only aggregate adjustments. Video pixels never leave this object or reach disk. */
internal data class VideoColorMatchProgress(
    val complete: Boolean,
    val insufficient: Boolean,
    val attempts: Int,
    val acceptedSamples: Int,
    val adjustment: VideoColorAdjustment,
    val levels: VideoColorLevels? = null,
)

/**
 * A short, bounded analysis after the first frame, not a continuous frame filter.
 * The host applies the result only AFTER completion, so a sample cannot learn its own correction.
 * Sampling a SurfaceView excludes Android menus/overlays; crop the edges and native subtitle area.
 */
internal class VideoColorSampler(
    private val main: Handler,
    level: Int,
    private val device: DeviceColorCalibration,
    private val surface: () -> SurfaceView?,
    private val canSample: () -> Boolean,
    private val onProgress: (VideoColorMatchProgress) -> Unit,
) {
    private val normalizer = VideoColorNormalizer(level)
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "VideoColorSample").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    @Volatile private var closed = false
    private var started = false
    private var inFlight = false
    private var preview = false
    private val intervalMs get() = if (preview) 650L else 3_000L
    private fun progress() = VideoColorMatchProgress(normalizer.complete, normalizer.insufficient,
        normalizer.attempts, normalizer.acceptedSamples, normalizer.adjustment, normalizer.levels)
    private var lastProgress = VideoColorMatchProgress(false, false, 0, 0, VideoColorAdjustment())
    private val capture = Runnable { captureNext() }
    private val deadline = Runnable {
        if (!closed) {
            onProgress(lastProgress.copy(complete = true, insufficient = true, adjustment = VideoColorAdjustment()))
            stop()
        }
    }

    fun start(preview: Boolean = false) {
        if (closed || started) return
        started = true
        this.preview = preview
        main.postDelayed(capture, if (preview) 450L else 4_000L)
        main.postDelayed(deadline, 35_000L)
    }

    /** Opening the panel accelerates a pending run without losing accepted samples. */
    fun previewNow() {
        if (closed || !started || preview) return
        preview = true
        if (!inFlight) {
            main.removeCallbacks(capture)
            main.postDelayed(capture, 450L)
        }
    }

    fun stop() {
        closed = true
        main.removeCallbacks(capture)
        main.removeCallbacks(deadline)
        // A queued copy callback still owns its bitmap and will recycle it on arrival.
        worker.shutdown()
    }

    private fun captureNext() {
        if (closed || inFlight) return
        val source = surface()
        if (!canSample()) {
            main.postDelayed(capture, intervalMs)
            return
        }
        if (source == null || !source.isAttachedToWindow || !source.holder.surface.isValid ||
            source.width < 16 || source.height < 16) {
            failedCopy()
            return
        }
        val crop = Rect(source.width / 10, source.height * 12 / 100,
            source.width * 9 / 10, source.height * 74 / 100)
        val bitmap = Bitmap.createBitmap(96, 54, Bitmap.Config.ARGB_8888)
        inFlight = true
        try {
            PixelCopy.request(source, crop, bitmap, { result ->
                if (closed) {
                    bitmap.recycle()
                    inFlight = false
                    return@request
                }
                try {
                    worker.execute {
                        val progress = try {
                            if (closed) null else {
                                if (result == PixelCopy.SUCCESS) {
                                    val pixels = IntArray(bitmap.width * bitmap.height)
                                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                                    normalizer.offer(pixels, device)
                                } else normalizer.failSample()
                                progress()
                            }
                        } catch (_: RuntimeException) {
                            if (closed) null else {
                                normalizer.failSample()
                                progress()
                            }
                        } finally {
                            bitmap.recycle()
                        }
                        main.post {
                            inFlight = false
                            if (!closed && progress != null) {
                                lastProgress = progress
                                onProgress(progress)
                                if (!closed && !progress.complete) main.postDelayed(capture, intervalMs)
                                else stop()
                            }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    bitmap.recycle()
                    inFlight = false
                }
            }, main)
        } catch (_: RuntimeException) {
            bitmap.recycle()
            inFlight = false
            failedCopy()
        }
    }

    private fun failedCopy() {
        if (closed) return
        inFlight = true
        try {
            worker.execute {
                if (closed) return@execute
                normalizer.failSample()
                val progress = progress()
                main.post {
                    inFlight = false
                    if (!closed) {
                        lastProgress = progress
                        onProgress(progress)
                        if (!closed && !progress.complete) main.postDelayed(capture, intervalMs)
                        else stop()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            inFlight = false
        }
    }
}
