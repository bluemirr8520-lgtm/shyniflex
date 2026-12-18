package io.mirr.shynigsy.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.AppState
import io.mirr.shynigsy.R
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.RecentLibraryStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The real TV home with generated data, no account, network client or playback activity. */
@RunWith(AndroidJUnit4::class)
class PlezyTvHomeTest {
    @get:Rule val screen = createComposeRule()

    private val first = MediaItem(101, 7, "마지막 상영회", "movie", year = 2025,
        summary = "극장이 문을 닫는 밤, 영사실에서 발견된 필름 한 통이 잊고 지낸 여름을 다시 불러낸다.",
        genres = listOf("드라마"), viewItemId = 501, durationMs = 6_000_000, resumeMs = 4_020_000,
        poster = "fixture", backdrop = "fixture", resolutionLabel = "4K")
    private val second = first.copy(id = 102, title = "파도의 길", type = "episode", year = 2024,
        showTitle = "밤의 항해", seasonNumber = 2, episodeNumber = 3, viewItemId = 502,
        summary = "두 사람은 섬에 남은 마지막 등대를 찾아 한밤의 바다로 떠난다.", resumeMs = 1_080_000)
    private val recent = first.copy(id = 201, title = "먼 수평선", viewItemId = 601, resumeMs = 0)
    private val base = AppState(libraries = listOf(Library(7, "영화", "movie")),
        continueItems = listOf(first, second, first.copy(id = 103, title = "노을의 기억", viewItemId = 503,
            resumeMs = 2_100_000), first.copy(id = 104, title = "여름 산책", viewItemId = 504,
            resumeMs = 3_720_000), first.copy(id = 105, title = "푸른 섬", viewItemId = 505)),
        recentItems = listOf(recent), recentLibraryStatus = mapOf(7 to RecentLibraryStatus.READY))
    private val state = mutableStateOf(base)
    private val resumed = mutableListOf<Int>()
    private val opened = mutableListOf<Int>()
    private val libraries = mutableListOf<Int>()
    private val target = InstrumentationRegistry.getInstrumentation().targetContext

    private fun render(initial: AppState = base) {
        state.value = initial
        val config = Configuration(target.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
            orientation = Configuration.ORIENTATION_LANDSCAPE
            screenWidthDp = 960
            screenHeightDp = 540
        }
        val context = target.createConfigurationContext(config)
        lateinit var inputMode: InputModeManager
        screen.mainClock.autoAdvance = false
        screen.setContent {
            inputMode = LocalInputModeManager.current
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val fit = minOf(maxWidth.value / 960f, maxHeight.value / 540f).coerceAtLeast(.01f)
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density * fit),
                    LocalContext provides context, LocalConfiguration provides config) {
                    CinemaAppearanceTheme {
                        Surface(Modifier.requiredSize(960.dp, 540.dp), color = MaterialTheme.colorScheme.background) {
                            PlezyTvHome(state = state.value,
                                appName = if (".plex." in target.packageName) "PLEXMINI" else "SHYNIFLEX",
                                onResume = { resumed.add(it.id) }, onOpen = { opened.add(it.id) },
                                onSelect = {}, onLibrary = { libraries.add(it.id) }, onWatch = {},
                                retryContinue = {}, retryRecent = {},
                                onAppearance = {}, onSearch = {},
                                artwork = { item, _, modifier, _ -> FixtureArtwork(item.id, modifier) })
                        }
                    }
                }
            }
        }
        settle()
        screen.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
        settle()
    }

    private fun settle() {
        screen.mainClock.advanceTimeBy(400)
        screen.waitForIdle()
    }

    private fun refresh(next: AppState) {
        screen.runOnIdle { state.value = next }
        settle()
    }

    private fun expectTitle(item: MediaItem) {
        screen.onNode(hasTestTag("cinema-hero-title") and hasText(item.showTitle ?: item.title),
            useUnmergedTree = true).assertIsDisplayed()
    }

    private fun card(item: MediaItem) = screen.onNodeWithTag("tv-media-${item.libraryId}-${item.id}")

    @Test fun remoteMovesHeroAndOnlyConfirmStartsPlayback() {
        render()
        screen.onNodeWithTag("home-continue-row", useUnmergedTree = true).assertIsDisplayed()
        card(first).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        settle()
        expectTitle(first)
        card(first).assertIsFocused()
        val bitmap = screen.onNodeWithTag("tv-home").captureToImage().asAndroidBitmap()
        try {
            assertEquals(16f / 9f, bitmap.width.toFloat() / bitmap.height, .01f)
            File(target.cacheDir, "plezy-tv-home.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
        card(first).performKeyInput { pressKey(Key.DirectionRight) }
        settle()
        card(second).assertIsFocused()
        expectTitle(second)
        screen.runOnIdle { assertTrue(resumed.isEmpty() && opened.isEmpty()) }
        card(second).performKeyInput { pressKey(Key.DirectionCenter) }
        settle()
        screen.runOnIdle {
            assertEquals(listOf(second.id), resumed)
            assertTrue(opened.isEmpty())
        }
    }

    @Test fun recentFallbackOffersDetailsAndNeverResumes() {
        render(base.copy(continueItems = emptyList()))
        expectTitle(recent)
        screen.onNodeWithTag("cinema-hero-resume", useUnmergedTree = true).assertDoesNotExist()
        screen.onNodeWithTag("cinema-hero-details").assertIsDisplayed().performClick()
        screen.onNodeWithTag("plezy-tv-library-7").assertIsDisplayed().performClick()
        screen.runOnIdle {
            assertEquals(listOf(recent.id), opened)
            assertEquals(listOf(7), libraries)
            assertTrue(resumed.isEmpty())
        }
    }

    @Test fun pausedBackdropKeepsTheFocusedSelection() {
        render()
        val toggle = screen.onNodeWithTag("plezy-tv-rotation")
        toggle.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        settle()
        toggle.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        settle()
        card(first).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        settle()
        screen.mainClock.advanceTimeBy(CONTINUE_BACKDROP_INTERVAL_MS + 500)
        expectTitle(first)
        card(first).assertIsFocused()
        toggle.assertContentDescriptionEquals("배경 자동 전환 시작")
        screen.runOnIdle { assertTrue(resumed.isEmpty() && opened.isEmpty()) }
    }

    @Test fun replacingRowsAndRelockingRemovesPrivateArtworkAndActions() {
        render(base.copy(continueItems = emptyList()))
        refresh(base)
        expectTitle(first)
        val hidden = first.copy(id = 301, libraryId = 8, title = "비공개 작품", viewItemId = 701)
        val unlocked = base.copy(libraries = base.libraries + Library(8, "비공개", "movie", isSpoiler = true),
            spoilerUnlocked = true, continueItems = listOf(hidden), continueDetails = hidden)
        refresh(unlocked)
        expectTitle(hidden)
        refresh(unlocked.copy(spoilerUnlocked = false))
        expectTitle(recent)
        card(hidden).assertDoesNotExist()
        screen.onNodeWithTag("cinema-hero-art-8-301", useUnmergedTree = true).assertDoesNotExist()
        screen.onNodeWithText(hidden.title, useUnmergedTree = true).assertDoesNotExist()
        screen.onNodeWithTag("cinema-hero-resume", useUnmergedTree = true).assertDoesNotExist()
        refresh(base.copy(continueItems = listOf(second)))
        expectTitle(second)
        screen.onNodeWithTag("cinema-hero-resume").performClick()
        screen.runOnIdle { assertEquals(listOf(second.id), resumed) }
    }

    @Composable
    private fun FixtureArtwork(id: Int, modifier: Modifier) {
        if (id == first.id) {
            Image(painterResource(R.drawable.cinema_paradiso_backdrop), null, modifier, contentScale = ContentScale.Crop)
            return
        }
        val (sky, horizon) = when (id % 4) {
            0 -> Color(0xFF0F6169) to Color(0xFFFFD498)
            1 -> Color(0xFF344F9F) to Color(0xFFDBBEE7)
            2 -> Color(0xFF132954) to Color(0xFF8ED7DF)
            else -> Color(0xFF76386C) to Color(0xFFFFA768)
        }
        Canvas(modifier) {
            val w = size.width
            val h = size.height
            drawRect(Brush.verticalGradient(0f to sky, .59f to horizon, 1f to sky))
            val x = w * if (id % 2 == 0) .72f else .37f
            drawCircle(Color(0xFFFFECCE), .12f * size.minDimension, Offset(x, .39f * h))
            repeat(3) { layer ->
                val ridge = Path().apply {
                    moveTo(0f, h)
                    repeat(25) { i ->
                        val y = .48f + .13f * layer + .1f * kotlin.math.sin(i * .53f + layer + id)
                        lineTo(w * i / 24f, h * y)
                    }
                    lineTo(w, h)
                    close()
                }
                drawPath(ridge, Color(0xFF101E37).copy(alpha = .38f + .25f * layer))
            }
        }
    }
}
