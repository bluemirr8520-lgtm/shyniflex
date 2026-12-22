package io.mirr.shynigsy

import io.mirr.shynigsy.data.ApiException
import io.mirr.shynigsy.data.ContinueWatchingResponseException
import io.mirr.shynigsy.data.RecentArtworkUpdate
import io.mirr.shynigsy.data.RecentLibraryStatus
import java.io.IOException
import java.net.ConnectException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HomeRecoveryTest {
    @Test fun connectionRefusedAndGatewayFailuresCanRecoverWithoutAnEmptyResult() = runBlocking {
        val pauses = mutableListOf<Long>()
        var attempts = 0
        val result = retryHomeStartup(true, wait = { pauses += it }) {
            when (++attempts) {
                1 -> throw ApiException("offline").apply { initCause(ConnectException()) }
                2 -> throw ApiException("gateway", 502)
                3 -> throw IOException("reset")
                else -> emptyList<Int>()
            }
        }
        assertTrue(result.isEmpty())
        assertEquals(4, attempts)
        assertEquals(listOf(600L, 1400L, 3000L), pauses)
    }

    @Test fun authTlsRateLimitsAndInvalidResponsesAreNeverRetried() = runBlocking {
        for (error in listOf(ApiException("auth", 401), ApiException("denied", 403),
            ApiException("rate limit", 429), ApiException("malformed"), ContinueWatchingResponseException(),
            ApiException("TLS").apply { initCause(SSLHandshakeException("TLS")) })) {
            var attempts = 0
            val observed = runCatching {
                retryHomeStartup<Unit>(true, wait = { fail() }) { attempts++; throw error }
            }.exceptionOrNull()
            assertEquals(1, attempts)
            assertEquals(error.javaClass, observed?.javaClass)
            assertEquals(error.message, observed?.message)
            if (error is ApiException) assertEquals(error.status, (observed as ApiException).status)
        }
    }

    @Test fun neverBlocksOnOneDiscoveryRequestAndNeverRetriesBeyondTheBudget() = runBlocking {
        var attempts = 0
        val result = withTimeout(3000L) {
            runCatching {
                retryHomeStartup<Unit>(true, readTimeoutMs = 20, wait = {}) {
                    attempts++
                    awaitCancellation()
                }
            }
        }
        assertTrue(result.exceptionOrNull() is ApiException)
        assertEquals(4, attempts)
    }

    @Test fun leavingDuringRetryCancelsTheNextRequest() = runBlocking {
        var calls = 0
        val paused = CompletableDeferred<Unit>()
        val job = launch {
            retryHomeStartup<Unit>(true, wait = { paused.complete(Unit); awaitCancellation() }) {
                calls++
                throw ConnectException()
            }
        }
        withTimeout(2000L) { paused.await() }
        job.cancelAndJoin()
        assertEquals(1, calls)
    }

    @Test fun recoveryOnlyDefersEligiblePublicShelfErrors() {
        val error = RecentLibraryStatus.ERROR
        val data = RecentArtworkUpdate(emptyList(), setOf(1, 2, 3),
            mapOf(1 to error, 2 to error, 3 to error, 4 to RecentLibraryStatus.EMPTY),
            deniedViewIds = setOf(2), transientViewIds = setOf(1, 2))
        assertEquals(data.statuses, data.startupStatuses(false))
        assertEquals(data.statuses + (1 to RecentLibraryStatus.LOADING), data.startupStatuses(true))
    }

    @Test fun startupRetriesAreBoundedAndWatchUpdatesDoNotPostponeThem() {
        val timer = ServerSyncSchedule()
        var now = 0L
        for (gap in listOf(5000L, 10000L, 20000L, 240000L)) {
            timer.finished(now, catalog = true, success = false, startupFailure = true)
            timer.finished(now + 1000, catalog = false, success = true)
            now += gap
            assertFalse(timer.catalogDue(now - 1))
            assertTrue(timer.catalogDue(now))
        }
        assertFalse(timer.recoveringStartup)
    }

    @Test fun successLogoutAndPermanentErrorsStopStartupRecovery() {
        val timer = ServerSyncSchedule()
        timer.finished(0, true, false, startupFailure = true)
        timer.finished(5000, true, true)
        assertFalse(timer.recoveringStartup)
        assertFalse(timer.catalogDue(64999))
        assertTrue(timer.catalogDue(65000))
        timer.finished(65000, true, false, startupFailure = true)
        timer.finished(70000, true, false)
        assertFalse(timer.recoveringStartup)
        timer.finished(71000, true, false, startupFailure = true)
        timer.reset()
        assertFalse(timer.recoveringStartup)
        assertTrue(timer.catalogDue(0))
    }
}
