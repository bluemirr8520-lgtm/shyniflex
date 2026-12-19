package io.mirr.shynigsy.plex

import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.RecentLibraryStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlexStartupTest {
    @Test fun onlyTheAutomaticTvReconnectHidesTheEditableAddress() {
        assertFalse(showPlexConnectionForm(television = true, restoringSession = true, switchingServer = false))
        assertTrue(showPlexConnectionForm(television = true, restoringSession = false, switchingServer = false))
        assertTrue(showPlexConnectionForm(television = true, restoringSession = true, switchingServer = true))
        assertTrue(showPlexConnectionForm(television = false, restoringSession = true, switchingServer = false))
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
