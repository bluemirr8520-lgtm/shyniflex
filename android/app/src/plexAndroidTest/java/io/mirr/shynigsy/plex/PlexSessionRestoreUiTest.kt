package io.mirr.shynigsy.plex

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.ui.CinemaAppearanceTheme
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PlexSessionRestoreUiTest {
    @get:Rule val screen = createAndroidComposeRule<ComponentActivity>()

    @Test fun savedSessionOpensMobileHomeWithoutFlashingLoginOrLoadingRows() {
        val app = screen.activity.application
        assumeTrue("Run in an isolated test app",
            app.packageName.endsWith(".debug") || app.packageName.endsWith(".spoilerqa"))
        val sessions = SessionStore(app)
        assumeTrue("Use a clean fixture", sessions.loadLast() == null && PlexAccountStore(app).load() == null)
        val sectionsRequested = CountDownLatch(1)
        val releaseSections = CountDownLatch(1)
        val recentRequested = CountDownLatch(1)
        val releaseRecent = CountDownLatch(1)
        val token = "restore-fixture-token"
        val title = "Fixture movie"
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("X-Plex-Token") != token) return MockResponse().setResponseCode(401)
                    val container = when (request.requestUrl?.encodedPath) {
                        "/library/sections" -> {
                            sectionsRequested.countDown()
                            if (!releaseSections.await(10, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                            """{"Directory":[{"key":"7","type":"movie","title":"Fixture library"}]}"""
                        }
                        "/library/sections/7/all" -> {
                            recentRequested.countDown()
                            if (!releaseRecent.await(10, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                            """{"Metadata":[{"ratingKey":"42","librarySectionID":"7","type":"movie","title":"$title"}]}"""
                        }
                        else -> """{"Metadata":[],"size":0,"totalSize":0}"""
                    }
                    return MockResponse().setBody("""{"MediaContainer":$container}""")
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val address = server.url("/").toString().trimEnd('/')
            try {
                // Exercise the real startup path. Creating the model triggers reconnect().
                sessions.save(address, token, "Plex")
                val model = screen.runOnUiThread { ViewModelProvider(screen.activity)[PlexBrowseModel::class.java] }
                screen.setContent {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 900.dp))) {
                        val config = Configuration(LocalConfiguration.current).apply {
                            smallestScreenWidthDp = 420
                            screenWidthDp = 420
                            screenHeightDp = 900
                            orientation = Configuration.ORIENTATION_PORTRAIT
                            uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_NORMAL
                        }
                        val context = LocalContext.current
                        val phone = remember(context, config) { context.createConfigurationContext(config) }
                        CompositionLocalProvider(LocalContext provides phone, LocalConfiguration provides config) {
                            CinemaAppearanceTheme {
                                PlexBrowser("PLEXMINI", model, play = { _, _ -> error("Unexpected playback") }, onUpdate = {})
                            }
                        }
                    }
                }

                assertTrue("Saved session did not request libraries", sectionsRequested.await(5, TimeUnit.SECONDS))
                assertPendingHome()
                releaseSections.countDown()

                assertTrue("Recent shelf was not requested", recentRequested.await(5, TimeUnit.SECONDS))
                assertPendingHome()
                releaseRecent.countDown()

                screen.waitUntil(10_000) {
                    screen.onAllNodesWithTag("tv-media-7-42").fetchSemanticsNodes().isNotEmpty()
                }
                screen.onNodeWithTag("tv-media-7-42").assertIsDisplayed().assertTextContains(title)
            } finally {
                releaseSections.countDown()
                releaseRecent.countDown()
                sessions.clear(address)
            }
        }
    }

    private fun assertPendingHome() {
        screen.onNodeWithTag("plezy-mobile-home").assertIsDisplayed()
        screen.onAllNodes(
            hasText("Plex 서버 주소") or hasText("Plex 서버 연결") or hasText("로그인", substring = true) or
                hasText("작품을 불러오는 중입니다") or hasTestTag("plex-restoring-session") or
                hasTestTag("home-recent-status-7") or hasTestTag("tv-media-7-42"),
            useUnmergedTree = true,
        ).assertCountEquals(0)
    }
}
