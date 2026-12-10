package io.mirr.shynigsy.plex

import android.content.Context
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.DefaultCollectionNameKey
import io.mirr.shynigsy.data.SpecialCollectionNameKey
import io.mirr.shynigsy.data.WatchedCollectionSettings
import io.mirr.shynigsy.data.WatchedCollectionStore
import io.mirr.shynigsy.ui.MobileMoreMenu
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Only an isolated preference file and local callbacks are used; no Plex account or server. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class CollectionSettingsDialogTest {
    @get:Rule val screen = createAndroidComposeRule<ComponentActivity>()
    private val preferences get() = screen.activity.getSharedPreferences("watched_collection_dialog_test", Context.MODE_PRIVATE)
    private val store get() = WatchedCollectionStore(preferences)
    private lateinit var inputModeManager: InputModeManager

    @Before fun clearFixture() { check(preferences.edit().clear().commit()) }
    @After fun removeFixture() { preferences.edit().clear().commit() }

    @Test fun saveNormalizesAndPersistsBothNames() {
        var saved: WatchedCollectionSettings? = null
        render(onSave = { saved = store.save(it) })
        screen.onNodeWithTag("watched-collection-default").performTextReplacement("  시청 완료  ")
        screen.onNodeWithTag("watched-collection-special").performTextReplacement("  예외 완료  ")
        screen.onNodeWithTag("watched-collection-save").performScrollTo().assertIsEnabled().performClick()
        screen.runOnIdle {
            val expected = WatchedCollectionSettings("시청 완료", "예외 완료")
            assertEquals(expected, saved)
            assertEquals(expected, store.read())
            assertEquals("시청 완료", preferences.getString(DefaultCollectionNameKey, null))
            assertEquals("예외 완료", preferences.getString(SpecialCollectionNameKey, null))
        }
    }

    @Test fun resetOnlyChangesDraftAndCancelLeavesStoredNamesUntouched() {
        val previous = store.save(WatchedCollectionSettings("보관", "예외 보관"))
        var dismissed = false
        render(previous, onSave = { fail("Cancel must never save") }, onDismiss = { dismissed = true })
        screen.onNodeWithTag("watched-collection-default").performTextReplacement("입력 중")
        screen.onNodeWithTag("watched-collection-reset").performScrollTo().performClick()
        screen.onNodeWithTag("watched-collection-default").assertTextContains("KILL")
        screen.onNodeWithTag("watched-collection-special").assertTextContains("123")
        screen.runOnIdle { assertEquals(previous, store.read()) }
        screen.onNodeWithTag("watched-collection-cancel").performScrollTo().performClick()
        screen.runOnIdle { assertTrue(dismissed); assertEquals(previous, store.read()) }
    }

    @Test fun resetCanBeSavedExplicitlyInTheLightTheme() {
        val previous = store.save(WatchedCollectionSettings("이전 이름", "이전 예외"))
        render(previous, dark = false, onSave = { store.save(it) })
        screen.onNodeWithTag("watched-collection-reset").performScrollTo().performClick()
        screen.onNodeWithTag("watched-collection-save").performScrollTo().performClick()
        screen.runOnIdle { assertEquals(WatchedCollectionSettings(), store.read()) }
    }

    @Test fun blankOversizedAndControlCharacterNamesCannotBeSaved() {
        render(onSave = { fail("Invalid input must not invoke save") })
        for (invalid in listOf("   ", "가".repeat(101), "줄\n바꿈")) {
            screen.onNodeWithTag("watched-collection-default").performTextReplacement(invalid)
            screen.onNodeWithTag("watched-collection-save").performScrollTo().assertIsNotEnabled()
            screen.onNodeWithTag("watched-collection-name-error").performScrollTo().assertIsDisplayed()
        }
        screen.runOnIdle {
            assertThrows(IllegalArgumentException::class.java) { store.save(WatchedCollectionSettings("정상", "\t")) }
            assertEquals(WatchedCollectionSettings(), store.read())
            assertFalse(preferences.contains(DefaultCollectionNameKey))
            assertFalse(preferences.contains(SpecialCollectionNameKey))
        }
    }

    @Test fun damagedStoredFieldFallsBackWithoutLosingTheOtherName() {
        preferences.edit().putInt(DefaultCollectionNameKey, 7).putString(SpecialCollectionNameKey, "예외 이름").commit()
        assertEquals(WatchedCollectionSettings("KILL", "예외 이름"), store.read())
    }

    @Test fun televisionUpDownLeavesTextFieldsAndEscapeCancels() {
        var dismissed = false
        render(television = true, onSave = { fail("Navigation must not save") }, onDismiss = { dismissed = true })
        screen.runOnIdle { inputModeManager.requestInputMode(InputMode.Keyboard) }
        screen.onNodeWithTag("watched-collection-save").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionUp) }
        screen.onNodeWithTag("watched-collection-special").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionUp) }
        screen.onNodeWithTag("watched-collection-default").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionDown) }
        screen.onNodeWithTag("watched-collection-special").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionDown) }
        screen.onNodeWithTag("watched-collection-save").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionDown) }
        screen.onNodeWithTag("watched-collection-reset").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionDown) }
        screen.onNodeWithTag("watched-collection-cancel").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionDown) }
        screen.onNodeWithTag("watched-collection-default").assertIsFocused()
            .performKeyInput { pressKey(Key.Escape) }
        screen.runOnIdle { assertTrue(dismissed); assertEquals(WatchedCollectionSettings(), store.read()) }
    }

    @Test fun mobileMoreClosesBeforeOpeningCollectionSettings() {
        var open by mutableStateOf(true)
        val calls = mutableListOf<String>()
        screen.setContent {
            MaterialTheme {
                if (open) MobileMoreMenu(false, onDismiss = { calls += "dismiss"; open = false },
                    onRefresh = {}, onAppearance = {}, onUpdate = null, onLogout = {}, onSpoilerAccess = null,
                    onWatchedCollections = { assertFalse(open); calls += "collections" })
            }
        }
        screen.onNodeWithTag("mobile-more-actions")
            .performScrollToNode(hasTestTag("mobile-more-watched-collections"))
        screen.onNodeWithTag("mobile-more-watched-collections").performClick()
        screen.runOnIdle { assertEquals(listOf("dismiss", "collections"), calls) }
        screen.onNodeWithTag("mobile-more-sheet").assertDoesNotExist()
    }

    @Suppress("DEPRECATION")
    private fun render(settings: WatchedCollectionSettings = store.read(), television: Boolean = false,
        dark: Boolean = true, onSave: (WatchedCollectionSettings) -> Unit, onDismiss: () -> Unit = {}) {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(!television)
        screen.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(
                if (television) DpSize(1280.dp, 720.dp) else DpSize(420.dp, 900.dp))) {
                val config = Configuration(LocalConfiguration.current).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or
                        if (television) Configuration.UI_MODE_TYPE_TELEVISION else Configuration.UI_MODE_TYPE_NORMAL
                }
                val context = LocalContext.current.createConfigurationContext(config)
                inputModeManager = LocalInputModeManager.current
                CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides config) {
                    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                        CollectionSettingsDialog(settings, false, onSave, onDismiss)
                    }
                }
            }
        }
        screen.waitForIdle()
    }
}
