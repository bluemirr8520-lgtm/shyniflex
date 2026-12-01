package io.mirr.shynigsy.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.LibraryContentType
import io.mirr.shynigsy.data.LibrarySort
import io.mirr.shynigsy.data.LibraryTitleIndexEntry
import io.mirr.shynigsy.data.LibraryTitleIndexState
import io.mirr.shynigsy.data.libraryTitleIndexLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryTitleIndexDialogTest {
    @get:Rule val screen = createComposeRule()
    private lateinit var inputMode: InputModeManager

    @Test fun toolbarIndexWaitsForCatalogLoadingToFinish() {
        val state = Fixture().apply { busy = true }
        render(state)
        screen.onNodeWithTag(INDEX).assertTextEquals("인덱스 ▾").assertIsNotEnabled()
        screen.onNodeWithTag(DIALOG).assertDoesNotExist()
        screen.runOnIdle { state.busy = false }
        screen.onNodeWithTag(INDEX).assertIsEnabled().performClick()
        screen.onNodeWithTag(DIALOG).assertExists()
        screen.runOnIdle { assertTrue(state.selections.isEmpty()) }
    }

    @Test fun choosingLetterPassesItsExactCatalogOffset() {
        val state = Fixture()
        render(state)
        screen.onNodeWithTag(INDEX).performClick()
        screen.onNodeWithTag(letter("B")).assertTextEquals("B").performClick()
        screen.runOnIdle {
            assertEquals(listOf(LibraryTitleIndexEntry("B", "B", 100, 8)), state.selections)
            assertEquals(0, state.dismissals)
        }
    }

    @Test fun startActionSelectsOffsetZeroEvenWhenItIsNotTheFirstLetter() {
        val state = Fixture().apply {
            index = LibraryTitleIndexState(entries = listOf(
                LibraryTitleIndexEntry("ㄱ", "ㄱ", 30),
                LibraryTitleIndexEntry("A", "A", 0),
                LibraryTitleIndexEntry("B", "B", 100),
            ))
        }
        render(state)
        screen.onNodeWithTag(INDEX).performClick()
        screen.onNodeWithTag(START).assertTextEquals("맨 처음").performClick()
        screen.runOnIdle {
            assertEquals(listOf(LibraryTitleIndexEntry("A", "A", 0)), state.selections)
        }
    }

    @Test fun loadingLeavesCloseEnabledAndFocusedForTheRemote() {
        val state = Fixture().apply { index = index.copy(loading = true) }
        render(state)
        openWithKeyboard()
        screen.onNodeWithTag("library-index-loading").assertExists()
        screen.onNodeWithTag(letter("ㄱ")).assertIsNotEnabled()
        screen.onNodeWithTag(START).assertIsNotEnabled()
        screen.onNodeWithTag(CLOSE).assertIsEnabled().assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionCenter) }
        screen.onNodeWithTag(DIALOG).assertDoesNotExist()
        screen.runOnIdle {
            assertEquals(1, state.dismissals)
            assertTrue(state.selections.isEmpty())
        }
    }

    @Test fun lastLetterRowCanMoveDownToCloseAndActivateIt() {
        val state = Fixture().apply { index = LibraryTitleIndexState(entries = fullIndex()) }
        render(state)
        openWithKeyboard()
        screen.onNodeWithTag(LETTERS).performScrollToIndex(state.index.entries.lastIndex)
        focus(letter("#"))
        screen.onNodeWithTag(letter("#")).performKeyInput { pressKey(Key.DirectionDown) }
        screen.onNodeWithTag(CLOSE).assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionCenter) }
        screen.onNodeWithTag(DIALOG).assertDoesNotExist()
        screen.runOnIdle {
            assertEquals(1, state.dismissals)
            assertTrue(state.selections.isEmpty())
        }
    }

    @Test fun backDismissesWithoutSelectingAnotherCatalogPosition() {
        val state = Fixture()
        render(state)
        openWithKeyboard()
        screen.onNodeWithTag(letter("ㄱ")).assertIsFocused()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        screen.waitForIdle()
        screen.onNodeWithTag(DIALOG).assertDoesNotExist()
        screen.runOnIdle {
            assertEquals(1, state.dismissals)
            assertTrue(state.selections.isEmpty())
        }
    }

    @Test fun loadingAfterScrollingRestoresFirstLetterWithoutLosingFocus() {
        val state = Fixture().apply { index = LibraryTitleIndexState(entries = fullIndex()) }
        render(state)
        openWithKeyboard()
        screen.onNodeWithTag(LETTERS).performScrollToIndex(state.index.entries.lastIndex)
        focus(letter("#"))
        screen.runOnIdle { state.index = state.index.copy(loading = true) }
        screen.onNodeWithTag(CLOSE).assertIsEnabled().assertIsFocused()
        screen.runOnIdle { state.index = state.index.copy(loading = false) }
        screen.onNodeWithTag(letter("0–9")).assertIsFocused()
        screen.runOnIdle { assertTrue(state.selections.isEmpty()) }
    }

    @Test fun backgroundLetterExpansionDoesNotStealRemoteFocus() {
        val state = Fixture()
        render(state)
        openWithKeyboard()
        focus(letter("B"))
        screen.runOnIdle {
            state.index = state.index.copy(entries = state.index.entries + LibraryTitleIndexEntry("#", "#", 200))
        }
        screen.onNodeWithTag(letter("B")).assertIsFocused()
        screen.runOnIdle { assertTrue(state.selections.isEmpty()) }
    }

    private fun openWithKeyboard() {
        screen.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
        focus(INDEX)
        screen.onNodeWithTag(INDEX).performKeyInput { pressKey(Key.DirectionCenter) }
        screen.waitForIdle()
        screen.onNodeWithTag(DIALOG).assertExists()
    }

    private fun focus(tag: String) {
        screen.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        screen.waitForIdle()
        screen.onNodeWithTag(tag).assertIsFocused()
    }

    @Suppress("DEPRECATION")
    private fun render(state: Fixture) {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        screen.mainClock.autoAdvance = true
        screen.setContent {
            inputMode = LocalInputModeManager.current
            MaterialTheme { Surface { Column {
                PlexLibraryToolbar(
                    library = Library(8, "합성 영화", "movie"),
                    sort = LibrarySort.TITLE_ASC,
                    contentType = LibraryContentType.MOVIES,
                    busy = state.busy,
                    spoilerUnlocked = false,
                    onSort = {},
                    onContentType = {},
                    modifier = Modifier.fillMaxWidth(),
                    onIndex = { state.open = true },
                )
                if (state.open) LibraryTitleIndexDialog(
                    state = state.index,
                    onSelect = { state.selections += it; state.open = false },
                    onRetry = {},
                    onDismiss = { state.dismissals++; state.open = false },
                )
            } } }
        }
        screen.waitForIdle()
    }

    private class Fixture {
        var busy by mutableStateOf(false)
        var open by mutableStateOf(false)
        var index by mutableStateOf(LibraryTitleIndexState(entries = listOf(
            LibraryTitleIndexEntry("ㄱ", "ㄱ", 0, 10),
            LibraryTitleIndexEntry("A", "A", 50, 5),
            LibraryTitleIndexEntry("B", "B", 100, 8),
        )))
        val selections = mutableListOf<LibraryTitleIndexEntry>()
        var dismissals = 0
    }

    private fun fullIndex() = libraryTitleIndexLabels.mapIndexed { position, label ->
        LibraryTitleIndexEntry(label, label, position * 100, 100)
    }

    private fun letter(key: String) = "library-index-letter-$key"

    private companion object {
        const val INDEX = "library-index"
        const val DIALOG = "library-index-dialog"
        const val LETTERS = "library-index-letters"
        const val START = "library-index-start"
        const val CLOSE = "library-index-close"
    }
}
