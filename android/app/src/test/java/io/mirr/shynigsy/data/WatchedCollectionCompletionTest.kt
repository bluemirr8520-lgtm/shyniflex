package io.mirr.shynigsy.data

import io.mirr.shynigsy.player.PlaybackWatchChoiceEpoch
import io.mirr.shynigsy.player.PlaybackCompletionGate
import org.junit.Assert.*
import org.junit.Test

class WatchedCollectionCompletionTest {
    private val movie = MediaItem(17, 3, "Fixture", "movie", viewItemId = 17,
        durationMs = 100_000, resumeMs = 95_000, watched = true)
    private val spec = PlaybackSpec("Fixture", "https://media.test/file.mp4", itemId = 17,
        libraryId = 3, partId = 29, viewItemId = 17, sourceItem = movie,
        durationMs = 100_000, resumeMs = 95_000, sessionId = "fixture-session")
    private val episode = MediaItem(31, 3, "First", "episode", viewItemId = 30,
        showId = 30, seasonNumber = 1, episodeNumber = 1)

    @Test fun ninetyFivePercentBadgeAndPauseStopStatesNeverTriggerCollectionChanges() {
        // A saved watched badge can already be true at 95%; it is not an EOF signal.
        for (state in listOf("playing", "buffering", "paused", "stopped", "completed_candidate", "", "failed")) {
            assertNull(state, completedCollectionItem(spec, state))
        }
        assertNull(completedCollectionItem(spec.copy(resumeMs = spec.durationMs), "stopped"))
    }

    @Test fun matchingEofAcceptsMovieOrEpisodeEvenIfSourceDisplayBadgeHasNotRefreshed() {
        val source = movie.copy(watched = false)
        assertSame(source, completedCollectionItem(spec.copy(sourceItem = source), "completed"))
        assertSame(episode, completedCollectionItem(spec.copy(itemId = episode.id,
            viewItemId = episode.viewItemId, sourceItem = episode), "completed"))
    }

    @Test fun leavingDuringCreditsRequiresActualPlaybackAndAnExplicitExit() {
        val gate = PlaybackCompletionGate(90_000)
        gate.seek(96_000)
        gate.observe(96_000, spec.durationMs, playing = false)
        assertFalse(gate.eligible)
        gate.seek(94_500)
        gate.observe(95_500, spec.durationMs, playing = true)
        assertTrue(gate.eligible)

        // The writer calls this only after Plex acknowledges the watched save.
        assertSame(movie, completedCollectionItem(spec, "stopped", userLeftItem = true))
        assertNull(completedCollectionItem(spec, "stopped", userLeftItem = false))
        assertNull(completedCollectionItem(spec, "playing", userLeftItem = true))
        assertNull(completedCollectionItem(spec, "paused", userLeftItem = true))
        assertNull(completedCollectionItem(spec.copy(itemId = 18), "stopped", userLeftItem = true))
        assertNull(completedCollectionItem(spec.copy(plexPartCount = 2), "stopped", userLeftItem = true))
    }

    @Test fun eofRejectsChangedItemLibraryOrViewIdentity() {
        for (changed in listOf(spec.copy(itemId = 18), spec.copy(libraryId = 4), spec.copy(viewItemId = 18),
            spec.copy(sourceItem = movie.copy(id = 18)), spec.copy(sourceItem = movie.copy(libraryId = 4)),
            spec.copy(sourceItem = movie.copy(viewItemId = 18)))) {
            assertNull(completedCollectionItem(changed, "completed"))
        }
    }

    @Test fun fileEofCannotMoveTheWholeMovieToACollectionBeforeTheLastKnownPart() {
        val first = spec.copy(durationMs = 60_000, plexTimelineOffsetMs = 0,
            plexTimelineDurationMs = 100_000, plexPartIndex = 0, plexPartCount = 2)
        val last = first.copy(partId = 30, durationMs = 40_000, plexTimelineOffsetMs = 60_000, plexPartIndex = 1)
        assertNull(completedCollectionItem(first, "completed"))
        assertNull(completedCollectionItem(last.copy(plexTimelineOffsetMs = null), "completed"))
        assertSame(movie, completedCollectionItem(last, "completed"))
    }

    @Test fun eofRejectsMissingUnknownAndInvalidSourceIdentity() {
        val invalid = listOf(spec.copy(sourceItem = null),
            spec.copy(viewItemId = null, sourceItem = movie.copy(viewItemId = null)),
            spec.copy(viewItemId = 0, sourceItem = movie.copy(viewItemId = 0)),
            spec.copy(partId = 0), spec.copy(partId = -1),
            spec.copy(itemId = 0, sourceItem = movie.copy(id = 0)),
            spec.copy(libraryId = 0, sourceItem = movie.copy(libraryId = 0)),
            spec.copy(sourceItem = movie.copy(type = "show")),
            spec.copy(sourceItem = movie.copy(type = "season")),
            spec.copy(sourceItem = movie.copy(type = "unknown")))
        invalid.forEach { assertNull(completedCollectionItem(it, "completed")) }
    }

    @Test fun siblingEpisodeOrAnotherSeasonChoiceFencesTheEntireSeriesCollection() {
        val changes = listOf(episode.copy(id = 32, episodeNumber = 2),
            episode.copy(id = 41, seasonNumber = 2),
            MediaItem(40, 3, "Second season", "season", showId = 30, seasonNumber = 2),
            MediaItem(30, 3, "Series", "show", viewItemId = 30))
        for (changed in changes) {
            val fence = PlaybackWatchChoiceEpoch()
            val revision = fence.snapshot()
            fence.record("account", changed)
            assertFalse(changed.type, current(fence, episode, revision))
            assertFalse(current(fence, MediaItem(35, 3, "First season", "season", showId = 30, seasonNumber = 1), revision))
            assertFalse(current(fence, MediaItem(30, 3, "Series", "show", viewItemId = 30), revision))
        }
        val normalProgress = PlaybackWatchChoiceEpoch()
        val revision = normalProgress.snapshot()
        normalProgress.record("account", episode.copy(id = 32, episodeNumber = 2))
        assertTrue("Collection fencing must not change ordinary per-episode progress fencing",
            normalProgress.isCurrent("account", episode, revision))
    }

    @Test fun anotherSeriesOrAccountDoesNotCancelTheKnownSeriesCollection() {
        val fence = PlaybackWatchChoiceEpoch()
        val revision = fence.snapshot()
        fence.record("another-account", episode)
        fence.record("account", episode.copy(id = 51, showId = 50, viewItemId = 50))
        fence.record("account", movie)
        assertTrue(current(fence, episode, revision))
    }

    @Test fun movieCollectionsKeepTheirOwnWatchFence() {
        val fence = PlaybackWatchChoiceEpoch()
        val revision = fence.snapshot()
        fence.record("account", episode)
        assertTrue(current(fence, movie, revision))
        fence.record("account", movie)
        assertFalse(current(fence, movie, revision))
    }

    @Test fun unknownParentFallsBackToGlobalRevisionInsteadOfGuessingASeries() {
        val fence = PlaybackWatchChoiceEpoch()
        val revision = fence.snapshot()
        val unknown = episode.copy(showId = null)
        assertTrue(current(fence, unknown, revision))
        fence.record("another-account", movie)
        assertFalse(current(fence, unknown, revision))
        assertFalse(current(fence, episode.copy(showId = 0), revision))
        assertFalse(collectionChoiceIsCurrent(null, episode, revision, fence.snapshot(), fence::isCurrent))
        assertFalse(current(fence, episode.copy(id = 0), fence.snapshot()))
    }

    private fun current(fence: PlaybackWatchChoiceEpoch, item: MediaItem, revision: Long): Boolean =
        collectionChoiceIsCurrent("account", item, revision, fence.snapshot(), fence::isCurrent)
}
