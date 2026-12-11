package io.mirr.shynigsy.data

/** Plex watch state belongs to the metadata item, never to an individual physical Part. */
internal fun canCompletePlexItem(spec: PlaybackSpec): Boolean {
    if (spec.plexPartCount == 1) return spec.plexPartIndex == 0
    if (spec.plexPartCount < 1 || spec.plexPartIndex != spec.plexPartCount - 1) return false
    val offset = spec.plexTimelineOffsetMs ?: return false
    val total = spec.plexTimelineDurationMs
    // Keep unknown or inconsistent timelines from promoting one file's EOF to whole-item watched.
    return offset >= 0 && total > offset && spec.durationMs > 0 && spec.durationMs == total - offset
}

/** File-local completion gates must not inherit a sibling file's threshold or seek baseline. */
internal fun plexPlaybackCompletionKey(spec: PlaybackSpec): String =
    "${spec.libraryId}:${spec.itemId}:${spec.viewItemId}:${spec.partId}"
