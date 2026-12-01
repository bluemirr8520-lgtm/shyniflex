package io.mirr.shynigsy.player

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking

class HlsSeekQueueTest {
    @Test fun laterGesturesReplaceOnlyThePendingTarget() {
        val queue = HlsSeekQueue()
        queue.request(10_000, true)
        assertEquals(10_000L, queue.take())
        queue.request(20_000, true)
        queue.request(40_000, true)
        assertTrue(queue.hasPending())
        assertEquals(40_000L, queue.take())
        assertNull(queue.take())
    }

    @Test fun pauseDuringServerPreparationSurvivesTheNewestTarget() {
        val queue = HlsSeekQueue()
        queue.request(10_000, true)
        queue.take()
        queue.setPlayIntent(false)
        queue.request(20_000, queue.playing)
        assertFalse(queue.playing)
        queue.clear()
        assertNull(queue.take())
    }

    @Test fun inFlightCreateFinishesBeforeOnlyTheNewestQueuedSeekStarts() = runBlocking {
        val queue = HlsSeekQueue()
        val started = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val targets = mutableListOf<Long>()
        val discarded = mutableListOf<String>()
        queue.request(10, true)
        val task = async {
            resolveLatestHlsSeek("old", queue, { _, target ->
                targets += target
                if (target == 10L) { started.complete(Unit); finishFirst.await() }
                "new-$target"
            }, { true }, discarded::add)
        }
        started.await()
        queue.request(20, true); queue.request(30, false)
        assertEquals(listOf(10L), targets)
        finishFirst.complete(Unit)
        assertEquals("new-30", task.await())
        assertEquals(listOf(10L, 30L), targets)
        assertEquals(listOf("new-10"), discarded)
        assertFalse(queue.playing)
    }

    @Test fun staleCompletedCreateIsDiscardedAndNeverReusesTheOldPlaylist() = runBlocking {
        val queue = HlsSeekQueue().apply { request(10, true) }
        val discarded = mutableListOf<String>()
        assertNull(resolveLatestHlsSeek("old", queue, { _, _ -> "late" }, { false }, discarded::add))
        assertEquals(listOf("late"), discarded)
    }

    @Test fun cancellationAfterCreateRetiresThatExactLateSession() = runBlocking {
        val queue = HlsSeekQueue().apply { request(10, true) }
        val discarded = mutableListOf<String>()
        val task = async {
            resolveLatestHlsSeek("old", queue, { _, _ ->
                currentCoroutineContext().cancel()
                "late-after-cancel"
            }, { true }, discarded::add)
        }
        runCatching { task.await() }
        assertTrue(task.isCancelled)
        assertEquals(listOf("late-after-cancel"), discarded)
    }

    @Test fun createFailurePropagatesForFreshRenewOrRetryInsteadOfReturningTheOldSession() = runBlocking {
        val queue = HlsSeekQueue().apply { request(10, true) }
        val failure = IllegalStateException("create failed after retiring old")
        val result = runCatching {
            resolveLatestHlsSeek("old", queue, { _, _ -> throw failure }, { true }, { })
        }
        assertSame(failure, result.exceptionOrNull())
    }
}
