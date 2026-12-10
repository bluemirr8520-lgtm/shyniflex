package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.ApiException
import io.mirr.shynigsy.data.HttpStatusFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

class SuspendPlaybackRecoveryTest {
    @Test fun healthyConnectionReturnsWithoutWaiting() = runBlocking {
        val waits = mutableListOf<Long>()
        var calls = 0
        val result = reconnectSuspendedPlaybackWithTiming({ true }, { waits.add(it) }, 1_000) {
            calls++
            "fresh transport"
        }
        assertEquals("fresh transport", result)
        assertEquals(1, calls)
        assertTrue(waits.isEmpty())
    }

    @Test fun networkWakeUsesBoundedBackoffAndKeepsTheSuccessfulResult() = runBlocking {
        val waits = mutableListOf<Long>()
        var calls = 0
        val result = reconnectSuspendedPlaybackWithTiming({ true }, { waits.add(it) }, 1_000) {
            calls++
            if (calls < 4) throw IOException("network not ready")
            "fresh transport"
        }
        assertEquals("fresh transport", result)
        assertEquals(4, calls)
        assertEquals(listOf(1_000L, 2_000L, 4_000L), waits)
    }

    @Test fun exhaustedRecoveryRethrowsFailureWithoutAnotherAttempt() = runBlocking {
        val failure = IOException("private endpoint")
        var calls = 0
        val caught = runCatching {
            reconnectSuspendedPlaybackWithTiming({ true }, {}, 1_000) { calls++; throw failure }
        }.exceptionOrNull()
        // Coroutine stack-trace recovery may copy an IOException across a suspension.
        assertTrue(caught is IOException)
        assertEquals(failure.message, caught?.message)
        assertEquals(4, calls)
    }

    @Test fun authenticationAndSemanticErrorsDoNotRetry() = runBlocking {
        for (status in listOf(0, 400, 401, 403, 404, 409, 410, 422, 501, 505)) {
            val failure = ApiException("private authorization", status)
            var calls = 0
            val waits = mutableListOf<Long>()
            val caught = runCatching {
                reconnectSuspendedPlaybackWithTiming({ true }, { waits.add(it) }, 1_000) {
                    calls++
                    throw failure
                }
            }.exceptionOrNull()
            assertSame(failure, caught)
            assertEquals(1, calls)
            assertTrue(waits.isEmpty())
        }
    }

    @Test fun recognizedTemporaryServerStatusesCanRetry() {
        for (status in listOf(408, 429, 500, 502, 503, 504))
            assertTrue(isTransientSuspendedPlaybackFailure(ApiException("private", status)))
        assertFalse(isTransientSuspendedPlaybackFailure(IOException("wrapper", ApiException("denied", 403))))
        assertTrue(isTransientSuspendedPlaybackFailure(IOException("wrapper", ApiException("busy", 503))))
    }

    @Test fun statusZeroApiWrapperRetriesOnlyWithAnIoCause() = runBlocking {
        assertFalse(isTransientSuspendedPlaybackFailure(ApiException("semantic failure")))
        assertTrue(isTransientSuspendedPlaybackFailure(ApiException("wrapped network").apply {
            initCause(IOException())
        }))
        assertFalse(isTransientSuspendedPlaybackFailure(ApiException("wrapped denial").apply {
            initCause(IOException("wrapper", ApiException("denied", 401)))
        }))
        var calls = 0
        val result = reconnectSuspendedPlaybackWithTiming({ true }, {}, 1_000) {
            calls++
            if (calls == 1) throw ApiException("network").apply { initCause(IOException()) }
            "fresh"
        }
        assertEquals("fresh", result)
        assertEquals(2, calls)
    }

    @Test fun statusBearingIoFailuresKeepTheirHttpPolicy() {
        class StatusIo(override val httpStatus: Int) : IOException(), HttpStatusFailure
        for (status in listOf(400, 401, 403, 404, 410))
            assertFalse(isTransientSuspendedPlaybackFailure(StatusIo(status)))
        for (status in listOf(408, 429, 500, 502, 503, 504))
            assertTrue(isTransientSuspendedPlaybackFailure(StatusIo(status)))
        assertFalse(isTransientSuspendedPlaybackFailure(ApiException("wrapped auth").apply {
            initCause(StatusIo(403))
        }))
    }

    @Test fun sourceAlreadyChangedNeverOpensAConnection() = runBlocking {
        var calls = 0
        val caught = runCatching {
            reconnectSuspendedPlaybackWithTiming({ false }, {}, 1_000) { calls++; "unused" }
        }.exceptionOrNull()
        assertTrue(caught is CancellationException)
        assertEquals(0, calls)
    }

    @Test fun sourceChangedByFailureCancelsBeforeBackoff() = runBlocking {
        var current = true
        var calls = 0
        val waits = mutableListOf<Long>()
        val caught = runCatching {
            reconnectSuspendedPlaybackWithTiming({ current }, { waits.add(it) }, 1_000) {
                calls++
                current = false
                throw IOException("network failed")
            }
        }.exceptionOrNull()
        assertTrue(caught is CancellationException)
        assertEquals(1, calls)
        assertTrue(waits.isEmpty())
    }

    @Test fun sourceChangedDuringBackoffNeverStartsTheNextRequest() = runBlocking {
        var current = true
        var calls = 0
        val caught = runCatching {
            reconnectSuspendedPlaybackWithTiming({ current }, { current = false }, 1_000) {
                calls++
                throw IOException("network failed")
            }
        }.exceptionOrNull()
        assertTrue(caught is CancellationException)
        assertEquals(1, calls)
    }

    @Test fun cancellationIsNotConvertedIntoANetworkRetry() = runBlocking {
        val cancellation = CancellationException("cancelled by owner")
        var calls = 0
        val caught = runCatching {
            reconnectSuspendedPlaybackWithTiming({ true }, {}, 1_000) { calls++; throw cancellation }
        }.exceptionOrNull()
        assertTrue(caught is CancellationException)
        assertEquals(cancellation.message, caught?.message)
        assertEquals(1, calls)
    }

    @Test fun outerTimeoutCancelsWithoutUsingTheRetryBudget() = runBlocking {
        var calls = 0
        val caught = runCatching {
            withTimeout(20) {
                reconnectSuspendedPlaybackWithTiming({ true }, {}, 10_000) { calls++; awaitCancellation() }
            }
        }.exceptionOrNull()
        assertTrue(caught is CancellationException)
        assertEquals(1, calls)
    }

    @Test fun attemptTimeoutCanRecoverWhenTheNextRequestSucceeds() = runBlocking {
        var calls = 0
        val waits = mutableListOf<Long>()
        val result = reconnectSuspendedPlaybackWithTiming({ true }, { waits.add(it) }, 20) {
            calls++
            if (calls == 1) awaitCancellation()
            "fresh"
        }
        assertEquals("fresh", result)
        assertEquals(2, calls)
        assertEquals(listOf(1_000L), waits)
    }

    @Test fun successfulNullableResultIsNotTreatedAsTimeout() = runBlocking {
        var calls = 0
        val result: String? = reconnectSuspendedPlaybackWithTiming({ true }, {}, 1_000) { calls++; null }
        assertNull(result)
        assertEquals(1, calls)
    }

    @Test fun permanentNestedFailuresOverrideIoAndTemporaryStatuses() {
        val permanent = listOf(FileNotFoundException(), SSLHandshakeException("private"),
            ProtocolException("private"), InterruptedIOException(), SecurityException(),
            CancellationException(), InterruptedException())
        for (cause in permanent) {
            assertFalse(isTransientSuspendedPlaybackFailure(IOException("wrapper", cause)))
            assertFalse(isTransientSuspendedPlaybackFailure(ApiException("busy", 503).apply { initCause(cause) }))
        }
        assertTrue(isTransientSuspendedPlaybackFailure(SocketTimeoutException()))
        assertFalse(isTransientSuspendedPlaybackFailure(IllegalArgumentException("invalid response")))
    }

    @Test fun CyclicOrExcessivelyDeepCausesAreNotRetried() {
        val first = IOException()
        val second = IOException(first)
        first.initCause(second)
        assertFalse(isTransientSuspendedPlaybackFailure(first))
        var deep: Throwable = IOException()
        repeat(16) { deep = IOException(deep) }
        assertFalse(isTransientSuspendedPlaybackFailure(deep))
    }
}

