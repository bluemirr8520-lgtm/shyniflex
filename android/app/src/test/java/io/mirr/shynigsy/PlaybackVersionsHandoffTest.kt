package io.mirr.shynigsy

import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaVersion
import io.mirr.shynigsy.data.ShyniClient
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class PlaybackVersionsHandoffTest {
    @Test fun playbackTakesDelayedHttpLookupWithoutCancellingOrRepeatingIt() = runBlocking {
        Fixture().use { f ->
            withTimeout(10_000) {
                val pending = f.start()
                val detail = async { f.handoff.awaitDetail(pending) }
                assertTrue(f.arrived.await(3, TimeUnit.SECONDS))
                val playback = requireNotNull(f.handoff.take(f.owner()))
                detail.cancelAndJoin()
                assertFalse("The previous screen no longer owns the HTTP call", pending.result.isCancelled)
                assertNull("Ownership can transfer only once", f.handoff.take(f.owner()))
                f.release.countDown()
                val owner = Job()
                playback.cancelWhenFinished(owner)
                assertEquals(90, playback.await().single().partId)
                owner.complete()
                assertEquals(1, f.server.requestCount)
                assertEquals(1L, f.cancelled.count)
            }
        }
    }

    @Test fun leavingDetailWithoutPlaybackCancelsTheRealHttpCall() = runBlocking {
        Fixture().use { f ->
            val pending = f.start()
            val detail = async { f.handoff.awaitDetail(pending) }
            assertTrue(f.arrived.await(3, TimeUnit.SECONDS))
            // Ensure the awaiting coroutine has entered its finally-protected body.
            kotlinx.coroutines.yield()
            detail.cancelAndJoin()
            assertTrue(pending.result.isCancelled)
            assertTrue(f.cancelled.await(3, TimeUnit.SECONDS))
            assertNull(f.handoff.take(f.owner()))
        }
    }

    @Test fun leavingPlaybackCancelsTheTransferredHttpCallEvenBeforeAwaitStarts() = runBlocking {
        Fixture().use { f ->
            val pending = f.start()
            assertTrue(f.arrived.await(3, TimeUnit.SECONDS))
            val playback = requireNotNull(f.handoff.take(f.owner()))
            val alreadyCancelled = Job().apply { cancel() }
            playback.cancelWhenFinished(alreadyCancelled)
            assertTrue(pending.result.isCancelled)
            assertTrue(f.cancelled.await(3, TimeUnit.SECONDS))
        }
    }

    @Test fun accountServerClientViewItemAndPrivateGrantNeverSharePendingRows() = runBlocking {
        Fixture().use { f ->
            val pending = f.start()
            assertTrue(f.arrived.await(3, TimeUnit.SECONDS))
            val original = f.owner()
            f.client.token = "other-fixture-account"
            assertNull(f.handoff.take(f.owner()))
            f.client.token = "fixture-account"
            val otherClient = ShyniClient(f.server.url("/").toString(), "fixture-account")
            val otherServer = ShyniClient("https://other.example.invalid", "fixture-account")
            for (owner in listOf(
                PlaybackVersionsOwner.capture(otherClient, f.item, 1),
                PlaybackVersionsOwner.capture(otherServer, f.item, 1),
                f.owner(f.item.copy(id = 25)), f.owner(f.item.copy(libraryId = 10)),
                f.owner(f.item.copy(viewItemId = 602)), f.owner(f.item.copy(type = "episode")),
                f.owner(f.item.copy(isSpoiler = true)), f.owner(f.item.copy(navigationPartId = 91)),
                f.owner(f.item.copy(playbackPartId = 91)), f.owner(grant = 2),
            )) assertNull(f.handoff.take(owner))
            assertSame(pending, f.handoff.take(original))
            pending.cancel()
            assertTrue(f.cancelled.await(3, TimeUnit.SECONDS))
        }
    }

    @Test fun replacingTheDetailCancelsItsOldRequestAndDoesNotClearTheReplacement() = runBlocking {
        Fixture().use { f ->
            val old = f.start()
            val oldDetail = async { f.handoff.awaitDetail(old) }
            assertTrue(f.arrived.await(3, TimeUnit.SECONDS))
            kotlinx.coroutines.yield()
            val nextKey = f.owner(f.item.copy(id = 25))
            val next = f.handoff.start(nextKey) { listOf(MediaVersion(91, "새 합성 파일")) }
            oldDetail.cancelAndJoin()
            assertTrue(old.result.isCancelled)
            assertTrue(f.cancelled.await(3, TimeUnit.SECONDS))
            assertSame(next, f.handoff.take(nextKey))
            assertEquals(91, next.await().single().partId)
        }
    }

    @Test fun completedRowsAndFailedRequestsAreNotRetainedAsAHandoffCache() = runBlocking {
        Fixture().use { f ->
            f.release.countDown()
            assertEquals(90, f.handoff.awaitDetail(f.start()).single().partId)
            assertNull(f.handoff.take(f.owner()))
            val failed = f.handoff.start(f.owner()) { throw IOException("Synthetic unavailable response") }
            assertTrue(runCatching { f.handoff.awaitDetail(failed) }.exceptionOrNull() is IOException)
            assertNull(f.handoff.take(f.owner()))
            assertEquals(90, f.handoff.awaitDetail(f.start()).single().partId)
            assertEquals(2, f.server.requestCount)
        }
    }

    @Test fun viewModelScopeCancellationCancelsEvenAnUnawaitedRead() = runBlocking {
        Fixture().use { f ->
            val pending = f.start()
            assertTrue(f.arrived.await(3, TimeUnit.SECONDS))
            f.scope.cancel()
            assertTrue(f.cancelled.await(3, TimeUnit.SECONDS))
            assertTrue(pending.result.isCancelled)
            assertNull(f.handoff.take(f.owner()))
        }
    }

    @Test fun continuePlayTakesDelayedVersionsBeforeHttpCompletesAndIssuesOnlyOneRead() = runBlocking {
        Fixture().use { f ->
            val prefetch = ContinueVersionsPrefetch(this, debounceMs = 0)
            val owner = f.owner()
            prefetch.select(owner, { true }, { true }) { f.client.versions(f.item, "fixture-account") }
            withTimeout(3_000) { while (f.arrived.count > 0) delay(5) }
            prefetch.select(owner, { true }, { true }) { error("Duplicate focus must not restart the read") }
            val work = requireNotNull(prefetch.take(owner))
            assertFalse(work.result.isCompleted)
            prefetch.clear()
            assertNull(prefetch.take(owner))
            f.release.countDown()
            assertEquals(90, work.await().single().partId)
            assertEquals(1, f.server.requestCount)
            assertEquals("/playback/versions", f.server.takeRequest().path)
        }
    }

    @Test fun continueReadyResultIsSingleUseAndExpiresEvenIfTimerHasNotRun() = runBlocking {
        Fixture().use { f ->
            var now = 0L
            val prefetch = ContinueVersionsPrefetch(this, debounceMs = 0, lifetimeMs = 8_000) { now }
            val owner = f.owner()
            var calls = 0
            suspend fun focus() {
                prefetch.select(owner, { true }, { true }) {
                    calls++
                    listOf(MediaVersion(90, "합성 파일"))
                }
                yield()
                yield()
            }
            focus()
            val ready = requireNotNull(prefetch.take(owner))
            assertTrue(ready.result.isCompleted)
            assertEquals(90, ready.await().single().partId)
            assertNull(prefetch.take(owner))
            focus()
            now = 8_000
            assertNull(prefetch.take(owner))
            assertEquals(2, calls)
        }
    }

    @Test fun quickTapMeteredNetworkAndLostFocusDoNotStartSpeculativeRequests() = runBlocking {
        Fixture().use { f ->
            val owner = f.owner()
            val quick = ContinueVersionsPrefetch(this, debounceMs = 10_000)
            quick.select(owner, { true }, { true }) { f.client.versions(f.item) }
            assertNull(quick.take(owner))
            val prefetch = ContinueVersionsPrefetch(this, debounceMs = 0)
            prefetch.select(owner, { true }, { false }) { f.client.versions(f.item) }
            yield()
            assertNull(prefetch.take(owner))
            prefetch.select(owner, { false }, { true }) { f.client.versions(f.item) }
            yield()
            assertNull(prefetch.take(owner))
            assertEquals(0, f.server.requestCount)
        }
    }

    @Test fun changedFileGrantAccountAndLockedSelectionCannotReuseWarmedVersions() = runBlocking {
        Fixture().use { f ->
            val owner = f.owner()
            val prefetch = ContinueVersionsPrefetch(this, debounceMs = 0)
            var unlocked = true
            suspend fun focus() {
                prefetch.select(owner, { unlocked }, { true }) { listOf(MediaVersion(90, "합성 파일")) }
                yield()
                yield()
            }
            focus()
            assertNull(prefetch.take(f.owner(f.item.copy(playbackPartId = 91))))
            focus()
            assertNull(prefetch.take(f.owner(grant = 2)))
            focus()
            unlocked = false
            assertNull(prefetch.take(owner))
            unlocked = true
            focus()
            f.client.token = "new-account"
            assertNull(prefetch.take(f.owner()))
            assertTrue(runCatching { f.client.versions(f.item, "fixture-account") }.isFailure)
            assertEquals(0, f.server.requestCount)
        }
    }

    @Test fun leavingContinueCancelsHttpInFlight() = runBlocking {
        Fixture().use { f ->
            val prefetch = ContinueVersionsPrefetch(this, debounceMs = 0)
            prefetch.select(f.owner(), { true }, { true }) { f.client.versions(f.item) }
            withTimeout(3_000) { while (f.arrived.count > 0) delay(5) }
            prefetch.clear()
            withTimeout(3_000) { while (f.cancelled.count > 0) delay(5) }
            assertNull(prefetch.take(f.owner()))
        }
    }

    private class Fixture : AutoCloseable {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val handoff = PlaybackVersionsHandoff(scope)
        val item = MediaItem(24, 9, "합성 파일 선택", "movie", viewItemId = 601)
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl!!.encodedPath != "/playback/versions") return MockResponse().setResponseCode(404)
                    arrived.countDown()
                    if (!release.await(8, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                    return MockResponse().setHeader("Content-Type", "application/json")
                        .setBody("""{"options":[{"part_id":90,"metadata_item_id":24,"resolution":"1080p"}]}""")
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        private val http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callFailed(call: Call, ioe: IOException) {
                if (call.isCanceled()) cancelled.countDown()
            }
        }).build()
        val client = ShyniClient(server.url("/").toString(), "fixture-account", http)
        fun owner(item: MediaItem = this.item, grant: Long = 1) = PlaybackVersionsOwner.capture(client, item, grant)
        fun start() = handoff.start(owner()) { client.versions(item) }
        override fun close() {
            release.countDown(); scope.cancel(); http.dispatcher.cancelAll()
            server.shutdown(); http.connectionPool.evictAll(); http.dispatcher.executorService.shutdownNow()
        }
    }
}
