package io.mirr.shynigsy

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.HomeSnapshotStore
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MultipartResumeStore
import io.mirr.shynigsy.data.ShyniClient
import io.mirr.shynigsy.data.SpoilerAccessRegistry
import io.mirr.shynigsy.data.homeSnapshotScope
import io.mirr.shynigsy.data.multipartProgressRevision
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Fixture traffic is intercepted in-process; no account or actual server is contacted. */
@RunWith(AndroidJUnit4::class)
class MultipartHomeHydrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun publicLocalCardHydratesWithoutEnteringPersistedHomeSnapshot() = withFixture { fixture ->
        fixture.saveLocal(privateItem = false)
        fixture.start(privateItem = false)
        waitUntil("The verified local card must be published") {
            fixture.model.state.value.continueItems.any { it.id == ITEM && it.localResumeOnly }
        }
        val card = fixture.model.state.value.continueItems.single { it.id == ITEM }
        assertEquals(FIRST, card.playbackPartId)
        assertEquals(3_000L, card.resumeMs)
        assertEquals("이 기기에서 이어보기", card.displaySubtitle)
        assertTrue("The server-owned backing state must not contain a local card", fixture.base.value.continueItems.isEmpty())
        fixture.saveSnapshot()
        val snapshotScope = requireNotNull(homeSnapshotScope(SERVER, TOKEN))
        waitUntil("The server-only Home snapshot must be persisted") {
            HomeSnapshotStore(fixture.app).read(snapshotScope) != null
        }
        val snapshot = requireNotNull(HomeSnapshotStore(fixture.app).read(snapshotScope))
        assertTrue("Local cards must not be written into the Home snapshot", snapshot.continueItems.none { it.localResumeOnly || it.id == ITEM })
        assertEquals(3, fixture.requests.count { it == "/playback/progress" || it == "/libraries/$VIEW/movies/$ITEM" })
    }

    @Test fun accountChangeDuringHydrationCannotPublishAnOldCard() = withFixture { fixture ->
        fixture.saveLocal(privateItem = false)
        fixture.blockMovieDetail = true
        fixture.start(privateItem = false)
        assertTrue("The synthetic detail request must start", fixture.detailStarted.await(8, TimeUnit.SECONDS))
        fixture.main {
            fixture.client.token = OTHER_TOKEN
            fixture.base.value = fixture.base.value.copy(userName = "other synthetic account")
        }
        fixture.releaseDetail.countDown()
        fixture.awaitHydration()
        assertTrue("Old-account local cards must not appear after token change",
            fixture.model.state.value.continueItems.none { it.id == ITEM })
    }

    @Test fun privateGrantRevokedDuringHydrationCannotPublishThePrivateTitle() = withFixture { fixture ->
        runBlocking { fixture.client.unlockSpoiler("1234") }
        instrumentation.waitForIdleSync()
        fixture.saveLocal(privateItem = true)
        fixture.blockMovieDetail = true
        fixture.start(privateItem = true)
        assertTrue("The synthetic private detail request must start", fixture.detailStarted.await(8, TimeUnit.SECONDS))
        fixture.main {
            fixture.client.clearSpoilerGrant()
            fixture.base.value = fixture.base.value.copy(spoilerUnlocked = false)
        }
        fixture.releaseDetail.countDown()
        fixture.awaitHydration()
        assertTrue("A revoked private title must never reach the visible Home state",
            fixture.model.state.value.continueItems.none { it.id == ITEM || it.title == TITLE })
    }

    private fun withFixture(block: (Fixture) -> Unit) {
        // Guard before accessing preferences, keystore, files, or requests.
        assumeTrue("Only the isolated synthetic QA package may run Home tests", context.packageName.endsWith(".spoilerqa"))
        SpoilerAccessRegistry.clearAll()
        try {
            Fixture(context).use { fixture ->
                try { block(fixture) } finally { fixture.releaseDetail.countDown() }
            }
        } finally { SpoilerAccessRegistry.clearAll() }
    }

    private fun waitUntil(message: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            Thread.sleep(40)
        }
        assertTrue(message, condition())
    }

    private class Fixture(parent: Context) : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = FixtureApplication(parent)
        val detailStarted = CountDownLatch(1)
        val releaseDetail = CountDownLatch(1)
        @Volatile var blockMovieDetail = false
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        private val transport = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw IOException("Fixture DNS is forbidden")
        }).addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "synthetic.invalid")
            val path = request.url.encodedPath
            requests += path
            val body = when (path) {
                "/spoiler/client/unlock" -> """{"token":"spc_synthetic-private-grant","expires_in":1800}"""
                "/playback/progress" -> """{"items":[]}"""
                "/libraries/$VIEW/movies/$ITEM" -> {
                    detailStarted.countDown()
                    if (blockMovieDetail && !releaseDetail.await(8, TimeUnit.SECONDS)) throw IOException("Synthetic detail timeout")
                    """{"id":$ITEM,"title":"$TITLE","library_view_id":$VIEW,"view_item_id":$VIEW_ITEM,
                        "parts":[{"part_id":$FIRST,"part_index":1},{"part_id":$SECOND,"part_index":2}]}"""
                }
                else -> throw IOException("Unexpected synthetic request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = ShyniClient(SERVER, TOKEN, transport, "synthetic-device")
        private val modelStore = ViewModelStore()
        lateinit var model: AppViewModel
        lateinit var base: MutableStateFlow<AppState>

        init {
            main {
                model = ViewModelProvider(modelStore, object : ViewModelProvider.Factory {
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = modelClass.cast(AppViewModel(app))!!
                })[AppViewModel::class.java]
                AppViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(model, client)
                @Suppress("UNCHECKED_CAST")
                val state = AppViewModel::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
                    .get(model) as MutableStateFlow<AppState>
                base = state
            }
        }

        fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

        fun saveLocal(privateItem: Boolean) {
            val revision = requireNotNull(multipartProgressRevision(JSONObject("""{"items":[]}"""), ITEM))
            assertTrue(MultipartResumeStore(app).save(SERVER, TOKEN, VIEW, VIEW_ITEM, ITEM, privateItem,
                privateGranted = privateItem, partId = FIRST, positionMs = 3_000, durationMs = 6_000,
                serverRevision = revision, ownerSessionId = "synthetic-owner"))
        }

        fun start(privateItem: Boolean) {
            main {
                val library = Library(VIEW, "Synthetic", "movie", isSpoiler = privateItem)
                base.value = AppState(loggedIn = true, server = SERVER, userName = "synthetic", libraries = listOf(library),
                    spoilerUnlocked = privateItem)
                val method = AppViewModel::class.java.getDeclaredMethod("scheduleMultipartResumeHome", ShyniClient::class.java,
                    Int::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!, List::class.java, Set::class.java)
                method.isAccessible = true
                method.invoke(model, client, 0, SpoilerAccessRegistry.changes.value, listOf(library), emptySet<Int>())
            }
        }

        fun saveSnapshot() = main {
            AppViewModel::class.java.getDeclaredMethod("activateHomeSnapshot", ShyniClient::class.java)
                .apply { isAccessible = true }.invoke(model, client)
            AppViewModel::class.java.getDeclaredMethod("saveHomeSnapshot").apply { isAccessible = true }.invoke(model)
        }

        fun awaitHydration() {
            val job = AppViewModel::class.java.getDeclaredField("multipartResumeHomeJob")
                .apply { isAccessible = true }.get(model) as? Job
            if (job != null) runBlocking { withTimeout(10_000) { job.join() } }
            instrumentation.waitForIdleSync()
        }

        override fun close() {
            releaseDetail.countDown()
            main { modelStore.clear() }
            transport.dispatcher.executorService.shutdownNow()
            transport.connectionPool.evictAll()
            app.clearFixtureStorage()
        }
    }

    private class FixtureApplication(private val parent: Context) : Application() {
        private val prefix = "multipart_home_${UUID.randomUUID()}_"
        private val preferences = linkedSetOf<String>()
        private val privateDir = File(parent.cacheDir, "multipart-home-${UUID.randomUUID()}").apply { mkdirs() }
        init {
            attachBaseContext(object : ContextWrapper(parent) {
                override fun getApplicationContext(): Context = this@FixtureApplication
                override fun getNoBackupFilesDir(): File = privateDir
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    val isolated = prefix + name
                    preferences += isolated
                    return parent.getSharedPreferences(isolated, mode)
                }
            })
        }
        override fun getApplicationContext(): Context = this
        fun clearFixtureStorage() {
            preferences.forEach { parent.deleteSharedPreferences(it) }
            privateDir.listFiles()?.forEach { it.delete() }
            privateDir.delete()
        }
    }

    private companion object {
        const val SERVER = "https://synthetic.invalid"
        const val TOKEN = "synthetic-account"
        const val OTHER_TOKEN = "other-synthetic-account"
        const val TITLE = "Synthetic local movie"
        const val VIEW = 9
        const val VIEW_ITEM = 601
        const val ITEM = 23
        const val FIRST = 90
        const val SECOND = 91
    }
}
