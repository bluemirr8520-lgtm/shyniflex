package io.mirr.shynigsy

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaDetails
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.ShyniClient
import io.mirr.shynigsy.data.SpoilerAccessRegistry
import java.io.IOException
import java.net.InetAddress
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real ViewModel and client scheduling, with isolated preferences and responses before DNS. */
@RunWith(AndroidJUnit4::class)
class SpoilerStatusRefreshFlowTest {
    @Test fun explicitMenuUpdatesDisabledPinWhileBothPublicCatalogSlotsAreBlocked() = withFixture { fixture ->
        fixture.stallPublicCatalog()
        assertTrue(fixture.publicArrived.await(5, TimeUnit.SECONDS))
        fixture.main { fixture.model.requestSpoilerUnlock() }
        fixture.await("Fresh capabilities must enable the already-open PIN prompt before public catalogs finish") {
            it.spoilerPromptOpen && it.spoilerAvailable && it.spoilerPinEnabled && it.spoilerError == null
        }
        assertEquals(1L, fixture.releasePublic.count)
        assertEquals(1, fixture.statusCalls.get())
        assertFalse(fixture.base.value.spoilerUnlocked)
        assertFalse(fixture.client.spoilerUnlocked)
        assertEquals(listOf(PUBLIC), fixture.base.value.libraries)
        assertFalse("Status must not submit a PIN or request private media",
            fixture.paths.any { it.startsWith("/spoiler/") && it != STATUS })
    }

    @Test fun foregroundRefreshCoalescesWhileBusyAndManualRefreshBypassesTheRecentCheck() = withFixture { fixture ->
        val response = fixture.holdStatus()
        val detail = MediaDetails(MediaItem(10, PUBLIC.id, "합성 상세", "movie"))
        fixture.main {
            fixture.base.value = fixture.base.value.copy(busy = true, detailStack = listOf(detail), spoilerPromptOpen = true)
            repeat(5) { fixture.model.syncIfDue() }
        }
        assertTrue(response.arrived.await(5, TimeUnit.SECONDS))
        fixture.main {
            repeat(5) { fixture.model.refreshSpoilerStatus(force = true) }
        }
        assertEquals("Foreground and explicit checks must share the pending HTTP request", 1, fixture.statusCalls.get())
        response.release.countDown()
        fixture.await("A busy detail/PIN screen must receive capability changes") { it.spoilerPinEnabled }
        fixture.main {
            assertTrue(fixture.base.value.busy)
            assertEquals(listOf(detail), fixture.base.value.detailStack)
            repeat(5) { fixture.model.syncIfDue() }
        }
        fixture.assertStable { assertEquals("The periodic interval must prevent request bursts", 1, fixture.statusCalls.get()) }
        fixture.reply.set(StatusReply(body = DISABLED))
        fixture.main {
            fixture.base.value = fixture.base.value.copy(busy = false, detailStack = emptyList(), spoilerPromptOpen = false)
            fixture.model.refresh()
        }
        fixture.await("A manual refresh must bypass the recent periodic status check") { !it.spoilerPinEnabled }
        assertEquals(2, fixture.statusCalls.get())
        assertFalse(fixture.base.value.spoilerUnlocked)
    }

    @Test fun delayedPreviousAccountSuccessOrUnauthorizedResponseCannotAlterTheNewAccount() {
        for (replaceClient in listOf(false, true)) for (status in listOf(200, 401)) withFixture { fixture ->
            val response = fixture.holdStatus(status)
            fixture.main { fixture.model.refreshSpoilerStatus(force = true) }
            assertTrue(response.arrived.await(5, TimeUnit.SECONDS))
            fixture.main { fixture.replaceAccount(replaceClient) }
            response.release.countDown()
            assertTrue(response.returned.await(5, TimeUnit.SECONDS))
            fixture.assertStable {
                assertTrue("A stale 401 must not sign out the replacement account", fixture.base.value.loggedIn)
                assertEquals("replacement", fixture.base.value.userName)
                assertFalse(fixture.base.value.spoilerAvailable)
                assertFalse(fixture.base.value.spoilerPinEnabled)
                assertFalse(fixture.base.value.spoilerUnlocked)
                assertEquals(listOf(PUBLIC), fixture.base.value.libraries)
            }
        }
    }

    @Test fun lockingWhileStatusIsPendingCannotRestoreTheGrantOrApplyItsStaleCapabilities() = withFixture { fixture ->
        runBlocking { fixture.client.unlockSpoiler("1234") }
        fixture.main {
            fixture.base.value = fixture.base.value.copy(spoilerUnlocked = true, spoilerAvailable = true,
                spoilerPinEnabled = true, libraries = listOf(PUBLIC, PRIVATE))
        }
        val response = fixture.holdStatus(body = """{"available":false,"pin_enabled":false,"unlocked":true}""")
        fixture.main { fixture.model.refreshSpoilerStatus(force = true) }
        assertTrue(response.arrived.await(5, TimeUnit.SECONDS))
        fixture.main { fixture.model.lockSpoiler() }
        response.release.countDown()
        assertTrue(response.returned.await(5, TimeUnit.SECONDS))
        fixture.assertStable {
            assertFalse(fixture.client.spoilerUnlocked)
            assertFalse(fixture.base.value.spoilerUnlocked)
            assertTrue("The old grant's capability response must be discarded", fixture.base.value.spoilerPinEnabled)
            assertTrue(fixture.base.value.spoilerAvailable)
            assertFalse(fixture.base.value.libraries.any { it.isSpoiler })
            assertFalse(fixture.base.value.spoilerPromptOpen)
        }
    }

    @Test fun currentAccountUnauthorizedStatusExpiresTheSession() = withFixture { fixture ->
        fixture.reply.set(StatusReply(code = 401, body = """{"detail":"synthetic expired account"}"""))
        fixture.main { fixture.model.refreshSpoilerStatus(force = true) }
        fixture.await("An authenticated current-account 401 must expire the session") { !it.loggedIn }
        assertFalse(fixture.base.value.spoilerUnlocked)
        assertFalse(fixture.base.value.spoilerPromptOpen)
        assertTrue(fixture.base.value.libraries.isEmpty())
        assertEquals(1, fixture.statusCalls.get())
    }

    @Test fun leavingForegroundCancelsPendingStatusAndCannotPublishItsLateResult() = withFixture { fixture ->
        val response = fixture.holdStatus()
        fixture.main { fixture.model.refreshSpoilerStatus(force = true) }
        assertTrue(response.arrived.await(5, TimeUnit.SECONDS))
        fixture.main { fixture.model.stopAutomaticSync() }
        response.release.countDown()
        assertTrue(response.returned.await(5, TimeUnit.SECONDS))
        fixture.assertStable {
            assertTrue(fixture.base.value.loggedIn)
            assertFalse(fixture.base.value.spoilerPinEnabled)
            assertFalse(fixture.base.value.spoilerUnlocked)
        }
        fixture.reply.set(StatusReply())
        fixture.main { fixture.model.refreshSpoilerStatus(force = true) }
        fixture.await("Returning to a fresh explicit check must remain possible") { it.spoilerPinEnabled }
        assertEquals(2, fixture.statusCalls.get())
    }

    private fun withFixture(block: (Fixture) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("Only an isolated QA application may execute synthetic account tests", context.packageName.endsWith(".spoilerqa"))
        SpoilerAccessRegistry.clearAll()
        try { Fixture().use(block) } finally { SpoilerAccessRegistry.clearAll() }
    }

    private class StatusReply(val code: Int = 200, val body: String = ENABLED, held: Boolean = false) {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(if (held) 1 else 0)
        val returned = CountDownLatch(1)
    }

    private class Fixture : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val app = FixtureApplication(ApplicationProvider.getApplicationContext<Application>())
        private val store = ViewModelStore()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val paths = CopyOnWriteArrayList<String>()
        val statusCalls = AtomicInteger()
        val publicArrived = CountDownLatch(2)
        val releasePublic = CountDownLatch(1)
        private val heldStatuses = CopyOnWriteArrayList<StatusReply>()
        val reply = AtomicReference(StatusReply())
        @Volatile private var blockPublic = false
        private val transport = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw IOException("Synthetic status tests forbid DNS")
        }).addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "spoiler-status.invalid")
            val path = request.url.encodedPath
            paths += path
            var code = 200
            val body = when (path) {
                STATUS -> {
                    statusCalls.incrementAndGet()
                    val current = reply.get()
                    current.arrived.countDown()
                    check(current.release.await(8, TimeUnit.SECONDS))
                    code = current.code
                    current.returned.countDown()
                    current.body
                }
                "/libraries", "/continue-watching" -> {
                    if (blockPublic) {
                        publicArrived.countDown()
                        check(releasePublic.await(8, TimeUnit.SECONDS))
                    }
                    if (path == "/libraries") "[]" else """{"items":[]}"""
                }
                "/spoiler/client/unlock" -> """{"token":"spc_synthetic-status-grant","expires_in":1800}"""
                "/spoiler/client/lock", "/auth/logout" -> """{"ok":true}"""
                "/playback/progress" -> """{"items":[]}"""
                else -> throw IOException("Unexpected synthetic status route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("synthetic")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        var client = ShyniClient(SERVER, "synthetic-account", transport, "synthetic-status-device")
            private set
        lateinit var model: AppViewModel
        lateinit var base: MutableStateFlow<AppState>

        init {
            main {
                model = ViewModelProvider(store, object : ViewModelProvider.Factory {
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = modelClass.cast(AppViewModel(app))!!
                })[AppViewModel::class.java]
                @Suppress("UNCHECKED_CAST")
                val state = AppViewModel::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
                    .get(model) as MutableStateFlow<AppState>
                base = state
            }
            await("Synthetic session restoration must finish before installing the fixture") { !it.restoringSession }
            main {
                setClient(client)
                base.value = initialAccount("synthetic")
            }
        }

        private fun initialAccount(name: String) = AppState(loggedIn = true, server = SERVER, userName = name,
            libraries = listOf(PUBLIC), spoilerAvailable = false, spoilerPinEnabled = false)

        private fun setClient(value: ShyniClient) {
            AppViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(model, value)
        }

        fun replaceAccount(replaceClient: Boolean) {
            if (replaceClient) {
                client = ShyniClient(SERVER, "replacement-account", transport, "synthetic-status-device")
                setClient(client)
            } else client.token = "replacement-account"
            base.value = initialAccount("replacement")
        }

        fun holdStatus(code: Int = 200, body: String = ENABLED) = StatusReply(code, body, held = true).also {
            heldStatuses += it
            reply.set(it)
        }

        fun stallPublicCatalog() {
            blockPublic = true
            scope.launch { runCatching { client.libraries() } }
            scope.launch { runCatching { client.continueWatching() } }
        }

        fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

        fun await(message: String, condition: (AppState) -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (condition(base.value)) return
                Thread.sleep(10)
            }
            fail("$message (status requests=${statusCalls.get()}, paths=${paths.toList()})")
        }

        fun assertStable(assertion: () -> Unit) {
            val deadline = SystemClock.elapsedRealtime() + 350
            do { main(assertion); Thread.sleep(20) } while (SystemClock.elapsedRealtime() < deadline)
        }

        override fun close() {
            releasePublic.countDown()
            heldStatuses.forEach { it.release.countDown() }
            scope.cancel()
            main { store.clear() }
            transport.dispatcher.executorService.shutdownNow()
            transport.connectionPool.evictAll()
            app.clearFixturePreferences()
        }
    }

    private class FixtureApplication(private val parent: Context) : Application() {
        private val prefix = "spoiler_status_flow_${UUID.randomUUID()}_"
        private val names = Collections.synchronizedSet(mutableSetOf<String>())
        init {
            attachBaseContext(object : ContextWrapper(parent) {
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    val isolated = prefix + name
                    names += isolated
                    return parent.getSharedPreferences(isolated, mode)
                }
            })
        }
        fun clearFixturePreferences() {
            synchronized(names) { names.toList() }.forEach { parent.deleteSharedPreferences(it) }
        }
    }

    private companion object {
        const val SERVER = "https://spoiler-status.invalid"
        const val STATUS = "/spoiler/client/status"
        const val ENABLED = """{"available":true,"pin_enabled":true,"unlocked":true}"""
        const val DISABLED = """{"available":false,"pin_enabled":false,"unlocked":false}"""
        val PUBLIC = Library(1, "합성 공개", "movie")
        val PRIVATE = Library(9, "합성 비공개", "movie", isSpoiler = true)
    }
}
