package io.mirr.shynigsy.plex

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.ui.compactMediaIdentity
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PlexDetailLoadingTest {
    @get:Rule val screen = createEmptyComposeRule()

    @Test fun slowFirstSeasonDoesNotBlockSwitchingAndCannotReplaceTheNewSelection() {
        val store = SessionStore(InstrumentationRegistry.getInstrumentation().targetContext)
        assumeTrue("Use the separate clean fixture installation", store.loadLast() == null)
        val oldStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val oldReturned = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val container = when (request.requestUrl?.encodedPath) {
                        "/library/sections" -> """{"Directory":[{"key":"1","type":"show","title":"Fixture"}]}"""
                        "/library/metadata/10" -> """{"Metadata":[{"ratingKey":"10","librarySectionID":"1","type":"show","title":"Series"}]}"""
                        "/library/metadata/10/children" -> """{"Metadata":[
                            {"ratingKey":"21","librarySectionID":"1","type":"season","title":"Season 1","index":1,"parentRatingKey":"10"},
                            {"ratingKey":"22","librarySectionID":"1","type":"season","title":"Season 2","index":2,"parentRatingKey":"10"}]}"""
                        "/library/metadata/21/children" -> {
                            oldStarted.countDown()
                            releaseOld.await(15, TimeUnit.SECONDS)
                            oldReturned.countDown()
                            """{"Metadata":[{"ratingKey":"31","librarySectionID":"1","type":"episode","title":"Old episode"}]}"""
                        }
                        "/library/metadata/22/children" -> """{"Metadata":[{"ratingKey":"32","librarySectionID":"1","type":"episode","title":"New episode"}]}"""
                        else -> "{}"
                    }
                    return MockResponse().setBody("""{"MediaContainer":$container}""")
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val address = server.url("/").toString().trimEnd('/')
            try {
                ActivityScenario.launch(PlexMainActivity::class.java).use { scenario ->
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java].connect(address, "test-token") }
                    screen.waitUntil(10_000) {
                        var ready = false
                        scenario.onActivity { ready = ViewModelProvider(it)[PlexBrowseModel::class.java].page is PlexPage.Home }
                        ready
                    }
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java]
                        .openItem(MediaItem(10, 1, "Series", "show")) }
                    assertTrue(oldStarted.await(5, TimeUnit.SECONDS))
                    lateinit var nextSeasonTag: String
                    scenario.onActivity {
                        val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                        val detail = model.page as PlexPage.Detail
                        assertFalse("Season choices are usable before the old children return", model.busy)
                        assertTrue(detail.childrenLoading)
                        nextSeasonTag = "compact-season-${compactMediaIdentity(detail.seasons.single { it.id == 22 })}"
                    }
                    screen.onNodeWithTag("compact-detail").performScrollToNode(hasTestTag("compact-seasons"))
                    screen.onNodeWithTag(nextSeasonTag).assertIsEnabled().assertIsDisplayed().performClick()
                    screen.waitUntil(5_000) {
                        var ready = false
                        scenario.onActivity {
                            val detail = ViewModelProvider(it)[PlexBrowseModel::class.java].page as? PlexPage.Detail
                            ready = detail?.selectedSeasonId == 22 && detail.children.singleOrNull()?.id == 32 && !detail.childrenLoading
                        }
                        ready
                    }
                    releaseOld.countDown()
                    assertTrue(oldReturned.await(5, TimeUnit.SECONDS))
                    screen.waitForIdle()
                    screen.onNodeWithTag("compact-detail").performScrollToNode(hasTestTag("compact-seasons"))
                    screen.onNodeWithTag(nextSeasonTag).assertIsSelected()
                    screen.onNodeWithTag("compact-detail").performScrollToNode(hasText("New episode"))
                    screen.onNodeWithText("New episode").assertIsDisplayed()
                    screen.onNodeWithText("Old episode").assertDoesNotExist()
                    scenario.onActivity {
                        val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                        val detail = model.page as PlexPage.Detail
                        assertEquals(22, detail.selectedSeasonId ?: -1)
                        assertEquals(32, detail.children.single().id)
                        assertFalse(model.busy)
                        model.openSearch()
                    }
                    screen.waitForIdle()
                    scenario.onActivity { assertTrue(ViewModelProvider(it)[PlexBrowseModel::class.java].page is PlexPage.Search) }
                }
            } finally { releaseOld.countDown(); store.clear(address) }
        }
    }
}
