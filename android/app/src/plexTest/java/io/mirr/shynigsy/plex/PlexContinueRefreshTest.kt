package io.mirr.shynigsy.plex

import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaWatchState
import org.junit.Assert.*
import org.junit.Test

class PlexContinueRefreshTest {
    private val cached = MediaItem(11, 1, "Movie", "movie", viewItemId = 11, summary = "Details",
        backdrop = "https://fixture.invalid/background", poster = "https://fixture.invalid/poster",
        watched = true, resumeMs = 7_000, watchState = MediaWatchState.WATCHED)

    @Test fun artworkSurvivesQuietRefreshButPlaybackStateAlwaysComesFromServer() {
        val incoming = cached.copy(summary = "", backdrop = null, poster = null,
            watched = false, resumeMs = 2_000, watchState = MediaWatchState.IN_PROGRESS)
        val actual = mergePlexContinueSnapshot(listOf(incoming), listOf(cached)).single()
        assertEquals(cached.backdrop, actual.backdrop)
        assertEquals(cached.summary, actual.summary)
        assertFalse(actual.watched)
        assertEquals(2_000L, actual.resumeMs)
        assertEquals(MediaWatchState.IN_PROGRESS, actual.watchState)
    }

    @Test fun freshArtworkAndEmptyServerListRemainAuthoritative() {
        val incoming = cached.copy(backdrop = "https://fixture.invalid/replaced")
        assertEquals(incoming, mergePlexContinueSnapshot(listOf(incoming), listOf(cached)).single())
        assertTrue(mergePlexContinueSnapshot(emptyList(), listOf(cached)).isEmpty())
    }

    @Test fun differentLibraryOrIdentityCannotReuseOldArtwork() {
        for (incoming in listOf(cached.copy(libraryId = 2), cached.copy(viewItemId = 12),
            cached.copy(type = "episode", showId = 9), cached.copy(isSpoiler = true))) {
            val blank = incoming.copy(summary = "", backdrop = null, poster = null)
            assertEquals(blank, mergePlexContinueSnapshot(listOf(blank), listOf(cached)).single())
        }
    }
}
