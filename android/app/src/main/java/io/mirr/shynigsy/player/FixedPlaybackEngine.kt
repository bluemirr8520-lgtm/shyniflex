package io.mirr.shynigsy.player

import androidx.media3.common.C

/** Exo validates its own selected AV tracks. Text availability is a separate user-visible state. */
internal fun fixedExoAvTracksPlayable(tracks: List<ExtractedTrack>): Boolean {
    val video = tracks.filter { it.type == C.TRACK_TYPE_VIDEO && it.selected }
    if (video.isEmpty() || video.any { !it.supported }) return false
    val audio = tracks.filter { it.type == C.TRACK_TYPE_AUDIO }
    return audio.isEmpty() || audio.any { it.selected && it.supported }
}
