package io.mirr.shynigsy.plex

import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PlexShelfRefreshTest {
    private val library = Library(1, "Library", "movie")
    private fun rows(start: Int, end: Int) = (start until end).map { MediaItem(it + 1, 1, "Item $it", "movie") }

    @Test fun indexJumpRefreshOnlyReadsItsLoadedWindowAndPreservesTheScrollRevision() = runBlocking {
        val original = PlexPage.Shelf(library, rows(9_000, 9_120), 9_120, true, 10_000,
            startOffset = 9_000, indexJumpRevision = 3)
        val starts = mutableListOf<Int>()
        val sizes = mutableListOf<Int>()
        val refreshed = refreshPlexShelfPrefix(original) { shelf, append, requested ->
            val start = if (append) shelf.nextOffset else shelf.startOffset
            starts += start
            sizes += requested
            val end = start + 60
            shelf.copy(items = (if (append) shelf.items else emptyList()) + rows(start, end),
                nextOffset = end, hasMore = true)
        }
        assertEquals(listOf(9_000, 9_060), starts)
        assertEquals(listOf(120, 60), sizes)
        assertEquals(original.items, refreshed.items)
        assertEquals(3, refreshed.indexJumpRevision)
        assertEquals(9_000, refreshed.startOffset)
    }

    @Test fun cappedServerPagesPreserveTheFullScrolledPrefix() = runBlocking {
        val original = PlexPage.Shelf(library, rows(0, 180), 180, true, 300)
        val requests = mutableListOf<Pair<Boolean, Int>>()
        val refreshed = refreshPlexShelfPrefix(original) { shelf, append, requested ->
            requests += append to requested
            val start = if (append) shelf.nextOffset else 0
            val end = start + 60
            shelf.copy(items = (if (append) shelf.items else emptyList()) + rows(start, end),
                nextOffset = end, hasMore = end < 300, total = 300)
        }
        assertEquals(listOf(false to 180, true to 120, true to 60), requests)
        assertEquals(original.items.map { it.id }, refreshed.items.map { it.id })
        assertEquals(180, refreshed.nextOffset)
    }

    @Test fun deletingWorksOnServerDoesNotFetchPastTheNewEnd() = runBlocking {
        var requests = 0
        val original = PlexPage.Shelf(library, rows(0, 180), 180, true, 300)
        val refreshed = refreshPlexShelfPrefix(original) { shelf, _, _ ->
            requests++
            shelf.copy(items = rows(0, 35), nextOffset = 35, total = 35, hasMore = false)
        }
        assertEquals(1, requests)
        assertEquals(35, refreshed.items.size)
        assertFalse(refreshed.hasMore)
    }

    @Test fun failedOrRepeatingContinuationDoesNotReplaceTheVisibleSnapshot() = runBlocking {
        val original = PlexPage.Shelf(library, rows(0, 180), 180, true, 300)
        var published = original
        try {
            published = refreshPlexShelfPrefix(original) { shelf, append, _ ->
                if (append) shelf else shelf.copy(items = rows(0, 60), nextOffset = 60)
            }
            fail("Repeated offset must fail rather than publish a truncated prefix")
        } catch (_: IOException) { }
        assertSame(original, published)
    }

    @Test fun emptyContinuationWithAnUnchangedTotalDoesNotTruncateTheSnapshot() = runBlocking {
        val original = PlexPage.Shelf(library, rows(0, 180), 180, true, 300)
        var published = original
        try {
            published = refreshPlexShelfPrefix(original) { shelf, append, _ ->
                if (append) shelf.copy(hasMore = false)
                else shelf.copy(items = rows(0, 60), nextOffset = 60)
            }
            fail("An empty middle page cannot complete the loaded prefix")
        } catch (_: IOException) { }
        assertSame(original, published)
    }

    @Test fun emptyFirstPageWithAPositiveTotalDoesNotEraseTheVisibleSnapshot() = runBlocking {
        val original = PlexPage.Shelf(library, rows(0, 180), 180, true, 300)
        var published = original
        try {
            published = refreshPlexShelfPrefix(original) { shelf, _, _ ->
                shelf.copy(items = emptyList(), nextOffset = 0, hasMore = false)
            }
            fail("An empty first page with total=300 is not an empty library")
        } catch (_: IOException) { }
        assertSame(original, published)
    }
}
