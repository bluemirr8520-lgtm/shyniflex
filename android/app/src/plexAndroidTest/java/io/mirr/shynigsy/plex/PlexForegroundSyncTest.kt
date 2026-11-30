package io.mirr.shynigsy.plex

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.PlaybackCompletionSignals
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
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class PlexForegroundSyncTest {
    @get:Rule val screen = createEmptyComposeRule()

    @Test fun visibleBrowserRefreshesContinueBeforeSlowCatalogWithoutBlockingNavigation() {
        val store = SessionStore(InstrumentationRegistry.getInstrumentation().targetContext)
        assumeTrue("Use the separate clean fixture installation", store.loadLast() == null)
        val changed = AtomicBoolean(false)
        val releaseRecent = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val container = when (request.requestUrl?.encodedPath) {
                        "/library/sections" -> """{"Directory":[{"key":"1","type":"movie","title":"Fixture"}]}"""
                        "/hubs/continueWatching" -> {
                            val id = if (changed.get()) 12 else 11
                            """{"Metadata":[{"ratingKey":"$id","librarySectionID":"1","type":"movie","title":"Continue $id","viewOffset":1000}]}"""
                        }
                        "/library/sections/1/all" -> {
                            if (changed.get()) releaseRecent.await(15, TimeUnit.SECONDS)
                            """{"size":1,"Metadata":[{"ratingKey":"21","librarySectionID":"1","type":"movie","title":"Recent"}]}"""
                        }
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
                        scenario.onActivity {
                            val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                            ready = (model.page as? PlexPage.Home)?.let { home -> home.ongoing.singleOrNull()?.id == 11 && home.recent.isNotEmpty() } == true
                        }
                        ready
                    }
                    changed.set(true)
                    PlaybackCompletionSignals.notifyChanged()
                    // The Activity's real RESUMED loop, not a direct model test call, polls.
                    screen.waitUntil(10_000) {
                        var updated = false
                        scenario.onActivity {
                            val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                            updated = (model.page as? PlexPage.Home)?.ongoing?.singleOrNull()?.id == 12
                            assertFalse("Silent sync leaves navigation enabled", model.busy)
                        }
                        updated
                    }
                    assertEquals("Continue did not wait for the recent catalog", 1L, releaseRecent.count)
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java].openSearch() }
                    releaseRecent.countDown()
                    screen.waitForIdle()
                    scenario.onActivity {
                        val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                        assertTrue("Late catalog response must not replace navigation", model.page is PlexPage.Search)
                        model.disconnect()
                    }
                    screen.waitUntil(5_000) {
                        var loggedOut = false
                        scenario.onActivity {
                            val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                            loggedOut = model.page == PlexPage.Login && model.libraries.isEmpty() && !model.busy
                        }
                        loggedOut
                    }
                }
            } finally { releaseRecent.countDown(); store.clear(address) }
        }
    }
}
