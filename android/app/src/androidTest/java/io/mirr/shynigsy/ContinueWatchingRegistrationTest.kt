package io.mirr.shynigsy

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaWatchState
import io.mirr.shynigsy.ui.CinemaAppearanceTheme
import io.mirr.shynigsy.ui.PlezyHome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real playback and return requests against an isolated in-memory HTTP transport. */
@RunWith(AndroidJUnit4::class)
class ContinueWatchingRegistrationTest {
    @get:Rule val screen = createComposeRule()

    @Test fun newMovieProgressAppearsOnHomeAndResumesAtSavedPosition() = runBlocking {
        val fixture = PlaybackResolutionFlowTest.Fixture(singleResolution = true, delayedVersions = false,
            privateMovie = false, unseen = true)
        try {
            with(fixture) {
                main {
                    state.value = state.value.copy(libraries = listOf(Library(8, "영화", "movie")),
                        recentItems = listOf(movie), continueItems = emptyList())
                }
                assertTrue(client.continueWatching().isEmpty())
                main { model.play(movie) }
                await { model.state.value.playback != null && !model.state.value.busy }
                val first = requireNotNull(model.state.value.playback)
                assertEquals(0L, first.resumeMs)
                assertEquals(90, first.partId)
                main { model.consumePlayback() }
                // Simulate the player's final partial stop. No pre-populated history or resume position.
                client.saveProgress(first, 67_000, 120_000, "stopped", watchedMs = 66_000, completionEligible = false)
                val saved = requireNotNull(savedProgress.get())
                assertEquals(movie.id, saved.getInt("metadata_item_id"))
                assertEquals(movie.libraryId, saved.getInt("library_view_id"))
                assertEquals(501, saved.getInt("view_item_id"))
                assertEquals(first.partId, saved.getInt("part_id"))
                assertEquals(67_000L, saved.getLong("position_ms"))
                assertEquals("stopped", saved.getString("state"))
                assertFalse(saved.getBoolean("completion_eligible"))
                assertTrue(model.state.value.continueItems.isEmpty())
                main { model.refreshPlaybackState() }
                await { continueReads.get() >= 2 && model.state.value.continueItems.size == 1 && requestCompleted() }
                val card = model.state.value.continueItems.single()
                assertEquals(MediaWatchState.IN_PROGRESS, card.watchState)
                assertEquals(first.partId, card.playbackPartId)
                assertEquals(67_000L, card.resumeMs)
                screen.setContent {
                    CinemaAppearanceTheme {
                        PlezyHome(model.state.collectAsState().value, onResume = model::playContinue,
                            onOpen = {}, onSelect = {}, onLibrary = {}, onWatch = {}, refresh = {},
                            retryContinue = {}, retryRecent = {}, onAppearance = {}, onMore = {},
                            artwork = { _, _, modifier, _ -> Box(modifier) })
                    }
                }
                screen.onNodeWithTag("home-continue-row", useUnmergedTree = true).assertIsDisplayed()
                screen.onNode(hasTestTag("cinema-hero-resume") and hasContentDescription("${movie.title} 이어보기"),
                    useUnmergedTree = true).assertIsDisplayed().performClick()
                await { model.state.value.playback != null }
                val resumed = requireNotNull(model.state.value.playback)
                assertEquals(listOf(90, 90), decisions)
                assertEquals(first.itemId, resumed.itemId)
                assertEquals(first.partId, resumed.partId)
                assertEquals(67_000L, resumed.resumeMs)
                assertTrue("Unexpected requests: $unexpected", unexpected.isEmpty())
            }
        } finally {
            fixture.close()
        }
    }
}
