package io.mirr.shynigsy.player.mpv

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.view.Display
import io.mirr.shynigsy.player.HdrMidtones

/** Only transform a positively identified, hardware-decoded PQ signal. mpv may expose
 * Dolby Vision as an ordinary HEVC base layer, and HDR10+ as per-scene metadata. */
internal fun mpvMidtoneVideo(allowed: Boolean, hardwareCodecs: Collection<String>,
    property: (String) -> String?): Boolean {
    if (!allowed || property("video-params/gamma") != "pq" ||
        property("video-params/primaries") != "bt.2020" ||
        property("hwdec-current") !in setOf("mediacodec-copy", "mediacodec")) return false
    val codec = property("current-tracks/video/codec") ?: property("video-format") ?: return false
    if (codec !in hardwareCodecs || codec !in setOf("hevc", "h264", "av1", "vp9")) return false
    // With the normal "no" setting mpv draws captions after the output pass.
    // Explicit blending would bake native subtitles into the enhanced image.
    if (property("blend-subtitles") in setOf("yes", "video")) return false
    fun absentOrZero(key: String): Boolean {
        val value = property(key)
        return value.isNullOrBlank() || value.toDoubleOrNull() == 0.0
    }
    return property("video-params/colormatrix") in setOf("bt.2020-ncl", "bt.2020-cl", "rgb") &&
        property("current-tracks/video/dolby-vision-profile").isNullOrBlank() &&
        absentOrZero("video-params/scene-avg") && absentOrZero("video-params/scene-max-r") &&
        absentOrZero("video-params/scene-max-g") && absentOrZero("video-params/scene-max-b")
}

/** Check the options the native runtime actually accepted, after its window reopened. */
internal fun mpvMidtoneOutput(property: (String) -> String?): Boolean =
    property("current-vo") == "gpu" && property("vo-configured") in setOf("yes", "true") &&
        property("android-surface-colorspace") == "bt2020-pq" &&
        property("egl-output-format") in setOf("rgb10_a2", "rgba16f") &&
        property("target-prim") == "bt.2020" && property("target-trc") == "pq"

/** OUTPUT receives PQ/BT.2020 after scaling and color management, before dither and OSD.
 * A UHD source on a 1080p surface now shades a quarter as many pixels. */
internal fun mpvMidtoneSource(profile: HdrMidtones.Profile): String =
    """//!HOOK OUTPUT
        |//!BIND HOOKED
        |//!DESC HDR10 midtones
        |${HdrMidtones.pqGlsl(profile)}
        |vec4 hook() {
        |    vec4 c = HOOKED_tex(HOOKED_pos);
        |    return vec4(liftPqMidtones(c.rgb), c.a);
        |}
    """.trimMargin()

/**
 * Main-thread handoff to the existing PQ pass. A slider cannot opt a stream into
 * HDR. Only a verified window supplies the automatic profile, and losing it
 * cancels any queued edit. The latest preference survives until the next window.
 */
internal class MpvHdrPreview(
    private val clock: () -> Long,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val install: (HdrMidtones.Profile?) -> Unit,
) : Runnable {
    var automatic: HdrMidtones.Profile? = null
        private set
    private var percent: Int? = null
    private var pending = false
    private var nextPreviewMs = 0L

    fun output(profile: HdrMidtones.Profile?) {
        if (automatic == profile) return
        if (pending) cancel(this)
        pending = false
        automatic = profile
        nextPreviewMs = 0L
        install(profile?.let { HdrMidtones.withOverride(it, percent) })
    }

    fun adjust(value: Int?) {
        if (percent == value) return
        percent = value
        if (automatic == null || pending) return
        // Preview immediately, then coalesce repeats without pushing out the deadline.
        if (clock() >= nextPreviewMs) run() else {
            pending = true
            schedule(this, nextPreviewMs)
        }
    }

    override fun run() {
        pending = false
        val profile = automatic ?: return
        nextPreviewMs = clock() + 100L
        install(HdrMidtones.withOverride(profile, percent))
    }
}

/** Observe the existing one-second playback timer. Skip shader compilation and
 * decoder startup, then require two consecutive lossy windows. The player owns
 * the per-source rejection so that a seek cannot re-enable a failed hook. */
internal class MpvHdrDropGuard {
    private var since: Long? = null
    private var baseline: Long? = null
    private var previousLoss = false

    fun reset(nowMs: Long? = null) {
        since = nowMs
        baseline = null
        previousLoss = false
    }

    // A live gain change must not repeatedly restart the warm-up period.
    fun installed(nowMs: Long) {
        if (since == null) reset(nowMs)
    }

    fun due(nowMs: Long): Boolean {
        val start = since ?: run { reset(nowMs); return false }
        return nowMs - start >= if (baseline == null) 3_000L else 1_500L
    }

    fun observe(nowMs: Long, drops: Long?, fps: Double?, speed: Float): Boolean {
        if (!due(nowMs)) return false
        val elapsed = nowMs - checkNotNull(since)
        val last = baseline
        if (drops == null || drops < 0 || last != null && (drops < last || elapsed > 3_000L)) {
            reset(nowMs)
            return false
        }
        since = nowMs
        baseline = drops
        if (last == null) return false
        val rate = (fps?.takeIf { it.isFinite() && it > 0.0 } ?: 30.0) *
            (speed.takeIf { it.isFinite() && it > 0f } ?: 1f)
        val missed = drops - last
        val loss = missed >= 4 && missed >= rate * elapsed / 1000.0 * 0.06
        val reject = previousLoss && loss
        previousLoss = loss
        return reject
    }
}

/** A window can keep the same geometry when the attached TV changes. */
internal class MpvHdrDisplayListener(context: Context, private val handler: Handler,
    private val onChange: () -> Unit) : DisplayManager.DisplayListener {
    private val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private var observed: Int? = null

    fun observe(display: Display?) {
        val id = display?.displayId
        if (observed == id) return
        if (observed != null) manager?.unregisterDisplayListener(this)
        observed = id
        if (id != null) manager?.registerDisplayListener(this, handler)
    }

    override fun onDisplayChanged(displayId: Int) { if (observed == displayId) onChange() }
    override fun onDisplayRemoved(displayId: Int) = onDisplayChanged(displayId)
    override fun onDisplayAdded(displayId: Int) = onDisplayChanged(displayId)
}
