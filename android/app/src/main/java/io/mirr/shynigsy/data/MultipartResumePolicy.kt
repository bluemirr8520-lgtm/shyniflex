package io.mirr.shynigsy.data

/** A user's explicit restart/file choice and a completed server item always take precedence. */
internal fun mayRestoreMultipartResume(item: MediaItem, startOver: Boolean, explicitFile: Boolean,
    privateGranted: Boolean): Boolean = item.type == "movie" && item.id > 0 && item.libraryId > 0 &&
    (item.viewItemId ?: 0) > 0 && !item.watched && !startOver && !explicitFile &&
    item.navigationPartId == null && (!item.isSpoiler || privateGranted)

/** Require fresh server proof of the part, plus a usable position in the exact selected file. */
internal fun verifiedMultipartResumePosition(record: MultipartResume, parts: VerifiedMovieParts?,
    selectedPart: Int, actualDurationMs: Long, serverRevision: String?): Long? {
    if (parts == null || parts.partIds.isEmpty() || record.partId !in parts.partIds ||
        selectedPart != record.partId || record.positionMs < 0 || actualDurationMs < 0 ||
        serverRevision == null || record.serverRevision != serverRevision) return null
    if (actualDurationMs == 0L) return 0L.takeIf { record.positionMs == 0L }
    if (record.positionMs > actualDurationMs) return null
    // If the previous handoff failed at EOF, retry the last second so EOF can be observed again.
    return if (record.positionMs == actualDurationMs) (actualDurationMs - 1_000).coerceAtLeast(0)
        else record.positionMs
}
