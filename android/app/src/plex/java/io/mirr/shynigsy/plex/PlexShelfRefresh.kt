package io.mirr.shynigsy.plex

import java.io.IOException

/** PMS may cap page size. Refresh only the visible window, including an index jump's starting offset. */
internal suspend fun refreshPlexShelfPrefix(
    current: PlexPage.Shelf,
    read: suspend (PlexPage.Shelf, Boolean, Int) -> PlexPage.Shelf,
): PlexPage.Shelf {
    val loadedCount = (current.nextOffset - current.startOffset).coerceAtLeast(60)
    val target = current.startOffset.toLong().plus(loadedCount).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    var latest = read(current, false, loadedCount)
    while (latest.hasMore && latest.nextOffset < target) {
        val next = read(latest, true, (target - latest.nextOffset).coerceAtLeast(60))
        if (next.nextOffset <= latest.nextOffset) throw IOException("라이브러리 다음 목록을 확인하지 못했습니다.")
        latest = next
    }
    if (latest.nextOffset < minOf(target, latest.total))
        throw IOException("라이브러리 전체 목록을 확인하지 못했습니다.")
    return latest
}
