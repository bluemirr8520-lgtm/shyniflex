package io.mirr.shynigsy

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.*
import java.io.IOException
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Index navigation uses an isolated account and returns every response before DNS/network. */
@RunWith(AndroidJUnit4::class)
class LibraryTitleIndexFlowTest {
    @Test fun automaticRailStaysVisibleWhilePagingJumpingAndChangingSort() = runBlocking {
        Fixture().use { fixture ->
            fixture.await { !it.restoringSession }
            fixture.main {
                fixture.state.value = AppState(loggedIn = true, server = "https://example.invalid",
                    libraries = listOf(fixture.library))
                fixture.model.selectLibrary(fixture.library)
            }
            fixture.await { !it.busy && it.libraryIndex?.loading == false && it.libraryIndex?.entries?.isNotEmpty() == true }
            val entries = fixture.state.value.libraryIndex!!.entries
            assertEquals(1, fixture.catalogCalls.get())
            fixture.main {
                fixture.model.ensureLibraryIndex()
                fixture.model.loadMore()
            }
            fixture.await { !it.busy && it.items.size == 120 }
            assertEquals(1, fixture.catalogCalls.get())
            assertEquals(entries, fixture.state.value.libraryIndex!!.entries)
            fixture.main {
                fixture.model.jumpLibraryIndex(entries.single { it.key == "B" })
            }
            fixture.await { !it.busy && it.libraryStartOffset == 90 && it.items.size == 60 }
            fixture.main {
                assertEquals(91, fixture.state.value.items.first().id)
                assertEquals(LibrarySort.TITLE_ASC, fixture.state.value.librarySort)
                assertEquals(entries, fixture.state.value.libraryIndex!!.entries)
                fixture.model.loadMore()
            }
            fixture.await { !it.busy && it.items.size == 110 }
            fixture.main {
                val state = fixture.state.value
                assertEquals(91, state.items.first().id)
                assertEquals(200, state.items.last().id)
                assertEquals(200, state.total)
                val calls = fixture.calls.get()
                fixture.model.loadMore()
                assertEquals(calls, fixture.calls.get())
                fixture.model.setLibraryOptions(LibrarySort.RECENT)
                assertEquals(entries, fixture.state.value.libraryIndex!!.entries)
            }
            fixture.await { !it.busy && it.librarySort == LibrarySort.RECENT && it.items.size == 60 && it.libraryIndex?.loading == false }
            assertEquals(0, fixture.state.value.libraryStartOffset)
            assertEquals(entries, fixture.state.value.libraryIndex!!.entries)
            fixture.main { fixture.model.selectLibrary(fixture.library.copy(id = 8)) }
            fixture.await { !it.busy && it.library?.id == 8 && it.items.size == 60 }
            assertEquals(0, fixture.state.value.libraryStartOffset)
            assertEquals(1, fixture.state.value.items.first().id)
            assertEquals(LibrarySort.TITLE_ASC, fixture.state.value.librarySort)
        }
    }

    @Test fun aLateIndexResponseCannotReplaceAnotherLibrarysRail() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture(started, release, library8OnlyZ = true).use { fixture ->
            fixture.await { !it.restoringSession }
            fixture.main {
                fixture.state.value = AppState(loggedIn = true, server = "https://example.invalid", library = fixture.library)
                fixture.model.ensureLibraryIndex()
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            fixture.main { fixture.model.selectLibrary(fixture.library.copy(id = 8)) }
            release.countDown()
            fixture.await { !it.busy && it.library?.id == 8 && it.items.size == 60 && it.libraryIndex?.loading == false }
            assertEquals(listOf("Z"), fixture.state.value.libraryIndex!!.entries.map { it.key })
            assertEquals(0, fixture.state.value.libraryStartOffset)
            assertTrue(fixture.state.value.items.all { it.libraryId == 8 })
        }
    }

    @Test fun backgroundCatalogRefreshKeepsTheWholeWindowAndManualRefreshReturnsToTheStart() = runBlocking {
        Fixture().use { fixture ->
            fixture.await { !it.restoringSession }
            val history = CopyOnWriteArrayList<AppState>()
            val observers = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                fixture.main {
                    fixture.state.value = AppState(loggedIn = true, server = "https://example.invalid", library = fixture.library,
                        items = (91..200).map { MediaItem(it, 7, "이전 제목 $it", "movie") }, total = 200,
                        libraryStartOffset = 90, libraryIndexJumpRevision = 12, libraryBrowseRevision = 7)
                    observers.launch { fixture.state.collect { history += it } }
                    fixture.catalogSuffix.set(" 새 목록")
                    fixture.refreshCatalogInBackground()
                }
                fixture.await { it.items.size == 110 && it.items.all { row -> row.title.endsWith("새 목록") } }
                fixture.main {
                    observers.cancel()
                    assertTrue(history.isNotEmpty())
                    assertTrue(history.all { it.libraryStartOffset == 90 && it.items.size == 110 })
                    assertTrue(history.all { it.libraryIndexJumpRevision == 12L && it.libraryBrowseRevision == 7L })
                    fixture.model.refresh()
                }
                fixture.await { !it.busy && it.libraryStartOffset == 0 && it.items.size == 60 }
                assertEquals(1, fixture.state.value.items.first().id)
                assertEquals(13L, fixture.state.value.libraryIndexJumpRevision)
                assertEquals(8L, fixture.state.value.libraryBrowseRevision)
            } finally { fixture.main { observers.cancel() } }
        }
    }

    @Test fun failedRailRefreshKeepsExistingLettersAndCanBeRetried() = runBlocking {
        Fixture().use { fixture ->
            fixture.await { !it.restoringSession }
            fixture.main {
                fixture.state.value = AppState(loggedIn = true, server = "https://example.invalid")
                fixture.model.selectLibrary(fixture.library)
            }
            fixture.await { !it.busy && it.libraryIndex?.loading == false }
            val entries = fixture.state.value.libraryIndex!!.entries
            val original = fixture.state.value.items
            fixture.catalogFailure.set(1)
            fixture.main {
                fixture.model.retryLibraryIndex()
                assertEquals(entries, fixture.state.value.libraryIndex!!.entries)
                assertTrue(fixture.state.value.libraryIndex!!.loading)
            }
            fixture.await { it.libraryIndex?.error != null }
            assertEquals(entries, fixture.state.value.libraryIndex!!.entries)
            assertEquals(original, fixture.state.value.items)
            fixture.main { fixture.model.retryLibraryIndex() }
            fixture.await { it.libraryIndex?.loading == false && it.libraryIndex?.error == null }
            assertEquals(entries, fixture.state.value.libraryIndex!!.entries)
            assertEquals(3, fixture.catalogCalls.get())
        }
    }

    @Test fun aFailedLetterJumpKeepsTheRailAvailableForAnotherAttempt() = runBlocking {
        Fixture().use { fixture ->
            fixture.await { !it.restoringSession }
            fixture.main {
                fixture.state.value = AppState(loggedIn = true, server = "https://example.invalid")
                fixture.model.selectLibrary(fixture.library)
            }
            fixture.await { !it.busy && it.libraryIndex?.loading == false }
            val entries = fixture.state.value.libraryIndex!!.entries
            val target = entries.single { it.key == "B" }
            fixture.progressFailure.set(1)
            fixture.main { fixture.model.jumpLibraryIndex(target) }
            fixture.await { !it.busy && it.error != null }
            assertEquals(entries, fixture.state.value.libraryIndex!!.entries)
            fixture.main { fixture.model.jumpLibraryIndex(target) }
            fixture.await { !it.busy && it.error == null && it.items.size == 60 }
            assertEquals(90, fixture.state.value.libraryStartOffset)
            assertEquals(91, fixture.state.value.items.first().id)
            assertEquals(entries, fixture.state.value.libraryIndex!!.entries)
            assertEquals(1, fixture.catalogCalls.get())
        }
    }

    @Test fun aResidentRailDoesNotBlockPeriodicWatchSynchronization() = runBlocking {
        Fixture().use { fixture ->
            fixture.await { !it.restoringSession }
            fixture.main {
                fixture.state.value = AppState(loggedIn = true, server = "https://example.invalid",
                    libraries = listOf(fixture.library))
                fixture.model.selectLibrary(fixture.library)
            }
            fixture.await { !it.busy && it.libraryIndex?.loading == false }
            val entries = fixture.state.value.libraryIndex!!.entries
            fixture.main { fixture.model.syncIfDue() }
            withTimeout(10_000L) { while (fixture.continueCalls.get() == 0) delay(10) }
            assertEquals(entries, fixture.state.value.libraryIndex!!.entries)
            assertEquals(1, fixture.catalogCalls.get())
        }
    }

    private class Fixture(private val started: CountDownLatch? = null,
        private val release: CountDownLatch? = null, private val library8OnlyZ: Boolean = false) : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val application = FixtureApplication(ApplicationProvider.getApplicationContext<Application>())
        private val store = ViewModelStore()
        val library = Library(7, "영화", "movie")
        val calls = AtomicInteger()
        val catalogCalls = AtomicInteger()
        val continueCalls = AtomicInteger()
        val catalogFailure = AtomicInteger()
        val progressFailure = AtomicInteger()
        val catalogSuffix = AtomicReference("")
        private val transport = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw IOException("Fixture must never use DNS")
        }).addInterceptor { chain ->
            val request = chain.request()
            calls.incrementAndGet()
            var status = 200
            val body = when (request.url.encodedPath) {
                "/libraries/7/movies", "/libraries/8/movies" -> {
                    catalogCalls.incrementAndGet()
                    if (request.url.encodedPath == "/libraries/7/movies" && started != null) {
                        started.countDown()
                        check(release!!.await(5, TimeUnit.SECONDS))
                    }
                    if (catalogFailure.compareAndSet(1, 0)) {
                        status = 503
                        "{}"
                    } else JSONArray().also { rows -> repeat(200) { index ->
                        val title = if (library8OnlyZ && request.url.encodedPath == "/libraries/8/movies") "Z"
                            else if (index < 90) "A" else if (index < 160) "B" else "가"
                        rows.put(JSONObject().put("id", index + 1).put("title", "$title ${index + 1}${catalogSuffix.get()}"))
                    } }.toString()
                }
                "/playback/progress" -> {
                    if (progressFailure.compareAndSet(1, 0)) status = 503
                    "{}"
                }
                "/libraries" -> "[]"
                "/continue-watching" -> {
                    continueCalls.incrementAndGet()
                    """{"items":[]}"""
                }
                else -> throw IOException("Unexpected fixture route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        private val client = ShyniClient("https://example.invalid", "fixture-token", transport, "index-fixture")
        lateinit var model: AppViewModel
        lateinit var state: MutableStateFlow<AppState>

        init {
            main {
                model = ViewModelProvider(store, object : ViewModelProvider.Factory {
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = modelClass.cast(AppViewModel(application))!!
                })[AppViewModel::class.java]
                AppViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(model, client)
                @Suppress("UNCHECKED_CAST")
                val mutable = AppViewModel::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
                    .get(model) as MutableStateFlow<AppState>
                state = mutable
            }
        }

        fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
        fun refreshCatalogInBackground() {
            AppViewModel::class.java.getDeclaredMethod("refreshCurrent", kotlin.jvm.functions.Function1::class.java,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                .invoke(model, { state: AppState -> state }, false, false, true, true)
        }
        suspend fun await(predicate: (AppState) -> Boolean) {
            withTimeout(10_000L) { while (!predicate(state.value)) delay(10) }
        }
        override fun close() {
            release?.countDown()
            main { store.clear(); application.clearFixturePreferences() }
            transport.dispatcher.executorService.shutdownNow()
            transport.connectionPool.evictAll()
        }
    }

    private class FixtureApplication(private val parent: Context) : Application() {
        private val prefix = "library_index_flow_${UUID.randomUUID()}_"
        private val names = linkedSetOf<String>()
        init {
            attachBaseContext(object : ContextWrapper(parent) {
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    val isolated = prefix + name
                    names += isolated
                    return parent.getSharedPreferences(isolated, mode)
                }
            })
        }
        fun clearFixturePreferences() { names.forEach { parent.deleteSharedPreferences(it) } }
    }
}
