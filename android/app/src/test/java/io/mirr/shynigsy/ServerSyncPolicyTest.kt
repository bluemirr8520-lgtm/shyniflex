package io.mirr.shynigsy

import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaDetails
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaWatchState
import org.junit.Assert.*
import org.junit.Test

class ServerSyncPolicyTest {
    private val movie = MediaItem(5, 2, "화면의 제목", "movie", viewItemId = 22, durationMs = 90_000)

    @Test fun successfulRefreshesHaveIndependentBoundedWatchAndCatalogDeadlines() {
        val schedule = ServerSyncSchedule()
        assertTrue(schedule.catalogDue(0))
        schedule.started(0, catalog = true)
        schedule.finished(1_000, catalog = true, success = true)
        assertFalse(schedule.watchDue(20_999))
        assertTrue(schedule.watchDue(21_000))
        schedule.finished(22_000, catalog = false, success = true)
        assertFalse(schedule.catalogDue(60_999))
        assertTrue(schedule.catalogDue(61_000))
        assertFalse(schedule.watchDue(41_999))
    }

    @Test fun failedServerBacksOffAndSuccessRestoresNormalCadence() {
        val schedule = ServerSyncSchedule()
        schedule.finished(0, catalog = true, success = false)
        assertFalse(schedule.watchDue(39_999))
        assertTrue(schedule.watchDue(40_000))
        assertFalse(schedule.catalogDue(119_999))
        schedule.finished(120_000, catalog = true, success = false)
        schedule.finished(360_000, catalog = true, success = false)
        assertFalse(schedule.catalogDue(599_999))
        assertTrue(schedule.catalogDue(600_000))
        schedule.finished(600_000, catalog = true, success = true)
        assertTrue(schedule.watchDue(620_000))
        assertTrue(schedule.catalogDue(660_000))
        schedule.reset()
        assertTrue(schedule.catalogDue(1))
    }

    @Test fun homeDoesNotFetchEveryRecentShelfAndCurrentDetailTakesPriority() {
        val recent = (100..500).map { movie.copy(id = it) }
        val base = AppState(recentItems = recent, continueItems = listOf(movie), items = recent)
        assertEquals(listOf(movie), watchSyncTargets(base, null))
        val detail = movie.copy(id = 8, type = "episode")
        val state = base.copy(detailStack = listOf(MediaDetails(detail, children = recent)))
        val result = watchSyncTargets(state, movie)
        assertEquals(100, result.size)
        assertEquals(listOf(movie, detail), result.take(2))
    }

    @Test fun localMultipartAndLockedPrivateRowsNeverEnterServerHistoryRefresh() {
        val local = movie.copy(localResumeOnly = true, resumeMs = 80_000)
        val private = movie.copy(id = 6, isSpoiler = true)
        val state = AppState(library = Library(2, "목록", "movie"), items = listOf(local, private, movie))
        assertEquals(listOf(movie), watchSyncTargets(state, local))
        assertEquals(listOf(private, movie), watchSyncTargets(state.copy(spoilerUnlocked = true), null))
    }

    @Test fun historyMergeKeepsMetadataExactViewAndLocalMultipartResume() {
        val sameIdOtherView = movie.copy(viewItemId = 23)
        val private = movie.copy(isSpoiler = true)
        val local = movie.copy(localResumeOnly = true, resumeMs = 80_000)
        val state = AppState(items = listOf(movie, sameIdOtherView, private, local), recentItems = listOf(movie),
            searchItems = listOf(movie), detailStack = listOf(MediaDetails(movie)))
        val update = movie.copy(title = "이전 제목", poster = "old", durationMs = 1, watched = true,
            watchState = MediaWatchState.WATCHED, resumeMs = 0)
        val result = applyWatchSync(state, listOf(update))
        val expected = movie.copy(watched = true, watchState = MediaWatchState.WATCHED)
        assertEquals(listOf(expected, sameIdOtherView, private, local), result.items)
        assertEquals(expected, result.recentItems.single())
        assertEquals(expected, result.searchItems.single())
        assertEquals(expected, result.detailStack.single().item)
    }

    @Test fun emptyServerHistoryCanRemoveAFormerBadgeAndResume() {
        val old = movie.copy(watched = true, resumeMs = 80_000, watchState = MediaWatchState.WATCHED)
        val result = applyWatchSync(AppState(items = listOf(old)), listOf(movie.copy(watchState = MediaWatchState.UNWATCHED)))
        assertFalse(result.items.single().watched)
        assertEquals(0L, result.items.single().resumeMs)
        assertEquals(MediaWatchState.UNWATCHED, result.items.single().watchState)
    }

    @Test fun collectionManualChoiceProtectsImmediateRereadButExpiresForOtherDevices() {
        assertTrue(retainCollectionWatchOverride(100, 100))
        assertTrue(retainCollectionWatchOverride(100, 60_099))
        assertFalse(retainCollectionWatchOverride(100, 60_100))
        assertFalse(retainCollectionWatchOverride(100, 50))
    }
}
