package io.mirr.shynigsy.player.mpv

import org.json.JSONException
import org.json.JSONObject
import kotlin.math.abs

/** A native cache range belongs to one progressive conversion response, not the source movie. */
internal data class MpvCachedConversionSeek(val sourceMs: Long, val localMs: Long) {
    fun landed(nativeSeconds: Double?): Boolean =
        nativeSeconds != null && nativeSeconds >= 0 && abs(nativeSeconds * 1000 - localMs) <= 1_500

    companion object {
        fun plan(
            timeline: ServerConversionTimeline,
            targetMs: Long,
            nativeSeconds: Double?,
            cacheState: String?,
        ): MpvCachedConversionSeek? {
            val duration = timeline.duration(null) ?: return null
            if (targetMs < timeline.streamStartPositionMs || targetMs >= duration - 2_000 ||
                nativeSeconds == null || !nativeSeconds.isFinite() || nativeSeconds < 0 ||
                cacheState.isNullOrBlank()) return null
            val localMs = targetMs - timeline.streamStartPositionMs
            val target = localMs / 1000.0
            val state = try { JSONObject(cacheState) } catch (_: JSONException) { return null }
            if (state.opt("underrun") != false || state.has("debug-seeking")) return null
            val ranges = state.optJSONArray("seekable-ranges") ?: return null
            // Do not use demuxer-cache-duration or the source duration as a seek
            // boundary. A gap, evicted keyframe or wrong clock can require another request.
            for (i in 0 until ranges.length()) {
                val range = ranges.optJSONObject(i) ?: continue
                val start = (range.opt("start") as? Number)?.toDouble() ?: continue
                val end = (range.opt("end") as? Number)?.toDouble() ?: continue
                if (start.isFinite() && end.isFinite() && nativeSeconds in start..end &&
                    target >= start + 2.0 && target <= end - 2.0) {
                    return MpvCachedConversionSeek(targetMs, localMs)
                }
            }
            return null
        }
    }
}
