package io.mirr.shynigsy.ui

import android.graphics.Bitmap
import android.content.res.Configuration
import androidx.compose.foundation.Image
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.DetailDiscoveryState
import io.mirr.shynigsy.data.MediaDetails
import io.mirr.shynigsy.data.CastMember
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.R
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Synthetic artwork and callbacks only: no account, server, or media Activity. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class CompactDetailScreenTest {
    @get:Rule val screen = createComposeRule()
    private lateinit var inputModeManager: InputModeManager
    private val show = MediaItem(100, 7, "시네마 파라디소", "show",
        summary = "오래된 영화관의 불빛을 따라, 영사 기사와 소년의 기억을 되짚는 이야기.")
    private val special = MediaItem(10, 7, "스페셜", "season", seasonNumber = 0, showId = 100, viewItemId = 700)
    private val regular = MediaItem(11, 7, "시즌 1", "season", seasonNumber = 1, showId = 100, viewItemId = 700)
    private val episode = MediaItem(21, 7, "합성 첫 회차", "episode", seasonNumber = 1, episodeNumber = 1,
        showId = 100, viewItemId = 700, resumeMs = 45_000, durationMs = 2_400_000,
        releaseDate = "2026-11-19", resolutionLabel = "4K", summary = "극장에 모인 사람들이 영화를 기다린다.")
    private fun series(children: List<MediaItem> = listOf(episode)) =
        MediaDetails(show, children, listOf(special, regular), regular.id)

    @Test fun seriesOpensWithThumbnailRowsAndEpisodeTapOpensItsExactDetail() {
        var opened: MediaItem? = null
        var plays = 0
        val detail = mutableStateOf(series())
        render(detail.value, detailState = detail, onOpen = { opened = it }, onPlay = { _, _ -> plays++ })
        screen.onNodeWithTag("compact-detail-title").assertTextEquals(show.title)
        saveScreenshot("compact-episode-list.png")
        screen.onNodeWithTag("compact-detail-art", useUnmergedTree = true).assertIsDisplayed()
        scrollToRow(episode)
        val art = screen.onNodeWithTag("compact-episode-art-${compactMediaIdentity(episode)}", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("Episode artwork is a horizontal thumbnail", 16f / 9f, art.width / art.height, .02f)
        screen.onNodeWithTag(episodeBadgeTag(episode), useUnmergedTree = true).assertDoesNotExist()
        screen.runOnIdle { detail.value = series(listOf(episode.copy(watched = true, resumeMs = 0))) }
        assertBadgeInsideArtwork(episodeBadgeTag(episode), "compact-episode-art-${compactMediaIdentity(episode)}")
        screen.runOnIdle { detail.value = series() }
        screen.onNodeWithTag(episodeBadgeTag(episode), useUnmergedTree = true).assertDoesNotExist()
        screen.onNodeWithTag(rowTag(episode)).performClick()
        screen.runOnIdle {
            assertEquals("The episode detail retains the authorized View and resume snapshot", episode, opened)
            assertEquals("Opening an episode is not an implicit play request", 0, plays)
        }
    }

    @Test fun episodePlayButtonTargetsTheSelectedEpisodeAndRespectsBusyState() {
        val busy = mutableStateOf(false)
        var opened: MediaItem? = null
        val plays = mutableListOf<Pair<MediaItem, Boolean>>()
        val watched = episode.copy(id = 29, episodeNumber = 2, watched = true, resumeMs = 0)
        render(series(listOf(episode, watched)), busy = busy, onOpen = { opened = it },
            onPlay = { item, restart -> plays.add(item to restart) })
        screen.onNodeWithTag("detail-episode-list").performClick()
        for (item in listOf(episode, watched)) {
            scrollToRow(item)
            screen.onNodeWithTag("mobile-episode-play-${compactMediaIdentity(item)}").assertIsDisplayed().performClick()
        }
        screen.runOnIdle {
            assertNull(opened)
            assertEquals(listOf(episode to false, watched to true), plays)
            busy.value = true
        }
        screen.onNodeWithTag("mobile-episode-play-${compactMediaIdentity(watched)}").assertIsNotEnabled()
    }

    @Test fun seasonSelectorPreservesSpecialSeasonZeroAndBusyDisablesActions() {
        val busy = mutableStateOf(false)
        var selected: MediaItem? = null
        var opened: MediaItem? = null
        render(series().copy(selectedSeasonId = special.id), busy = busy,
            onSeason = { selected = it }, onOpen = { opened = it })
        screen.onNodeWithTag("compact-detail").performScrollToNode(hasTestTag("compact-seasons"))
        screen.onNodeWithTag(seasonTag(regular)).assertIsDisplayed()
        screen.onNodeWithTag(seasonTag(special)).assertIsSelected().assertIsDisplayed().performClick()
        screen.runOnIdle { assertEquals(special, selected); assertNull(opened); busy.value = true }
        screen.waitForIdle()
        screen.onNodeWithTag(seasonTag(regular)).assertIsNotEnabled()
        screen.onNodeWithTag(seasonTag(special)).assertIsNotEnabled()
        scrollToRow(episode)
        screen.onNodeWithTag(rowTag(episode)).assertIsNotEnabled()
    }

    @Test fun watchSwitchAndLongPressDoNotTriggerEpisodeNavigationAndTvFocusWorks() {
        var opened: MediaItem? = null
        var changed: Pair<MediaItem, Boolean>? = null
        var options: MediaItem? = null
        render(series(), onOpen = { opened = it }, onWatched = { item, value -> changed = item to value },
            onWatchOptions = { options = it }, television = true)
        screen.onNodeWithTag("detail-episode-list").performClick()
        screen.onNodeWithTag(rowTag(episode)).assertIsFocused().assertIsDisplayed()
        screen.onNodeWithTag(watchTag(episode), useUnmergedTree = true).performClick()
        screen.runOnIdle { assertEquals(episode to true, changed); assertNull(opened); assertNull(options) }
        screen.onNodeWithTag(rowTag(episode)).performTouchInput { longClick() }
        screen.runOnIdle { assertEquals(episode, options); assertNull(opened) }
        screen.runOnIdle { assertTrue(inputModeManager.requestInputMode(InputMode.Keyboard)) }
        screen.waitForIdle()
        screen.onNodeWithTag(rowTag(episode)).performSemanticsAction(SemanticsActions.RequestFocus) { request ->
            assertTrue("A D-pad user can focus the whole episode row", request())
        }
        screen.onNodeWithTag(rowTag(episode)).assertIsFocused()
    }

    @Test fun resolutionSelectionDoesNotPlayAndPlayActionsKeepTheOriginalEpisode() {
        val selected = mutableStateOf<Int?>(null)
        val plays = mutableListOf<Pair<MediaItem, Boolean>>()
        val detail = mutableStateOf(MediaDetails(episode))
        render(detail.value, detailState = detail, versions = listOf(
            MediaVersion(901, "합성 고해상도", resolution = "2160p"),
            MediaVersion(902, "합성 일반 해상도", resolution = "1080p")), selectedPart = selected,
            onVersion = { selected.value = it }, onPlay = { item, restart -> plays.add(item to restart) })
        saveScreenshot("compact-resolution-detail.png")
        screen.runOnIdle { detail.value = MediaDetails(episode.copy(watched = true, resumeMs = 0)) }
        screen.onNodeWithTag("compact-detail-play").assertTextEquals("다시 재생")
        screen.onNodeWithTag("compact-detail-restart").assertDoesNotExist()
        screen.runOnIdle { detail.value = MediaDetails(episode) }
        screen.onNodeWithTag("compact-detail-more").performClick()
        screen.onNodeWithTag("compact-detail-resolution").performClick()
        screen.onNodeWithTag("resolution-folder-2160p").performClick()
        screen.runOnIdle { assertEquals(901, selected.value); assertTrue(plays.isEmpty()) }
        screen.onNodeWithTag("compact-detail-more").performClick()
        screen.onNodeWithTag("compact-detail-restart").performClick()
        screen.onNodeWithTag("compact-detail-play").assertTextEquals("이어보기").performClick()
        screen.runOnIdle { assertEquals(listOf(episode to true, episode to false), plays) }
    }

    @Test fun relockRemovesPrivateEpisodesSeasonsAndAnEntirePrivateDetail() {
        val hiddenEpisode = episode.copy(id = 22, isSpoiler = true, title = "합성 비공개 회차")
        val hiddenSeason = special.copy(id = 12, isSpoiler = true, title = "합성 비공개 시즌")
        val unlocked = mutableStateOf(true)
        val detail = mutableStateOf(series(listOf(episode, hiddenEpisode)).copy(seasons = listOf(regular, hiddenSeason)))
        render(detail.value, detailState = detail, unlocked = unlocked)
        scrollToRow(hiddenEpisode)
        screen.onNodeWithTag(rowTag(hiddenEpisode)).assertIsDisplayed()
        screen.runOnIdle { unlocked.value = false }
        screen.waitForIdle()
        screen.onNodeWithTag(rowTag(hiddenEpisode)).assertDoesNotExist()
        screen.onNodeWithTag(seasonTag(hiddenSeason)).assertDoesNotExist()
        screen.onNodeWithTag(rowTag(episode)).assertExists()
        screen.runOnIdle { detail.value = MediaDetails(hiddenEpisode) }
        screen.waitForIdle()
        screen.onNodeWithTag("compact-detail").assertDoesNotExist()
    }

    @Test fun loadingEmptyAndErrorStatusesNeverStartPlayback() {
        val busy = mutableStateOf(true)
        val error = mutableStateOf<String?>(null)
        var plays = 0
        render(series(emptyList()), busy = busy, error = error, onPlay = { _, _ -> plays++ })
        screen.onNodeWithTag("compact-episodes-loading").assertExists()
        screen.runOnIdle { busy.value = false }
        screen.waitForIdle()
        screen.onNodeWithTag("compact-episodes-loading").assertDoesNotExist()
        screen.onNodeWithTag("compact-episodes-empty").assertExists()
        screen.runOnIdle { error.value = "합성 목록 오류" }
        screen.waitForIdle()
        screen.onNodeWithTag("compact-detail-error").assertTextEquals("합성 목록 오류")
        screen.runOnIdle { assertEquals(0, plays) }
    }

    @Test fun homeOverviewShowsPosterAndSummaryBeforeALongEpisodeList() {
        val episodes = (1..80).map { number -> episode.copy(id = 20 + number, episodeNumber = number, title = "합성 $number 회차") }
        var opened: MediaItem? = null
        var plays = 0
        render(series(episodes), onOpen = { opened = it }, onPlay = { _, _ -> plays++ })
        screen.onNodeWithTag("compact-detail-art", useUnmergedTree = true).assertIsDisplayed()
        screen.onNodeWithTag(artTag(show), useUnmergedTree = true).assertIsDisplayed()
        screen.onNodeWithTag("compact-detail-metadata", useUnmergedTree = true).assertTextContains("시즌 1", substring = true)
        val summary = screen.onNodeWithTag("compact-detail-summary").assertIsDisplayed()
            .assertTextEquals(show.summary).fetchSemanticsNode().boundsInRoot
        saveScreenshot("compact-home-overview.png")
        val play = screen.onNodeWithTag("compact-detail-play").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val full = screen.onNodeWithTag("compact-detail").fetchSemanticsNode().boundsInRoot
        val list = screen.onNodeWithTag("detail-episode-list").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The play button shares its row with the episode shortcut",
            play.width < full.width * .7f && play.right <= list.left && list.top < play.bottom && play.top < list.bottom)
        screen.onNodeWithTag("compact-detail-play").assertTextEquals("S1E1")
        assertTrue("Summary follows playback", play.bottom <= summary.top)
        screen.onNodeWithTag("compact-detail-play").performClick()
        scrollToRow(episodes.first())
        screen.onNodeWithTag(rowTag(episodes.first())).assertIsDisplayed()
        screen.onNodeWithTag(rowTag(episodes.last())).assertDoesNotExist()
        screen.runOnIdle { assertNull(opened); assertEquals(1, plays) }
    }

    @Test fun ratingCanBeSavedReopenedAndClearedWithoutPlaying() {
        var plays = 0
        render(MediaDetails(episode), onPlay = { _, _ -> plays++ })
        screen.onNodeWithTag("compact-detail-rating").performClick()
        screen.onNodeWithContentDescription("4점").performClick()
        screen.onNodeWithText("저장").performClick()
        screen.onNodeWithTag("compact-detail-rating").performClick()
        screen.onNodeWithContentDescription("4점").assertIsSelected()
        screen.onNodeWithText("평점 지우기").performClick()
        screen.onNodeWithTag("compact-detail-rating").performClick()
        screen.onNodeWithText("저장").assertIsNotEnabled()
        screen.onNodeWithText("취소").performClick()
        screen.runOnIdle { assertEquals(0, plays) }
    }

    @Test fun tvStartsAtPlayAndRemoteJumpsToEpisodesWithoutPlaying() {
        val episodes = (1..80).map { number -> episode.copy(id = 20 + number, episodeNumber = number, title = "합성 $number 회차") }
        var opened: MediaItem? = null
        var plays = 0
        render(series(episodes), television = true,
            onOpen = { opened = it }, onPlay = { _, _ -> plays++ })
        assertSingleOverview()
        screen.onNodeWithTag("compact-detail-play").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionRight) }
        screen.onNodeWithTag("detail-episode-list").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        screen.onNodeWithTag(rowTag(episodes.first())).assertIsDisplayed().assertIsFocused()
        screen.runOnIdle { assertNull(opened); assertEquals(0, plays) }
        screen.onNodeWithTag(rowTag(episodes.first())).performKeyInput { pressKey(Key.DirectionCenter) }
        screen.runOnIdle { assertEquals(episodes.first(), opened); assertEquals(0, plays) }
    }

    @Test fun tvSeasonChangesRestoreFocusAfterBusyAndHandleEmptySeasons() {
        val initial = series()
        val detail = mutableStateOf(initial)
        val busy = mutableStateOf(false)
        var requested: MediaItem? = null
        render(initial, detailState = detail, busy = busy, television = true,
            onSeason = { requested = it; busy.value = true })
        screen.onNodeWithTag("detail-episode-list").performClick()
        screen.onNodeWithTag(seasonTag(special)).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        screen.onNodeWithTag(seasonTag(special)).assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        screen.onNodeWithTag(seasonTag(special)).assertIsNotEnabled()
        screen.runOnIdle {
            assertEquals(special, requested)
            detail.value = series(emptyList()).copy(selectedSeasonId = special.id)
            busy.value = false
        }
        screen.onNodeWithTag(seasonTag(special)).assertIsSelected().assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionRight) }
        screen.onNodeWithTag(seasonTag(regular)).assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        screen.onNodeWithTag(seasonTag(regular)).assertIsNotEnabled()
        screen.runOnIdle {
            assertEquals(regular, requested)
            detail.value = initial
            busy.value = false
        }
        screen.onNodeWithTag(rowTag(episode)).assertIsDisplayed().assertIsFocused()
    }

    @Test fun tvDiscoveryJumpCanReachRetryWhileNoCardsAreAvailable() {
        val episodes = (1..60).map { episode.copy(id = 20 + it, episodeNumber = it) }
        val frame = mutableStateOf(DetailDiscoveryState(show, relatedLoading = true))
        render(series(episodes), television = true, discovery = frame)
        screen.onNodeWithTag("compact-detail-more").performClick()
        screen.onNodeWithTag("compact-detail-discovery-jump").performClick()
        screen.onNodeWithTag("compact-detail-discovery-heading").assertIsDisplayed().assertIsFocused()
        screen.runOnIdle { frame.value = DetailDiscoveryState(show, relatedError = "목록을 불러올 수 없습니다") }
        screen.onNodeWithTag("compact-detail-discovery-heading").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionDown) }
        screen.onNodeWithText("다시 시도").assertIsDisplayed().assertIsFocused()
    }

    @Test fun tvReturnsToTheLastEpisodeAfterOpeningItsDetail() {
        val second = episode.copy(id = 22, episodeNumber = 2, title = "두 번째 회차")
        val original = series(listOf(episode, second))
        val detail = mutableStateOf(original)
        render(original, detailState = detail, television = true, onOpen = { detail.value = MediaDetails(it) })
        screen.onNodeWithTag("detail-episode-list").performClick()
        screen.onNodeWithTag(rowTag(episode)).assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        screen.onNodeWithTag(rowTag(second)).assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        screen.onNodeWithTag("compact-detail-title").assertTextEquals(second.title)
        screen.runOnIdle { detail.value = original }
        screen.onNodeWithTag(rowTag(second)).assertIsDisplayed().assertIsFocused()
    }

    @Test fun tabletUsesOneScrollablePageForOverviewAndEpisodes() {
        var played: MediaItem? = null
        render(series(), tablet = true, onPlay = { item, _ -> played = item })
        assertSingleOverview()
        screen.onNodeWithTag("detail-episode-list").performClick()
        scrollToRow(episode)
        screen.onNodeWithTag(rowTag(episode)).assertIsDisplayed()
        screen.onNodeWithTag("mobile-episode-play-${compactMediaIdentity(episode)}").performClick()
        screen.runOnIdle { assertEquals(episode, played) }
    }

    @Test fun tabletCanJumpPastLongEpisodeListToWrappedCast() {
        val cast = (0..11).map { CastMember("합성 배우 $it", "역할", ppkey = "person-$it") }
        val episodes = (1..60).map { episode.copy(id = 20 + it, episodeNumber = it) }
        var selected: CastMember? = null
        var played = 0
        render(series(episodes).copy(castMembers = cast), tablet = true,
            onActor = { selected = it }, onPlay = { _, _ -> played++ })
        screen.onNodeWithTag("compact-detail-more").performClick()
        screen.onNodeWithTag("compact-detail-discovery-jump").performClick()
        screen.onNodeWithTag("detail-cast").assertIsDisplayed()
        screen.onNodeWithTag(rowTag(episodes.first())).assertDoesNotExist()
        screen.onNodeWithTag("detail-cast-11").performScrollTo().assertIsDisplayed().performClick()
        screen.runOnIdle { assertEquals(cast.last(), selected); assertEquals(0, played) }
    }

    private fun assertSingleOverview() {
        val page = screen.onNodeWithTag("compact-detail").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val art = screen.onNodeWithTag("compact-detail-art", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val play = screen.onNodeWithTag("compact-detail-play").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val summary = screen.onNodeWithTag("compact-detail-summary").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The backdrop spans the page", art.width >= page.width * .9f)
        assertTrue("Synopsis follows the play controls", play.bottom <= summary.top)
        screen.onNodeWithTag("detail-overview-pane").assertDoesNotExist()
        screen.onNodeWithTag("detail-actions-pane").assertDoesNotExist()
    }

    @Suppress("DEPRECATION")
    private fun render(
        detail: MediaDetails,
        detailState: State<MediaDetails>? = null,
        busy: State<Boolean>? = null,
        error: State<String?>? = null,
        unlocked: State<Boolean>? = null,
        versions: List<MediaVersion> = emptyList(),
        selectedPart: State<Int?>? = null,
        onOpen: (MediaItem) -> Unit = {},
        onPlay: (MediaItem, Boolean) -> Unit = { _, _ -> },
        onSeason: (MediaItem) -> Unit = {},
        onVersion: (Int?) -> Unit = {},
        onWatchOptions: (MediaItem) -> Unit = {},
        onWatched: (MediaItem, Boolean) -> Unit = { _, _ -> },
        television: Boolean = false,
        tablet: Boolean = false,
        discovery: State<DetailDiscoveryState>? = null,
        onActor: (CastMember) -> Unit = {},
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(!television)
        val base = instrumentation.targetContext
        val context = if (television) base.createConfigurationContext(Configuration(base.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
        }) else base
        screen.mainClock.autoAdvance = true
        val content: @Composable () -> Unit = {
            inputModeManager = LocalInputModeManager.current
            val configuration = Configuration(LocalConfiguration.current).apply {
                smallestScreenWidthDp = if (tablet) 600 else 360
            }
            CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides configuration) {
                MaterialTheme(colorScheme = darkColorScheme(), typography = CompactTypography, shapes = CompactShapes) {
                    Surface {
                        val current = detailState?.value ?: detail
                        rememberSaveableStateHolder().SaveableStateProvider(compactMediaIdentity(current.item)) {
                            CompactDetailContent(current, versions, selectedPart?.value,
                                busy?.value ?: false, error?.value, unlocked?.value ?: false,
                                onPlay, onOpen, onSeason, onVersion, onWatchOptions, onWatched,
                                artwork = { item, modifier -> Image(painterResource(R.drawable.cinema_paradiso_backdrop), null,
                                    modifier.testTag(artTag(item)), contentScale = ContentScale.Crop) },
                                ratingScope = "device-test-account",
                                discovery = discovery?.value,
                                libraries = listOf(Library(7, "합성 TV", "tv")), onSelectActor = onActor)
                        }
                    }
                }
            }
        }
        screen.setContent {
            if (television || tablet) {
                val size = DpSize(1280.dp, if (television) 720.dp else 800.dp)
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) { content() }
            } else content()
        }
        screen.waitForIdle()
    }

    private fun saveScreenshot(filename: String) {
        val bitmap = screen.onRoot().captureToImage().asAndroidBitmap()
        val directory = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)!!
        File(directory, filename).outputStream().use { output ->
            assertTrue("The synthetic detail screenshot must be saved", bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
    }

    private fun assertBadgeInsideArtwork(badgeTag: String, artworkTag: String) {
        val badge = screen.onNodeWithTag(badgeTag, useUnmergedTree = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val artwork = screen.onNodeWithTag(artworkTag, useUnmergedTree = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        assertTrue("The watched state stays on top of its own artwork",
            badge.left >= artwork.left && badge.top >= artwork.top &&
                badge.right <= artwork.right && badge.bottom <= artwork.bottom)
    }

    private fun episodeBadgeTag(item: MediaItem) = "compact-episode-watched-${compactMediaIdentity(item)}"
    private fun scrollToRow(item: MediaItem) {
        screen.onNodeWithTag("compact-detail").performScrollToNode(hasTestTag(rowTag(item)))
    }
    private fun rowTag(item: MediaItem) = "compact-episode-${compactMediaIdentity(item)}"
    private fun watchTag(item: MediaItem) = "compact-episode-watch-${compactMediaIdentity(item)}"
    private fun seasonTag(item: MediaItem) = "compact-season-${compactMediaIdentity(item)}"
    private fun artTag(item: MediaItem) = "compact-art-${compactMediaIdentity(item)}"
}
