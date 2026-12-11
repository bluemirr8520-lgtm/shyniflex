package io.mirr.shynigsy.plex

import io.mirr.shynigsy.data.MediaVersion

/** Keep an explicit file selection; otherwise use the file containing Plex's resume position. */
internal fun preservedPlexPartSelection(versions: List<MediaVersion>, selectedPartId: Int?, defaultPartId: Int?): Int? {
    val parts = versions.map { it.partId }.filter { it > 0 }
    return selectedPartId?.takeIf { it in parts } ?: defaultPartId?.takeIf { it in parts } ?: parts.firstOrNull()
}
