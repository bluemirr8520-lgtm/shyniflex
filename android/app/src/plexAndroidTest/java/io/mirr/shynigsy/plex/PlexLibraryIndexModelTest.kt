package io.mirr.shynigsy.plex

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.LibrarySort
import io.mirr.shynigsy.data.LibraryWatchFilter
import io.mirr.shynigsy.data.SessionStore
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

@RunWith(AndroidJUnit4::class)
class PlexLibraryIndexModelTest {
    @get:Rule val screen = createEmptyComposeRule()

    @Test fun permanentIndexLoadsOncePerScopeAndDoesNotBlockPagingJumpOrBack() {
        val store = SessionStore(InstrumentationRegistry.getInstrumentation().targetContext)
        assumeTrue("Use the separate clean fixture installation", store.loadLast() == null)
        val indexRequests = AtomicInteger()
        val holdIndex = AtomicBoolean(false)
        val releaseIndex = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    val container = when (url.encodedPath) {
                        "/library/sections" -> JSONObject().put("Directory", JSONArray().put(JSONObject()
                            .put("key", "1").put("type", "movie").put("title", "Fixture")))
                        "/hubs/continueWatching" -> JSONObject().put("Metadata", JSONArray())
                        "/library/sections/1/firstCharacter" -> {
                            indexRequests.incrementAndGet()
                            if (holdIndex.get()) releaseIndex.await(10, TimeUnit.SECONDS)
                            JSONObject().put("size", 2).put("Directory", JSONArray()
                                .put(JSONObject().put("title", "A").put("size", 80))
                                .put(JSONObject().put("title", "B").put("size", 40)))
                        }
                        "/library/sections/1/all" -> {
                            val offset = url.queryParameter("X-Plex-Container-Start")?.toIntOrNull() ?: 0
                            val limit = url.queryParameter("X-Plex-Container-Size")?.toIntOrNull() ?: 60
                            val end = minOf(offset + limit, 120)
                            val rows = (offset until end).map { position -> JSONObject()
                                .put("ratingKey", (position + 1).toString()).put("librarySectionID", "1")
                                .put("type", "movie").put("title", "${if (position < 80) "A" else "B"} $position") }
                            JSONObject().put("Metadata", JSONArray(rows)).put("size", rows.size)
                                .put("offset", offset).put("totalSize", 120)
                        }
                        else -> JSONObject()
                    }
                    return MockResponse().setBody(JSONObject().put("MediaContainer", container).toString())
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val address = server.url("/").toString().trimEnd('/')
            try {
                ActivityScenario.launch(PlexMainActivity::class.java).use { scenario ->
                    fun waitFor(predicate: (PlexBrowseModel) -> Boolean) = screen.waitUntil(10_000) {
                        var ready = false
                        scenario.onActivity { ready = predicate(ViewModelProvider(it)[PlexBrowseModel::class.java]) }
                        ready
                    }
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java].connect(address, "test-token") }
                    waitFor { it.page is PlexPage.Home && !it.busy && it.libraries.size == 1 }
                    scenario.onActivity {
                        val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                        model.openLibrary(model.libraries.single())
                    }
                    waitFor { !it.busy && (it.page as? PlexPage.Shelf)?.nextOffset == 60 && it.libraryIndex?.entries?.size == 2 }
                    assertEquals(1, indexRequests.get())
                    scenario.onActivity {
                        val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                        val index = model.libraryIndex
                        model.loadMore()
                        assertSame("Loading another page keeps the rail", index, model.libraryIndex)
                    }
                    waitFor { !it.busy && (it.page as? PlexPage.Shelf)?.nextOffset == 120 }
                    assertEquals(1, indexRequests.get())
                    scenario.onActivity {
                        val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                        val index = model.libraryIndex
                        model.jumpLibraryIndex(index!!.entries.single { row -> row.key == "B" })
                        assertSame("Jumping keeps the rail", index, model.libraryIndex)
                    }
                    waitFor { !it.busy && (it.page as? PlexPage.Shelf)?.let { shelf -> shelf.startOffset == 80 && shelf.items.isNotEmpty() } == true }
                    assertEquals(1, indexRequests.get())
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java].setLibraryOptions(sort = LibrarySort.RECENT) }
                    waitFor { !it.busy && (it.page as? PlexPage.Shelf)?.sort == LibrarySort.RECENT }
                    assertEquals(1, indexRequests.get())
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java].setLibraryOptions(watchFilter = LibraryWatchFilter.UNWATCHED) }
                    waitFor { !it.busy && indexRequests.get() == 2 && it.libraryIndex?.loading == false }
                    holdIndex.set(true)
                    scenario.onActivity {
                        val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                        val letters = model.libraryIndex!!.entries
                        model.retryLibraryIndex()
                        assertEquals("Refreshing preserves available letters", letters, model.libraryIndex!!.entries)
                        assertFalse("Refreshing leaves focused letters enabled", model.libraryIndex!!.loading)
                        assertFalse(model.busy)
                    }
                    waitFor { indexRequests.get() == 3 }
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java].loadMore() }
                    waitFor { !it.busy && (it.page as? PlexPage.Shelf)?.nextOffset == 120 }
                    assertEquals("A pending rail refresh does not refetch on append", 3, indexRequests.get())
                    scenario.onActivity {
                        val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                        model.back()
                        assertTrue("Back navigates instead of dismissing a permanent rail", model.page is PlexPage.Home)
                        assertNull(model.libraryIndex)
                    }
                    releaseIndex.countDown()
                    screen.waitForIdle()
                    scenario.onActivity {
                        val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                        assertNull("An index response after leaving the library stays discarded", model.libraryIndex)
                        model.disconnect()
                    }
                    waitFor { it.page == PlexPage.Login && !it.busy }
                }
            } finally { releaseIndex.countDown(); store.clear(address) }
        }
    }
}
