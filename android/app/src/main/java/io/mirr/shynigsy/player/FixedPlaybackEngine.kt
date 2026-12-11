package io.mirr.shynigsy.player

import androidx.media3.common.C

/** Media3 may publish a track group before choosing a track, including while applying overrides. */
internal fun fixedExoUnsupportedAvType(tracks: List<ExtractedTrack>, renderedVideo: Boolean): Int? {
    for (type in listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)) {
        if (type == C.TRACK_TYPE_VIDEO && renderedVideo) continue
        val group = tracks.filter { it.type == type }
        if (group.isNotEmpty() && group.none { it.supported || it.selected }) return type
    }
    return null
}
