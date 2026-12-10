package io.mirr.shynigsy.plex

import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaWatchState
import org.junit.Assert.*
import org.junit.Test

class PlexLibraryContinueTest {
    private val movie = MediaItem(11, 1, "Movie", "movie", resumeMs = 30_000, durationMs = 90_000)
    private val episode = MediaItem(21, 1, "Episode", "episode", showId = 20, viewItemId = 20,
        seasonNumber = 1, episodeNumber = 2)

    @Test fun rowOnlyContainsAuthorizedLibraryPlayableUnfinishedItemsInHubOrder() {
        val rows = listOf(movie.copy(libraryId = 2), episode, movie, movie,
            movie.copy(id = 12, watched = true), movie.copy(id = 13, watchState = MediaWatchState.WATCHED),
            movie.copy(id = 14, type = "show"), movie.copy(id = 15, isSpoiler = true), movie.copy(id = 0))
        assertEquals(listOf(episode, movie), plexLibraryContinue(rows, 1))
        assertTrue(plexLibraryContinue(rows, 0).isEmpty())
    }

    @Test fun nextEpisodeAtZeroIsKeptAndWatchedOrRemovedSnapshotDisappears() {
        assertEquals(listOf(episode), plexLibraryContinue(listOf(episode), 1))
        assertTrue(plexLibraryContinue(listOf(episode.copy(watched = true)), 1).isEmpty())
        assertTrue(plexLibraryContinue(emptyList(), 1).isEmpty())
    }

    @Test fun resumeIdentityAllowsProgressRefreshButRejectsAnotherLibraryOrSource() {
        assertTrue(samePlexContinueItem(episode, episode.copy(resumeMs = 10_000)))
        for (changed in listOf(episode.copy(id = 22), episode.copy(libraryId = 2),
            episode.copy(type = "movie"), episode.copy(showId = 99), episode.copy(viewItemId = 99)))
            assertFalse(samePlexContinueItem(episode, changed))
    }

    @Test fun staleSeasonOrDifferentPageCannotAdoptChildren() {
        val show = movie.copy(id = 20, type = "show")
        val request = PlexPage.Detail(show, selectedSeasonId = 31, childrenLoading = true)
        assertTrue(detailRequestMatches(request, request.copy(childrenLoading = false)))
        assertFalse(detailRequestMatches(request, request.copy(selectedSeasonId = 32)))
        assertFalse(detailRequestMatches(request, request.copy(item = show.copy(libraryId = 2))))
        assertFalse(detailRequestMatches(request, null))
    }
}
