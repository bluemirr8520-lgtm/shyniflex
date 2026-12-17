package io.mirr.shynigsy.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mirr.shynigsy.AppState
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** No network, credentials, session store or player. Recompose the real lazy home. */
@RunWith(AndroidJUnit4::class)
class PlezyPagerRefreshTest {
    @get:Rule val screen = createComposeRule()

    private val recent = (1..6).map {
        MediaItem(it, 7, "최근 $it", "movie", viewItemId = 200 + it, backdrop = "fixture")
    }
    private val history = (1..12).map {
        MediaItem(100 + it, 7, "이어보기 $it", "movie", viewItemId = 300 + it,
            durationMs = 600_000, resumeMs = 60_000, backdrop = "fixture")
    }
    private val base = AppState(libraries = listOf(Library(7, "테스트", "movie")), recentItems = recent)
    private val state = mutableStateOf(base)
    private var resumed: MediaItem? = null

    private fun render() {
        screen.mainClock.autoAdvance = false
        screen.setContent {
            CinemaAppearanceTheme {
                PlezyHome(state.value, onResume = { resumed = it }, onOpen = {}, onSelect = {},
                    onLibrary = {}, onWatch = {}, refresh = {}, retryContinue = {}, retryRecent = {},
                    onAppearance = {}, onMore = {}, artwork = { _, _, modifier, _ -> Box(modifier) })
            }
        }
        screen.mainClock.advanceTimeBy(400)
        expectTitle(recent.first())
    }

    private fun refresh(next: AppState) {
        screen.runOnIdle { state.value = next }
        screen.mainClock.advanceTimeBy(240)
        screen.waitForIdle()
    }

    private fun expectTitle(work: MediaItem) {
        screen.onNode(hasTestTag("cinema-hero-title") and hasText(work.title),
            useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun sixPostersThenHistoryReorderShrinkEmptyAndReload() {
        render()
        refresh(base.copy(continueItems = history))
        expectTitle(history.first())
        screen.onNodeWithTag("plezy-hero", useUnmergedTree = true).performTouchInput { swipeLeft() }
        screen.mainClock.advanceTimeBy(1_000)
        expectTitle(history[1])
        refresh(base.copy(continueItems = history.reversed()))
        expectTitle(history[1])
        refresh(base.copy(continueItems = history.take(3)))
        expectTitle(history[1])
        screen.onNode(hasTestTag("cinema-hero-resume") and hasContentDescription("${history[1].title} 이어보기"),
            useUnmergedTree = true).performClick()
        screen.runOnIdle { assertEquals(history[1], resumed) }
        refresh(base.copy(continueItems = history.take(1)))
        expectTitle(history.first())
        refresh(base)
        expectTitle(recent.first())
        refresh(base.copy(recentItems = emptyList()))
        screen.onNodeWithTag("cinema-hero-title", useUnmergedTree = true).assertDoesNotExist()
        refresh(base.copy(continueItems = history))
        expectTitle(history.first())
    }

    @Test fun replacePagesWhileSlidingAndRevokeHiddenWork() {
        render()
        repeat(3) {
            screen.onNodeWithTag("plezy-hero", useUnmergedTree = true).performTouchInput { swipeLeft() }
            screen.mainClock.advanceTimeBy(32)
            refresh(base.copy(continueItems = history.take(7 + it)))
            expectTitle(history.first())
            val hidden = history.first().copy(isSpoiler = true)
            refresh(base.copy(spoilerUnlocked = true, continueItems = listOf(hidden)))
            expectTitle(hidden)
            refresh(base.copy(continueItems = listOf(hidden)))
            expectTitle(recent.first())
            screen.onNodeWithText(hidden.title, useUnmergedTree = true).assertDoesNotExist()
        }
    }
}
