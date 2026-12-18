package io.mirr.shynigsy.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mirr.shynigsy.data.LibraryContentType
import io.mirr.shynigsy.data.LibrarySort
import io.mirr.shynigsy.data.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PlezyTvCatalogTest {
    @get:Rule val screen = createComposeRule()
    private lateinit var input: InputModeManager

    private fun focus(tag: String) {
        screen.runOnIdle { assertTrue(input.requestInputMode(InputMode.Keyboard)) }
        screen.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        screen.onNodeWithTag(tag).assertIsFocused()
    }

    @Test fun shortcutsUseTheServerSortForTheCurrentContentType() {
        var type by mutableStateOf(LibraryContentType.MOVIES)
        var order by mutableStateOf(LibrarySort.TITLE_ASC)
        var busy by mutableStateOf(false)
        val requested = mutableListOf<LibrarySort>()
        screen.setContent {
            input = LocalInputModeManager.current
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(960.dp, 540.dp))) {
                MaterialTheme {
                    PlezyTvSortTabs(type, order, busy, 80, 0) { requested.add(it); order = it }
                }
            }
        }
        focus("tv-library-tab-TITLE_ASC")
        screen.onNodeWithTag("tv-library-tab-TITLE_ASC").assertIsSelected()
            .performKeyInput { pressKey(Key.DirectionRight) }
        screen.onNodeWithTag("tv-library-tab-RECENT").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionCenter) }.assertIsSelected()
        screen.onNodeWithTag("tv-library-tab-RATING").assertExists()
        screen.runOnIdle {
            assertEquals(listOf(LibrarySort.RECENT), requested)
            type = LibraryContentType.SHOWS
            busy = true
        }
        screen.onNodeWithTag("tv-library-tab-RATING").assertDoesNotExist()
        screen.onNodeWithTag("tv-library-tab-LATEST_EPISODE").assertIsNotEnabled()
        screen.runOnIdle { type = LibraryContentType.SEASONS }
        screen.onNodeWithTag("tv-library-tab-LATEST_EPISODE").assertDoesNotExist()
    }

    @Test fun cardFocusDoesNotResizeOrPlayAndOptionsRemainSeparate() {
        val episode = MediaItem(10, 5, "첫 만남", "episode", showTitle = "여름",
            seasonNumber = 1, episodeNumber = 3, durationMs = 600_000, resumeMs = 65_000)
        val watched = MediaItem(11, 5, "겨울", "movie", year = 2026, watched = true)
        val actions = mutableListOf<String>()
        screen.setContent {
            input = LocalInputModeManager.current
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(960.dp, 540.dp))) {
                MaterialTheme {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        PlezyTvCatalogCard(episode, Modifier.width(208.dp), wide = true,
                            onClick = { actions.add("resume") }, onWatchOptions = { actions.add("episode") }) {}
                        PlezyTvCatalogCard(watched, Modifier.width(124.dp),
                            onClick = { actions.add("details") }, onWatchOptions = { actions.add("movie") }) {}
                    }
                }
            }
        }
        focus("tv-media-5-10")
        val first = screen.onNodeWithTag("tv-media-5-10")
        val before = first.fetchSemanticsNode().boundsInRoot
        screen.onNodeWithText("S1 E3", substring = true, useUnmergedTree = true).assertIsDisplayed()
        screen.onNodeWithText("9분 남음", useUnmergedTree = true).assertIsDisplayed()
        screen.onNodeWithText("보았음", useUnmergedTree = true).assertIsDisplayed()
        first.performKeyInput { pressKey(Key.DirectionRight) }
        val second = screen.onNodeWithTag("tv-media-5-11").assertIsFocused()
        assertEquals(before, first.fetchSemanticsNode().boundsInRoot)
        screen.runOnIdle { assertTrue(actions.isEmpty()) }
        second.performSemanticsAction(SemanticsActions.OnLongClick)
        second.performKeyInput { pressKey(Key.DirectionCenter) }
        screen.runOnIdle { assertEquals(listOf("movie", "details"), actions) }
    }
}
