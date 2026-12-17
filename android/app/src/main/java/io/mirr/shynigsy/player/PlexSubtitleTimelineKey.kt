package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SubtitleTrack
import io.mirr.shynigsy.data.isPlexExtractedText
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class SubtitleOverlayOwner(val server: String, val account: String?, val library: Int,
    val item: Int, val part: Int, val view: Int?, val session: String?) {
    override fun toString(): String = "SubtitleOverlayOwner(redacted)"
}

/** In-memory identity for a completed full-part text timeline, never the encoder session. */
internal data class PlexSubtitleTimelineKey private constructor(
    private val owner: SubtitleOverlayOwner,
    private val epoch: Long,
    private val track: SubtitleTrack,
) {
    override fun toString(): String = "PlexSubtitleTimelineKey(redacted)"

    companion object {
        fun capture(owner: SubtitleOverlayOwner, epoch: Long?, spec: PlaybackSpec, selectedId: Int?,
            headersFor: (String) -> Map<String, String>): PlexSubtitleTimelineKey? {
            if (epoch == null || owner.account.isNullOrBlank() || owner.session.isNullOrBlank() ||
                !spec.isServerConversion || spec.partId <= 0 || spec.sessionId != owner.session ||
                spec.itemId != owner.item || spec.libraryId != owner.library || spec.partId != owner.part ||
                spec.viewItemId != owner.view || selectedId == null) return null
            val track = spec.subtitles.singleOrNull { it.id == selectedId } ?: return null
            if (headersFor(track.url)["X-Plex-Token"] != owner.account || track.headers.isNotEmpty() ||
                track.fallbackUrl != null) return null
            val stable = when {
                track.isPlexExtractedText -> {
                    val url = track.url.toHttpUrlOrNull() ?: return null
                    if (!url.encodedPath.endsWith("/video/:/transcode/universal/subtitles") ||
                        url.queryParameter("offset") != "0" || url.queryParameter("subtitles") != "sidecar" ||
                        url.queryParameter("path") != "/library/metadata/${spec.itemId}" ||
                        url.queryParameter("subtitleStreamID") != selectedId.toString()) return null
                    // Only the random extraction session may change. Keep media/part indexes,
                    // output profile and all source track metadata in the comparison.
                    track.copy(url = url.newBuilder().removeAllQueryParameters("session")
                        .removeAllQueryParameters("transcodeSessionId").build().toString())
                }
                track.source == "external" -> track
                else -> return null
            }
            return PlexSubtitleTimelineKey(owner, epoch, stable)
        }
    }
}
