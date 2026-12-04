package io.mirr.shynigsy.player

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import org.junit.Assert.*
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLHandshakeException

class ExoNetworkRecoveryPolicyTest {
    private val failed = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
    private val timeout = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT

    @Test fun failedLoadGetsOnlyTwoApplicationAttempts() {
        val policy = ExoNetworkRecoveryPolicy()
        assertEquals(1_000L, policy.nextRetryDelayMs())
        assertEquals(3_000L, policy.nextRetryDelayMs())
        repeat(5) { assertNull(policy.nextRetryDelayMs()) }
        assertEquals(2, policy.attempts)
    }

    @Test fun briefPlaybackAndPauseDoNotCreateAnEndlessRetryLoop() {
        val policy = ExoNetworkRecoveryPolicy()
        policy.nextRetryDelayMs()
        for (second in 0..10) policy.observePlayback(second * 1_000L, second * 1_000L, true)
        policy.interrupted()
        assertEquals(3_000L, policy.nextRetryDelayMs())
        for (second in 0..20) policy.observePlayback(20_000 + second * 1_000L, second * 1_000L, true)
        policy.observePlayback(41_000, 20_000, false)
        assertNull(policy.nextRetryDelayMs())
    }

    @Test fun thirtySecondsOfContinuousPositionProgressRestoresBudget() {
        val policy = ExoNetworkRecoveryPolicy()
        policy.nextRetryDelayMs(); policy.nextRetryDelayMs()
        for (second in 0..29) policy.observePlayback(second * 1_000L, 50_000 + second * 1_000L, true)
        assertEquals(2, policy.attempts)
        policy.observePlayback(30_000, 80_000, true)
        assertEquals(0, policy.attempts)
        assertEquals(1_000L, policy.nextRetryDelayMs())
    }

    @Test fun stationaryClockBackwardSeekAndObservationGapDoNotRestoreBudget() {
        val policy = ExoNetworkRecoveryPolicy()
        policy.nextRetryDelayMs(); policy.nextRetryDelayMs()
        for (second in 0..40) policy.observePlayback(second * 1_000L, 1_000, true)
        assertEquals(2, policy.attempts)
        for (second in 0..20) policy.observePlayback(50_000 + second * 1_000L, 10_000 + second * 1_000L, true)
        policy.observePlayback(71_000, 5_000, true)
        for (second in 0..20) policy.observePlayback(72_000 + second * 1_000L, 6_000 + second * 1_000L, true)
        policy.observePlayback(100_000, 30_000, true)
        assertEquals(2, policy.attempts)
        assertNull(policy.nextRetryDelayMs())
    }

    @Test fun aNewSourceCanStartItsOwnBudget() {
        val policy = ExoNetworkRecoveryPolicy()
        policy.nextRetryDelayMs(); policy.nextRetryDelayMs()
        policy.reset()
        assertEquals(1_000L, policy.nextRetryDelayMs())
    }

    @Test fun onlyRecognizedConnectionOrTimeoutFailuresAreRecoverable() {
        for (cause in listOf(ConnectException(), SocketException(), UnknownHostException(), SocketTimeoutException())) {
            assertTrue(isTransientExoNetworkFailure(failed, IOException("private URL", cause)))
        }
        assertTrue(isTransientExoNetworkFailure(timeout, null))
        assertFalse(isTransientExoNetworkFailure(failed, IOException("Canceled")))
        assertFalse(isTransientExoNetworkFailure(failed, null))
        for (code in listOf(2000, 2004, 2005, 2007, 3001, 4001, 6004))
            assertFalse(isTransientExoNetworkFailure(code, SocketException()))
    }

    @Test fun authenticationTlsCancellationAndFilesNeverBecomeNetworkRetries() {
        for (excluded in listOf(SSLHandshakeException("secret host"), CertificateException("private certificate"),
            SecurityException(), FileNotFoundException(), CancellationException(), InterruptedException(), InterruptedIOException())) {
            val cause = SocketException("private address").apply { initCause(excluded) }
            assertFalse(isTransientExoNetworkFailure(failed, cause))
            assertFalse(isTransientExoNetworkFailure(timeout, cause))
        }
    }

    @Test fun responseTruncationRequiresTheExactCodeReadStageAndProtocolLiteral() {
        val read = HttpDataSource.HttpDataSourceException.TYPE_READ
        val truncated = ProtocolException("unexpected end of stream")
        assertEquals("truncated_response", playbackHttpFailureReason(failed, read, IOException("private", truncated)))
        for (operation in listOf(null, HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            HttpDataSource.HttpDataSourceException.TYPE_CLOSE, -1, 7)) {
            assertEquals("protocol_other", playbackHttpFailureReason(failed, operation, truncated))
        }
        for (code in listOf(timeout, 2000, 2004, 4001))
            assertEquals("protocol_other", playbackHttpFailureReason(code, read, truncated))
        assertEquals("other", playbackHttpFailureReason(failed, read, IOException("unexpected end of stream")))
        assertFalse(isTransientExoNetworkFailure(failed, truncated)) // No actual HTTP READ wrapper.
    }

    @Test fun arbitraryProtocolMessagesAreNeverPromotedToTruncationOrReturned() {
        val messages = listOf("Unexpected end of stream", "unexpected end of stream ",
            "unexpected end of stream https://private.example/title?token=secret",
            "expected chunk size and optional extensions but was private-account",
            "Unexpected status line: Authorization: secret")
        for (message in messages) {
            val error = ProtocolException(message)
            assertEquals("protocol_other", playbackHttpFailureReason(failed, HttpDataSource.HttpDataSourceException.TYPE_READ, error))
            assertEquals("code=2001 causes=ProtocolException status=0 errno=0 http=unknown reason=protocol_other",
                playbackFailureDiagnostic(failed, error))
            assertFalse(isTransientExoNetworkFailure(failed, error))
        }
        assertEquals("other", playbackHttpFailureReason(failed, HttpDataSource.HttpDataSourceException.TYPE_READ, null))
    }

    @Test fun diagnosticsContainTypesAndNumbersButNeverExceptionMessages() {
        val error = IOException("https://private.example/title?token=secret", SocketException("Authorization: secret-account"))
        assertEquals("code=2001 causes=IOException,SocketException status=0 errno=0 http=unknown reason=other", playbackFailureDiagnostic(failed, error))
        var deep: Throwable = SocketException("private")
        repeat(40) { deep = IOException("secret", deep) }
        assertFalse(isTransientExoNetworkFailure(failed, deep))
        assertEquals(6, playbackFailureDiagnostic(failed, deep).substringAfter("causes=").substringBefore(" status=").split(',').size)
        assertFalse(playbackFailureMessage(failed).contains("ERROR_CODE"))
        assertTrue(playbackFailureMessage(failed).contains("진단 코드: 2001"))
    }
}
