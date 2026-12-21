package io.mirr.shynigsy.plex

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaDetails
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaVersion
import io.mirr.shynigsy.ui.CompactDetailContent
import io.mirr.shynigsy.ui.ResolutionFolderSelector
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.min

/** Physical files with identical resolutions must remain distinct on phone and TV. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PlexIndividualFileSelectorTest {
    @get:Rule val screen = createAndroidComposeRule<ComponentActivity>()
    private val selected = mutableStateOf<Int?>(11)
    private var played: Int? = null
    private lateinit var inputMode: InputModeManager
    private val files = listOf(MediaVersion(11, "Synthetic movie - CD1.mkv", "1080p", "h264"),
        MediaVersion(12, "Synthetic movie - CD2.mkv", "1080p", "h264"))

    @Test fun phoneOffersBothSameResolutionFilesAndPlaysTheChosenOne() {
        render(420, 900)
        screen.onNodeWithTag("compact-detail-file-choice").performScrollTo().performClick()
        screen.onNodeWithText(files[0].label).assertExists()
        screen.onNodeWithText(files[1].label).assertExists()
        screen.onNodeWithTag("individual-file-11").assertIsSelected()
        screen.onNodeWithTag("individual-file-12").performScrollTo().performClick()
        screen.onNodeWithTag("compact-detail-file-choice").assertTextContains(files[1].label)
        screen.onNodeWithTag("compact-detail-play").performScrollTo().performClick()
        screen.runOnIdle { assertEquals(12, selected.value); assertEquals(12, played) }
    }

    @Test fun tabletOpensTheFileDialogAndKeepsTheChosenDisc() {
        render(1280, 800)
        screen.onNodeWithTag("individual-file-selector").assertDoesNotExist()
        screen.onNodeWithTag("compact-detail-file-choice").performScrollTo().performClick()
        screen.onNodeWithTag("individual-file-11").assertIsSelected()
        screen.onNodeWithTag("individual-file-12").performScrollTo().assertIsNotSelected().performClick()
        screen.onNodeWithTag("individual-file-selector").assertDoesNotExist()
        screen.onNodeWithTag("compact-detail-file-choice").assertTextContains(files[1].label)
        screen.onNodeWithTag("compact-detail-play").performScrollTo().performClick()
        screen.runOnIdle { assertEquals(12, played) }
    }

    @Test fun televisionRemoteSelectsTheSecondFileWithoutChangingResolution() {
        render(1280, 720, television = true)
        screen.runOnIdle { inputMode.requestInputMode(InputMode.Keyboard) }
        screen.onNodeWithTag("compact-detail-play").assertIsFocused()
        screen.onNodeWithTag("compact-detail-file-choice").performScrollTo()
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            .assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        screen.onNodeWithTag("individual-file-11").performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            .assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        screen.onNodeWithTag("individual-file-12").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionCenter) }
        screen.onNodeWithTag("individual-file-selector").assertDoesNotExist()
        screen.onNodeWithTag("compact-detail-file-choice").assertTextContains(files[1].label)
        screen.onNodeWithTag("compact-detail-play").performScrollTo().performClick()
        screen.runOnIdle { assertEquals(12, played) }
    }

    @Test fun defaultResolutionModeStillHidesSeveralEncodesAtOneResolution() {
        screen.setContent { MaterialTheme {
            ResolutionFolderSelector(files, 11, true) { error("No resolution choice expected") }
        } }
        screen.onNodeWithTag("individual-file-selector").assertDoesNotExist()
        screen.onNodeWithTag("resolution-folder-1080p").assertDoesNotExist()
    }

    @Suppress("DEPRECATION")
    private fun render(width: Int, height: Int, television: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation.targetContext.packageName.endsWith(".debug") ||
            instrumentation.targetContext.packageName == "io.mirr.shyniflex.plex.renewed.tvqa" ||
            instrumentation.targetContext.packageName.endsWith(".spoilerqa"))
        instrumentation.setInTouchMode(!television)
        screen.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width.dp, height.dp))) {
                val config = Configuration(LocalConfiguration.current).apply {
                    smallestScreenWidthDp = min(width, height)
                    screenWidthDp = width
                    screenHeightDp = height
                    uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or
                        if (television) Configuration.UI_MODE_TYPE_TELEVISION else Configuration.UI_MODE_TYPE_NORMAL
                    orientation = if (width > height) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                }
                val context = LocalContext.current.createConfigurationContext(config)
                inputMode = LocalInputModeManager.current
                CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides config) {
                    MaterialTheme {
                        Surface(Modifier.fillMaxSize()) {
                            CompactDetailContent(MediaDetails(MediaItem(1, 1, "Synthetic movie", "movie")),
                                versions = files, selectedPartId = selected.value, busy = false, error = null,
                                spoilerUnlocked = false, individualFiles = true,
                                onPlay = { _, _ -> played = selected.value }, onOpenItem = {}, onSelectSeason = {},
                                onSelectVersion = { selected.value = it }, onWatchOptions = {}, onWatchedChange = { _, _ -> },
                                artwork = { _, modifier -> Box(modifier) })
                        }
                    }
                }
            }
        }
        screen.waitForIdle()
    }
}
