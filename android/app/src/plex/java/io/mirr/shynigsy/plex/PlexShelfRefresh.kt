package io.mirr.shynigsy.plex

import java.io.IOException

/** PMS may cap page size. Keep the loaded prefix intact until its replacement is complete. */
internal suspend fun refreshPlexShelfPrefix(
    current: PlexPage.Shelf,
    read: suspend (PlexPage.Shelf, Boolean, Int) -> PlexPage.Shelf,
): PlexPage.Shelf {
    val target = current.nextOffset.coerceAtLeast(60)
    var latest = read(current, false, target)
    while (latest.hasMore && latest.nextOffset < target) {
        val next = read(latest, true, (target - latest.nextOffset).coerceAtLeast(60))
        if (next.nextOffset <= latest.nextOffset) throw IOException("라이브러리 다음 목록을 확인하지 못했습니다.")
        latest = next
    }
    if (latest.nextOffset < minOf(target, latest.total))
        throw IOException("라이브러리 전체 목록을 확인하지 못했습니다.")
    return latest
}
