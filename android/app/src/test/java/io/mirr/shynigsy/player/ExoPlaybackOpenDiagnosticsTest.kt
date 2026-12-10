package io.mirr.shynigsy.player

import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ExoPlaybackOpenDiagnosticsTest {
    @Test fun headerAndFirstDeliveredByteHaveSeparateBoundedTimings() {
        val logs = mutableListOf<String>()
        var nanos = 0L
        val diagnostic = ExoPlaybackOpenDiagnostics("MKV", logs::add) { nanos }
        val attempt = requireNotNull(diagnostic.nextAttempt())
        nanos = 20_000_000
        attempt.headers(206)
        nanos = 160_000_000
        attempt.firstRead()
        attempt.finish("closed")
        attempt.finish("failed")
        assertEquals(listOf("stage=source_open media_kind=mkv response_code=206 range=false " +
            "headers_ms=20 first_read_ms=160 outcome=read"), logs)
    }

    @Test fun onlySixOpensAreReportedAndAnotherPrepareGetsItsOwnBudget() {
        val logs = mutableListOf<String>()
        val diagnostic = ExoPlaybackOpenDiagnostics("mkv", logs::add)
        repeat(20) { diagnostic.nextAttempt()?.finish("closed") }
        assertEquals(6, logs.size)
        assertNull(diagnostic.nextAttempt())
        ExoPlaybackOpenDiagnostics("mp4", logs::add).nextAttempt()!!.finish("closed")
        assertEquals(7, logs.size)
    }

    @Test fun diagnosticsAcceptOnlyFixedClassificationsAndCannotInterruptPlayback() {
        val logs = mutableListOf<String>()
        val diagnostic = ExoPlaybackOpenDiagnostics("mkv\nsecret-name?token=secret", logs::add)
        val attempt = requireNotNull(diagnostic.nextAttempt())
        attempt.headers(99999)
        attempt.finish("secret-message")
        val line = logs.single()
        assertTrue(line.contains("media_kind=other response_code=0"))
        assertTrue(line.endsWith("outcome=failed"))
        assertFalse(line.contains("secret"))
        ExoPlaybackOpenDiagnostics(null, { throw IllegalStateException("logger unavailable") })
            .nextAttempt()!!.firstRead()
    }

    @Test fun delayedHeadersAndDelayedBodyRemainDistinguishableWithoutRecordingRequestData() {
        server().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).setHeadersDelay(80, TimeUnit.MILLISECONDS)
                .setBodyDelay(120, TimeUnit.MILLISECONDS).setBody("abc"))
            val logs = mutableListOf<String>()
            val diagnostic = ExoPlaybackOpenDiagnostics("mp4", logs::add)
            val attempt = requireNotNull(diagnostic.nextAttempt())
            val factory = diagnostic.callFactory(ExoPlaybackHttpTransport.client) { attempt }
            factory.newCall(Request.Builder().url(server.url("/secret-title?token=secret-token"))
                .header("Authorization", "Bearer secret-account").header("Range", "bytes=2-4").build())
                .execute().use { response ->
                    assertEquals(206, response.code)
                    assertEquals('a'.code, requireNotNull(response.body).byteStream().read())
                    attempt.firstRead()
                }
            val line = logs.single()
            assertTrue(line.contains("response_code=206 range=true"))
            val headerMs = value(line, "headers_ms")
            val firstMs = value(line, "first_read_ms")
            assertTrue("Header latency should include the server delay", headerMs >= 50)
            assertTrue("Body delay must not be classified as header delay", firstMs - headerMs >= 80)
            assertFalse(line.contains("secret"))
            assertFalse(line.contains("127.0.0.1"))
            val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("bytes=2-4", request.getHeader("Range"))
            assertEquals("Bearer secret-account", request.getHeader("Authorization"))
        }
    }

    @Test fun ignoredRangeIsReportedAs200WithoutChangingTheResponseOrRequest() {
        server().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("entire-original-body"))
            val logs = mutableListOf<String>()
            val diagnostic = ExoPlaybackOpenDiagnostics("mkv", logs::add)
            val attempt = requireNotNull(diagnostic.nextAttempt())
            val factory = diagnostic.callFactory(ExoPlaybackHttpTransport.client) { attempt }
            factory.newCall(Request.Builder().url(server.url("/video")).header("Range", "bytes=10-").build())
                .execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("entire-original-body", response.body!!.string())
                    attempt.firstRead()
                }
            assertTrue(logs.single().contains("response_code=200 range=true"))
            assertEquals("bytes=10-", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Range"))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun cancellingADiagnosticCallStillCancelsTheOriginalTransportPromptly() {
        server().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val logs = mutableListOf<String>()
            val diagnostic = ExoPlaybackOpenDiagnostics("mkv", logs::add)
            val attempt = requireNotNull(diagnostic.nextAttempt())
            val call = diagnostic.callFactory(ExoPlaybackHttpTransport.client) { attempt }
                .newCall(Request.Builder().url(server.url("/video")).build())
            val finished = CountDownLatch(1)
            val failure = AtomicReference<IOException?>()
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    failure.set(e)
                    attempt.finish("failed")
                    finished.countDown()
                }
                override fun onResponse(call: Call, response: Response) {
                    response.close()
                    finished.countDown()
                }
            })
            try {
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                call.cancel()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                assertTrue(call.isCanceled())
                assertNotNull(failure.get())
                assertTrue(logs.single().contains("response_code=0 range=false headers_ms=-1 first_read_ms=-1 outcome=failed"))
            } finally { call.cancel() }
        }
    }

    private fun value(line: String, key: String): Long = Regex("$key=(-?\\d+)")
        .find(line)!!.groupValues[1].toLong()

    private fun server() = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
}
