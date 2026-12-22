package io.mirr.shynigsy.plex

import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.RecentLibraryStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlexStartupTest {
    @Test fun restoringHidesLoginOnEveryScreenButAllowsManualSwitchAndSignIn() {
        assertFalse(showPlexConnectionForm(restoringSession = true, switchingServer = false))
        assertTrue(showPlexConnectionForm(restoringSession = false, switchingServer = false))
        assertTrue(showPlexConnectionForm(restoringSession = true, switchingServer = true))
        assertTrue(showPlexConnectionForm(restoringSession = false, switchingServer = true))
    }

    private val movies = Library(7, "영화", "movie")
    private val series = Library(8, "드라마", "tv")
    private val order = listOf(series, movies)
    private val film = MediaItem(101, 7, "영화", "movie", poster = "cover", backdrop = "art")
    private val episode = MediaItem(102, 8, "회차", "episode", poster = "series", thumbnail = "still", backdrop = "scene")

    @Test fun blankLibrariesStayOutOfHomeAndExistingRowsSurviveRefresh() {
        val initial = PlexPage.Home(order, recentLibraryStatus = order.associate { it.id to RecentLibraryStatus.LOADING })
        assertTrue(initial.visibleLibraries(order).isEmpty())
        assertEquals(order, initial.libraries)
        assertEquals(listOf(movies), initial.copy(recent = listOf(film)).visibleLibraries(order))
        assertEquals(order, initial.copy(recent = listOf(film, episode)).visibleLibraries(order))
    }

    @Test fun realEmptyAndErrorStatesRemainReachable() {
        val home = PlexPage.Home(order, recentLibraryStatus = mapOf(
            movies.id to RecentLibraryStatus.ERROR, series.id to RecentLibraryStatus.EMPTY))
        assertEquals(order, home.visibleLibraries(order))
        assertEquals(listOf(movies), home.copy(continueLoading = true).visibleLibraries(order))
    }

    @Test fun firstArtFollowsDisplayOrderAndPrioritizesContinueWatching() {
        val home = PlexPage.Home(order, recent = listOf(film, episode))
        assertEquals(listOf("scene", "series"), home.firstArtwork(false).map { it.url })
        assertEquals(listOf("scene", "still"), home.copy(ongoing = listOf(episode)).firstArtwork(false).map { it.url })
        assertEquals(listOf(PlexFirstArt("art", true)), home.copy(ongoing = listOf(film)).firstArtwork(false))
    }

    @Test fun warmupDoesNotScanEveryCoverOrFetchHiddenArtwork() {
        val items = (1..60).map { film.copy(id = it, poster = "p$it") }
        val home = PlexPage.Home(order, recent = items)
        assertEquals(5, home.firstArtwork(false).size)
        assertEquals(7, home.firstArtwork(true).size)
        assertTrue(home.copy(recent = listOf(film.copy(isSpoiler = true))).firstArtwork(true).isEmpty())
        assertTrue(home.copy(recent = listOf(film.copy(poster = null, backdrop = null))).firstArtwork(true).isEmpty())
    }

    @Test fun onlyVersionedAccountScopedPlexImagesCanBeReusedAcrossStarts() {
        val url = "https://example.test/plex/library/metadata/42/thumb/12345"
        assertNotEquals(plexPictureDiskKey("first", url), plexPictureDiskKey("second", url))
        assertNotEquals(plexPictureDiskKey("first", url), plexPictureDiskKey("first", url + "6"))
        assertNull(plexPictureDiskKey(null, url))
        assertNull(plexPictureDiskKey("first", url.substringBeforeLast('/')))
        assertNull(plexPictureDiskKey("first", url + "?X-Plex-Token=private"))
        assertNull(plexPictureDiskKey("first", "https://example.test/library/parts/1/file.mkv"))
    }

    @Test fun emptySearchPromptWaitsForBothShelvesAndReturnsAfterFailure() {
        val home = PlexPage.Home(listOf(Library(7, "영화", "movie")))
        assertFalse(home.copy(continueLoading = true).showEmptyWelcome())
        assertFalse(home.copy(recentLibraryStatus = mapOf(7 to RecentLibraryStatus.LOADING)).showEmptyWelcome())
        assertTrue(home.copy(recentLibraryStatus = mapOf(7 to RecentLibraryStatus.EMPTY)).showEmptyWelcome())
        assertTrue(home.copy(continueError = "연결 실패",
            recentLibraryStatus = mapOf(7 to RecentLibraryStatus.ERROR)).showEmptyWelcome())
        assertTrue(PlexPage.Home(emptyList()).showEmptyWelcome())
    }
}
