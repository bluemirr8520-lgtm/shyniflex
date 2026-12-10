package io.mirr.shynigsy.plex

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/** The real catalog and model use a loopback hub; playback stops at the prepared spec. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PlexLibraryContinueUiTest {
    @get:Rule val screen = createAndroidComposeRule<ComponentActivity>()
    private lateinit var model: PlexBrowseModel
    private lateinit var inputModeManager: InputModeManager
    private val prepared = AtomicReference<PlaybackSpec?>()
    private val preparationFailure = AtomicReference<Throwable?>()
    private val metadataRequests = AtomicInteger()
    private val playbackAttempts = AtomicInteger()
    private val mutationStarted = CountDownLatch(1)
    private val releaseMutation = CountDownLatch(1)
    private val mutationFinished = AtomicBoolean()
    private val holdShelf = AtomicBoolean()
    private val shelfStarted = CountDownLatch(1)
    private val releaseShelf = CountDownLatch(1)
    private var clickedFromStart: Boolean? = null

    @Test fun phoneFiltersHubByLibraryOmitsWatchedAndResumesDirectlyAtSavedPosition() = withFixture(false) {
        screen.onNodeWithTag("plex-library-continue").assertIsDisplayed()
        screen.onNodeWithTag("tv-media-1-11").assertIsDisplayed()
        screen.onNodeWithTag("tv-media-1-12").assertExists()
        screen.onNode(hasText("시즌 1 · 1화") and hasAnyAncestor(hasTestTag("tv-media-1-11")),
            useUnmergedTree = true).assertExists()
        screen.onNodeWithTag("plex-library-continue-1-13").assertDoesNotExist()
        screen.onNodeWithTag("plex-library-continue-2-21").assertDoesNotExist()
        val progress = screen.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and
                hasAnyAncestor(hasTestTag("tv-media-1-11")), useUnmergedTree = true,
        ).fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(65_000f / 600_000f, progress.current, .001f)

        openLibrary(2)
        screen.onNodeWithTag("tv-media-2-21").assertIsDisplayed()
        screen.onNodeWithTag("plex-library-continue-1-11").assertDoesNotExist()
        openLibrary(1)
        screen.onNodeWithTag("tv-media-1-11").performClick()
        assertPreparedAtSavedPosition()
    }

    @Test fun televisionMovesAcrossContinueCardsAndCenterResumesTheFocusedEpisode() = withFixture(true) {
        screen.onNodeWithTag("plex-library-continue").assertIsDisplayed()
        screen.onNodeWithTag("tv-media-1-11").assertIsDisplayed().assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionRight) }
        screen.onNodeWithTag("tv-media-1-12").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionLeft) }
        screen.onNodeWithTag("tv-media-1-11").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionCenter) }
        assertPreparedAtSavedPosition()
    }

    @Test fun continueClickCannotCancelAnExplicitWatchStateMutation() = withFixture(false) {
        screen.runOnIdle { model.setWatched(model.libraryContinue(1).single { it.id == 12 }, false) }
        assertTrue(mutationStarted.await(5, TimeUnit.SECONDS))
        screen.onNodeWithTag("tv-media-1-11").performClick()
        screen.waitUntil(5_000) { playbackAttempts.get() == 1 }
        assertNull(prepared.get())
        assertNull(preparationFailure.get())
        assertEquals("No playback metadata may interrupt the mutation", 0, metadataRequests.get())
        screen.runOnIdle {
            assertTrue("The watch-state request still owns busy", model.busy)
            assertTrue(model.libraryContinue(1).any { it.id == 12 })
        }
        releaseMutation.countDown()
        screen.waitUntil(10_000) { !model.busy && model.libraryContinue(1).none { it.id == 12 } }
        assertTrue(mutationFinished.get())
    }

    @Test fun continueClickCanPreemptAShelfReadAndReturnRefreshesThatShelf() = withFixture(false) {
        holdShelf.set(true)
        screen.runOnIdle { model.reload() }
        assertTrue(shelfStarted.await(5, TimeUnit.SECONDS))
        screen.runOnIdle { assertTrue(model.busy) }
        screen.onNodeWithTag("tv-media-1-11").performClick()
        assertPreparedAtSavedPosition()
        assertEquals("The old catalog response is still held", 1L, releaseShelf.count)
        screen.runOnIdle { assertTrue((model.page as PlexPage.Shelf).needsRefresh) }
        holdShelf.set(false)
        releaseShelf.countDown()
        screen.runOnIdle { model.playerReturned(null) }
        screen.waitUntil(10_000) { !model.busy && (model.page as? PlexPage.Shelf)?.needsRefresh == false }
    }

    private fun assertPreparedAtSavedPosition() {
        screen.waitUntil(10_000) { prepared.get() != null || preparationFailure.get() != null }
        assertNull("Playback preparation should succeed", preparationFailure.get())
        val spec = requireNotNull(prepared.get())
        assertEquals(11, spec.itemId)
        assertEquals(90, spec.partId)
        assertEquals(65_000L, spec.resumeMs)
        assertEquals("Only playback preparation fetches metadata; no detail page is opened", 1, metadataRequests.get())
        screen.runOnIdle {
            assertEquals(false, clickedFromStart)
            assertEquals(1, (model.page as PlexPage.Shelf).library.id)
            assertFalse(model.busy)
        }
    }

    private fun openLibrary(id: Int) {
        screen.runOnIdle { model.openLibrary(model.libraries.single { it.id == id }) }
        screen.waitUntil(10_000) {
            (model.page as? PlexPage.Shelf)?.library?.id == id && !model.busy && model.libraryContinue(id).isNotEmpty()
        }
        screen.waitForIdle()
    }

    @Suppress("DEPRECATION")
    private fun withFixture(television: Boolean, check: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val store = SessionStore(instrumentation.targetContext)
        assumeTrue("Use the separate clean fixture installation", store.loadLast() == null)
        instrumentation.setInTouchMode(!television)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("X-Plex-Token") != "fixture-token") return MockResponse().setResponseCode(401)
                    val container = when (request.requestUrl?.encodedPath) {
                        "/library/sections" -> JSONObject().put("Directory", JSONArray()
                            .put(JSONObject().put("key", "1").put("type", "show").put("title", "Series library"))
                            .put(JSONObject().put("key", "2").put("type", "movie").put("title", "Movie library")))
                        "/hubs/continueWatching" -> JSONObject().put("Metadata", JSONArray()
                            .put(episode(11, 65_000)).apply { if (!mutationFinished.get()) put(episode(12, 0)) }
                            .put(episode(13, 90_000).put("viewCount", 1))
                            .put(JSONObject().put("ratingKey", "21").put("librarySectionID", "2")
                                .put("type", "movie").put("title", "Other library movie")
                                .put("duration", 600_000).put("viewOffset", 70_000)))
                        "/:/unscrobble" -> {
                            mutationStarted.countDown()
                            releaseMutation.await(15, TimeUnit.SECONDS)
                            mutationFinished.set(true)
                            JSONObject()
                        }
                        "/library/sections/1/all" -> {
                            if (holdShelf.get() && request.requestUrl?.queryParameter("X-Plex-Container-Size") == "60") {
                                shelfStarted.countDown()
                                releaseShelf.await(15, TimeUnit.SECONDS)
                            }
                            JSONObject().put("Metadata", JSONArray((31..36).map { episode(it, 0) }))
                                .put("size", 6).put("totalSize", 6)
                        }
                        "/library/metadata/11" -> {
                            metadataRequests.incrementAndGet()
                            val part = JSONObject().put("id", 90).put("key", "/library/parts/90/file.mkv")
                                .put("container", "mkv")
                            val media = JSONObject().put("id", 70).put("container", "mkv").put("videoCodec", "h264")
                                .put("audioCodec", "aac").put("videoResolution", "1080")
                                .put("width", 1920).put("height", 1080).put("Part", JSONArray().put(part))
                            val row = episode(11, 65_000).put("Media", JSONArray().put(media))
                            JSONObject().put("Metadata", JSONArray().put(row))
                        }
                        "/video/:/transcode/universal/decision" -> JSONObject()
                            .put("generalDecisionCode", 1001).put("transcodeDecisionCode", 1001)
                        else -> JSONObject().put("Metadata", JSONArray()).put("size", 0).put("totalSize", 0)
                    }
                    return MockResponse().setBody(JSONObject().put("MediaContainer", container).toString())
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val address = server.url("/").toString().trimEnd('/')
            try {
                screen.runOnIdle {
                    model = ViewModelProvider(screen.activity)[PlexBrowseModel::class.java]
                    model.connect(address, "fixture-token")
                }
                val width = if (television) 1280 else 420
                val height = if (television) 720 else 900
                screen.setContent {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width.dp, height.dp))) {
                        val config = Configuration(LocalConfiguration.current).apply {
                            smallestScreenWidthDp = min(width, height)
                            screenWidthDp = width
                            screenHeightDp = height
                            uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or
                                if (television) Configuration.UI_MODE_TYPE_TELEVISION else Configuration.UI_MODE_TYPE_NORMAL
                            orientation = if (television) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                        }
                        val context = LocalContext.current.createConfigurationContext(config)
                        inputModeManager = LocalInputModeManager.current
                        CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides config) {
                            MaterialTheme(colorScheme = darkColorScheme()) {
                                Surface(Modifier.fillMaxSize()) {
                                    (model.page as? PlexPage.Shelf)?.let { shelf ->
                                        PlexCatalog(shelf, model, play = { item, fromStart ->
                                            clickedFromStart = fromStart
                                            screen.activity.lifecycleScope.launch {
                                                try { prepared.set(model.playback(item, fromStart)?.second) }
                                                catch (failure: Throwable) { preparationFailure.set(failure) }
                                                finally { playbackAttempts.incrementAndGet() }
                                            }
                                        }, onWatch = {})
                                    }
                                }
                            }
                        }
                    }
                }
                screen.waitUntil(10_000) { model.page is PlexPage.Home && !model.busy && model.libraryContinue(1).size == 2 }
                if (television) screen.runOnIdle { inputModeManager.requestInputMode(InputMode.Keyboard) }
                openLibrary(1)
                check()
            } finally {
                releaseMutation.countDown()
                releaseShelf.countDown()
                if (::model.isInitialized) {
                    screen.runOnIdle { model.disconnect() }
                    screen.waitUntil(5_000) { model.page == PlexPage.Login && !model.busy }
                }
                store.clear(address)
            }
        }
    }

    private fun episode(id: Int, offset: Long): JSONObject = JSONObject()
        .put("ratingKey", id.toString()).put("librarySectionID", "1").put("type", "episode")
        .put("title", "Episode $id").put("grandparentTitle", "Series one").put("grandparentRatingKey", "101")
        .put("parentIndex", 1).put("index", id - 10).put("duration", 600_000).put("viewOffset", offset)
}
