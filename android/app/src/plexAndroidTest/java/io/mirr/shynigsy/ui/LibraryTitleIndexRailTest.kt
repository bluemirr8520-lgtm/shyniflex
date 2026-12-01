package io.mirr.shynigsy.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.LibraryTitleIndexEntry
import io.mirr.shynigsy.data.LibraryTitleIndexState
import io.mirr.shynigsy.data.libraryTitleIndexLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic right-column layout: no account, network, library metadata or player is used. */
@RunWith(AndroidJUnit4::class)
class LibraryTitleIndexRailTest {
    @get:Rule val screen = createComposeRule()
    private lateinit var inputMode: InputModeManager

    @Test fun separateRightColumnStaysVisibleWhileContentScrollsAndPassesSelectedOffset() {
        val state = Fixture()
        render(state)
        val content = screen.onNodeWithTag(CONTENT).fetchSemanticsNode().boundsInRoot
        val before = screen.onNodeWithTag(RAIL).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The index must not cover library content", before.left >= content.right)
        screen.onNodeWithTag(CONTENT).performScrollToIndex(20)
        val after = screen.onNodeWithTag(RAIL).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(before, after)
        screen.onNodeWithTag(letter("B")).assertIsDisplayed().performClick().assertIsSelected()
        screen.runOnIdle {
            assertEquals(listOf(LibraryTitleIndexEntry("B", "B", 100, 8)), state.selections)
        }
    }

    @Test fun firstIndexResponseDoesNotTakeFocusFromLibraryContent() {
        val state = Fixture().apply { index = null }
        render(state)
        useRemote()
        focus(FIRST_CONTENT)
        screen.onNodeWithTag("library-index-loading").assertIsDisplayed()
        screen.runOnIdle { state.index = LibraryTitleIndexState(entries = defaultEntries()) }
        screen.onNodeWithTag(FIRST_CONTENT).assertIsFocused()
        screen.onNodeWithTag(letter("B")).assertIsEnabled()
        screen.runOnIdle { state.busy = true }
        screen.onNodeWithTag(letter("B")).assertIsNotEnabled()
        screen.onNodeWithTag(FIRST_CONTENT).assertIsFocused()
        screen.runOnIdle { assertTrue(state.selections.isEmpty()) }
    }

    @Test fun remoteCanLeaveLeftAndAtBothEndsWithoutSelectingALetter() {
        val state = Fixture()
        render(state)
        useRemote()
        focus(letter("A"))
        screen.onNodeWithTag(letter("A")).performKeyInput { pressKey(Key.DirectionLeft) }
        screen.onNodeWithTag(FIRST_CONTENT).assertIsFocused()
        focus(START)
        screen.onNodeWithTag(START).performKeyInput { pressKey(Key.DirectionUp) }
        screen.onNodeWithTag(FIRST_CONTENT).assertIsFocused()
        focus(letter("B"))
        screen.onNodeWithTag(letter("B")).performKeyInput { pressKey(Key.DirectionDown) }
        screen.onNodeWithTag(FIRST_CONTENT).assertIsFocused()
        screen.runOnIdle { assertTrue(state.selections.isEmpty()) }
    }

    @Test fun shortRailScrollsToTheFinalOtherTitlesEntry() {
        val entries = libraryTitleIndexLabels.mapIndexed { index, label ->
            LibraryTitleIndexEntry(label, label, index * 100, 100)
        }
        val state = Fixture().apply { index = LibraryTitleIndexState(entries = entries) }
        render(state, height = 112.dp)
        screen.onNodeWithTag(START).assertIsDisplayed()
        // The extra first item is the dedicated "맨 처음" action.
        screen.onNodeWithTag(LETTERS).performScrollToIndex(entries.size)
        screen.onNodeWithTag(letter("#")).assertIsDisplayed().performClick()
        screen.runOnIdle { assertEquals(listOf(entries.last()), state.selections) }
    }

    @Test fun refreshAndAdditionalLettersKeepTheCurrentRemoteFocus() {
        val state = Fixture()
        render(state)
        useRemote()
        focus(letter("B"))
        screen.runOnIdle { state.index = requireNotNull(state.index).copy(loading = true) }
        screen.onNodeWithTag(letter("B")).assertIsEnabled().assertIsFocused()
        screen.runOnIdle {
            state.index = requireNotNull(state.index).copy(loading = false,
                entries = defaultEntries() + LibraryTitleIndexEntry("#", "#", 200, 4))
        }
        screen.onNodeWithTag(letter("B")).assertIsFocused()
        screen.runOnIdle { assertTrue(state.selections.isEmpty()) }
    }

    private fun useRemote() {
        screen.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
    }

    private fun focus(tag: String) {
        screen.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        screen.waitForIdle()
        screen.onNodeWithTag(tag).assertIsFocused()
    }

    @Suppress("DEPRECATION")
    private fun render(state: Fixture, height: Dp = 240.dp) {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        screen.mainClock.autoAdvance = true
        screen.setContent {
            inputMode = LocalInputModeManager.current
            val contentFocus = remember { FocusRequester() }
            MaterialTheme { Surface {
                Row(Modifier.width(320.dp).height(height)) {
                    LazyColumn(Modifier.weight(1f).fillMaxHeight().testTag(CONTENT)) {
                        items(40) { index ->
                            Text("합성 작품 $index", Modifier.fillMaxWidth().height(44.dp)
                                .testTag("content-$index")
                                .then(if (index == 0) Modifier.focusRequester(contentFocus) else Modifier)
                                .clickable { })
                        }
                    }
                    LibraryTitleIndexRail(state.index, state.busy,
                        onSelect = { state.selections += it }, onRetry = {},
                        modifier = Modifier.width(40.dp), contentFocusRequester = contentFocus)
                }
            } }
        }
        screen.waitForIdle()
    }

    private class Fixture {
        var busy by mutableStateOf(false)
        var index by mutableStateOf<LibraryTitleIndexState?>(LibraryTitleIndexState(entries = defaultEntries()))
        val selections = mutableListOf<LibraryTitleIndexEntry>()
    }

    private fun letter(key: String) = "library-index-letter-$key"

    private companion object {
        const val CONTENT = "library-content"
        const val FIRST_CONTENT = "content-0"
        const val RAIL = "library-index-rail"
        const val LETTERS = "library-index-letters"
        const val START = "library-index-start"

        fun defaultEntries() = listOf(
            LibraryTitleIndexEntry("ㄱ", "ㄱ", 0, 10),
            LibraryTitleIndexEntry("A", "A", 50, 5),
            LibraryTitleIndexEntry("B", "B", 100, 8),
        )
    }
}
