package io.mirr.shynigsy.player.subtitles

import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SubtitleTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class SubtitleOverlayOwner(val server: String, val account: String?, val library: Int,
    val item: Int, val part: Int, val view: Int?, val session: String?) {
    override fun toString(): String = "SubtitleOverlayOwner(redacted)"
}

/**
 * One activity-local full extraction. HLS seeks replace the video session, but the
 * complete subtitle is tied to the original file clock. Do not cache fragments,
 * private media, arbitrary URLs, failed calls or an unverified list selection.
 * Access is serialized by the player's main dispatcher.
 */
internal class ConvertedSubtitleLoad {
    private class Key(val owner: SubtitleOverlayOwner, val context: String, val id: Int, val format: String?)
    private var key: Key? = null
    private var pending: Deferred<SubtitleTimeline>? = null

    fun clear() {
        pending?.cancel()
        pending = null
        key = null
    }

    fun request(scope: CoroutineScope, owner: SubtitleOverlayOwner, spec: PlaybackSpec, track: SubtitleTrack,
        load: suspend () -> SubtitleTimeline): Deferred<SubtitleTimeline>? {
        val context = spec.progressToken
        if (!spec.isServerConversion || spec.sourceItem?.isSpoiler != false || context.isNullOrBlank() ||
            spec.sessionId.isNullOrBlank() || spec.partId <= 0 || track.id <= 0 || track.source != "external" ||
            track.fallbackUrl != null || track.url.toHttpUrlOrNull()?.encodedPath != "/subtitles/track/${track.id}.vtt" ||
            spec.subtitles.singleOrNull { it.id == track.id } != track) {
            clear()
            return null
        }
        val last = key
        if (last != null && last.owner == owner && last.context == context && last.id == track.id &&
            last.format == track.format) pending?.takeUnless { it.isCancelled }?.let { return it }
        clear()
        key = Key(owner, context, track.id, track.format)
        return scope.async { load() }.also { pending = it }
    }
}
