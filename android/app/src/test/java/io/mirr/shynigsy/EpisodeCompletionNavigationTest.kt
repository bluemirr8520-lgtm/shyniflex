package io.mirr.shynigsy

import io.mirr.shynigsy.data.MediaDetails
import io.mirr.shynigsy.data.MediaItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EpisodeCompletionNavigationTest {
    private val episode = MediaItem(42, 8, "episode", "episode", viewItemId = 51, showId = 19, seasonNumber = 2)
    private val show = MediaItem(19, 8, "show", "show", viewItemId = 51)
    private val detail = MediaDetails(show, listOf(episode))

    @Test fun restoresExistingSeriesFromEpisodeDetailOrLaterEpisode() {
        val season = MediaItem(2, 8, "Season 2", "season", showId = 19, seasonNumber = 2)
        val stack = listOf(detail.copy(seasons = listOf(season)), MediaDetails(episode))
        assertEquals(0, completedEpisodeSeriesIndex(stack, episode))
        assertEquals(0, completedEpisodeSeriesIndex(stack, episode.copy(id = 43)))
        // Series and episode View item IDs are not necessarily identical.
        assertEquals(0, completedEpisodeSeriesIndex(stack, episode.copy(id = 43, viewItemId = 52)))
        assertTrue(verifiedEpisodeInSeries(detail, episode))
    }

    @Test fun unknownOrAmbiguousSeasonDoesNotReuseTheWrongEpisodeList() {
        val later = episode.copy(id = 43, viewItemId = 52)
        assertNull(completedEpisodeSeriesIndex(listOf(detail), later))
        val season = MediaItem(2, 8, "Season 2", "season", showId = 19, seasonNumber = 2)
        assertNull(completedEpisodeSeriesIndex(listOf(detail.copy(seasons = listOf(season, season.copy(id = 3)))), later))
        assertNull(completedEpisodeSeriesIndex(listOf(detail.copy(seasons = listOf(season))), later.copy(seasonNumber = null)))
    }

    @Test fun rejectsWrongLibraryViewShowOrPrivateScope() {
        val alternatives = listOf(episode.copy(libraryId = 9), episode.copy(viewItemId = 52),
            episode.copy(showId = 20), episode.copy(isSpoiler = true), episode.copy(viewItemId = null))
        alternatives.forEach { other ->
            assertNull(completedEpisodeSeriesIndex(listOf(detail), other))
            assertFalse(verifiedEpisodeInSeries(detail, other))
        }
    }

    @Test fun missingShowMayUseOnlyAnExactExistingChild() {
        val noShow = episode.copy(showId = null)
        assertEquals(0, completedEpisodeSeriesIndex(listOf(detail), noShow))
        assertNull(completedEpisodeSeriesIndex(listOf(detail), noShow.copy(id = 999)))
        assertFalse(verifiedEpisodeInSeries(detail, noShow))
    }

    @Test fun freshSeriesRequiresMatchingEpisodeAndView() {
        assertFalse(verifiedEpisodeInSeries(detail.copy(children = emptyList()), episode))
        assertFalse(verifiedEpisodeInSeries(detail.copy(children = listOf(episode.copy(viewItemId = 99))), episode))
        assertFalse(verifiedEpisodeInSeries(detail.copy(item = show.copy(id = 20)), episode))
        assertFalse(verifiedEpisodeInSeries(detail.copy(children = listOf(episode.copy(id = 99))), episode))
    }

    @Test fun privateGrantRotationRequiresFreshServerVerification() {
        val privateEpisode = episode.copy(isSpoiler = true)
        assertTrue(mayReuseCompletedSeries(privateEpisode, 3, 3))
        assertFalse(mayReuseCompletedSeries(privateEpisode, 3, 4))
        assertFalse(mayReuseCompletedSeries(privateEpisode, null, 4))
        assertTrue(mayReuseCompletedSeries(episode, null, 4))
    }

    @Test fun homeEpisodeWithoutSeasonFindsTheExactEpisodeInALaterSeason() = runBlocking {
        val first = MediaItem(1, 8, "Season 1", "season", viewItemId = 51, showId = 19, seasonNumber = 1)
        val second = first.copy(id = 2, title = "Season 2", seasonNumber = 2)
        val visits = mutableListOf<Int>()
        val result = findCompletedEpisodeSeries(MediaDetails(show, listOf(first, second)), episode.copy(seasonNumber = null)) {
            visits += it.id
            if (it.id == 2) listOf(episode) else listOf(episode.copy(id = 99))
        }
        assertEquals(listOf(1, 2), visits)
        assertEquals(2, result?.selectedSeasonId)
        assertEquals(listOf(episode), result?.children)
    }

    @Test fun staleSeasonHintFallsBackWithoutAcceptingOtherViewOrEpisode() = runBlocking {
        val first = MediaItem(1, 8, "Season 1", "season", viewItemId = 51, showId = 19, seasonNumber = 1)
        val second = first.copy(id = 2, title = "Season 2", seasonNumber = 2)
        val visits = mutableListOf<Int>()
        val result = findCompletedEpisodeSeries(MediaDetails(show, listOf(first, second)), episode.copy(seasonNumber = 1)) {
            visits += it.id
            if (it.id == 1) listOf(episode.copy(viewItemId = 99)) else listOf(episode)
        }
        assertEquals(listOf(1, 2), visits)
        assertEquals(2, result?.selectedSeasonId)
        val absent = findCompletedEpisodeSeries(MediaDetails(show, listOf(first, second)), episode) {
            listOf(episode.copy(viewItemId = 99))
        }
        assertNull(absent)
    }

    @Test fun missingEpisodeViewIsRecoveredOnlyForTheUniqueCompletedEpisode() = runBlocking {
        val season = MediaItem(2, 8, "Season 2", "season", showId = 19, seasonNumber = 2)
        val series = MediaDetails(show, listOf(season))
        val recovered = findCompletedEpisodeSeries(series, episode) { listOf(episode.copy(viewItemId = null)) }
        assertEquals(episode.viewItemId, recovered?.children?.single()?.viewItemId)

        val conflicting = findCompletedEpisodeSeries(series, episode) { listOf(episode.copy(viewItemId = 99)) }
        assertNull(conflicting)
        val ambiguous = findCompletedEpisodeSeries(series, episode) {
            listOf(episode.copy(viewItemId = null), episode.copy(viewItemId = 99))
        }
        assertNull(ambiguous)
        val wrongShow = findCompletedEpisodeSeries(series.copy(item = show.copy(id = 20)), episode) {
            listOf(episode.copy(viewItemId = null))
        }
        assertNull(wrongShow)
    }

    @Test fun sameSeasonCanBeBrowsedWhenVersionUsesDifferentEpisodeAndViewIds() = runBlocking {
        val first = MediaItem(1, 8, "Season 1", "season", showId = 19, seasonNumber = 1)
        val second = first.copy(id = 2, title = "Season 2", seasonNumber = 2)
        val representative = episode.copy(id = 43, viewItemId = 52)
        val seen = mutableListOf<Int>()
        val restored = fallbackCompletedEpisodeSeries(MediaDetails(show, listOf(first, second)), episode) {
            seen += it.id
            listOf(representative)
        }
        assertEquals(listOf(2), seen)
        assertEquals(2, restored?.selectedSeasonId)
        // Do not manufacture an alias for the completed episode or grant it playback.
        assertEquals(listOf(representative), restored?.children)
        assertFalse(verifiedEpisodeInSeries(restored!!, episode))
    }

    @Test fun fallbackOpensFirstSeasonForBrowsingWhenHintIsUnknownOrAmbiguous() = runBlocking {
        val first = MediaItem(1, 8, "Season 2", "season", showId = 19, seasonNumber = 2)
        val second = first.copy(id = 2)
        for (value in listOf(episode.copy(seasonNumber = null), episode)) {
            val visits = mutableListOf<Int>()
            val restored = fallbackCompletedEpisodeSeries(MediaDetails(show, listOf(first, second)), value) {
                visits += it.id
                listOf(episode.copy(id = 43, viewItemId = 52))
            }
            assertEquals(listOf(1), visits)
            assertEquals(listOf(first, second), restored?.seasons)
            assertEquals(1, restored?.selectedSeasonId)
            assertEquals(43, restored?.children?.single()?.id)
            assertFalse(verifiedEpisodeInSeries(restored!!, value))
        }
    }

    @Test fun boundedRestoreChecksOnlyUniqueHintAndDoesNotScanAllSeasons() = runBlocking {
        val first = MediaItem(1, 8, "Season 1", "season", showId = 19, seasonNumber = 1)
        val second = first.copy(id = 2, title = "Season 2", seasonNumber = 2)
        val visits = mutableListOf<Int>()
        val result = findCompletedEpisodeSeries(MediaDetails(show, listOf(first, second)), episode,
            searchOtherSeasons = false) {
            visits += it.id
            listOf(episode.copy(id = 43, viewItemId = 52))
        }
        assertNull(result)
        assertEquals(listOf(2), visits)
        val unknown = findCompletedEpisodeSeries(MediaDetails(show, listOf(first, second)),
            episode.copy(seasonNumber = null), searchOtherSeasons = false) {
            fail("unknown hint must not scan seasons")
            emptyList()
        }
        assertNull(unknown)
    }

    @Test fun fallbackRejectsWrongScopeAndNeverLoadsAnotherShow() = runBlocking {
        val season = MediaItem(2, 8, "Season 2", "season", showId = 19, seasonNumber = 2)
        val valid = MediaDetails(show, listOf(season))
        val rejected = listOf(valid.copy(item = show.copy(id = 20)), valid.copy(item = show.copy(libraryId = 9)),
            valid.copy(item = show.copy(isSpoiler = true)), valid.copy(children = listOf(season.copy(showId = 20))))
        rejected.forEach { details ->
            assertNull(fallbackCompletedEpisodeSeries(details, episode) {
                fail("unverified series must not load episodes")
                emptyList()
            })
        }
        assertNull(fallbackCompletedEpisodeSeries(valid, episode.copy(viewItemId = null)) { emptyList() })
    }

    @Test fun fallbackDropsRowsOutsideTheVerifiedSeriesScope() = runBlocking {
        val season = MediaItem(2, 8, "Season 2", "season", showId = 19, seasonNumber = 2)
        val good = episode.copy(id = 43, viewItemId = 52)
        val result = fallbackCompletedEpisodeSeries(MediaDetails(show, listOf(season)), episode) {
            listOf(good, good.copy(id = 44, showId = 20), good.copy(id = 45, libraryId = 9),
                good.copy(id = 46, isSpoiler = true), good.copy(id = 47, type = "movie"))
        }
        assertEquals(listOf(good), result?.children)
    }
}
