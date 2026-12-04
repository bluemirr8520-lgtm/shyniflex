package io.mirr.shynigsy.data

import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SpoilerStatusRequestTest {
    private lateinit var server: MockWebServer
    private lateinit var address: String
    private lateinit var client: ShyniClient

    @Before fun setup() {
        SpoilerAccessRegistry.clearAll()
        server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        address = server.url("/").toString()
        client = ShyniClient(address, "fixture-account", deviceId = "fixture-device")
    }

    @After fun close() { SpoilerAccessRegistry.clearAll(); server.shutdown() }

    private fun statusResponse() = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"available":true,"pin_enabled":true,"unlocked":false}""")

    @Test fun statusCompletesWhileBothCatalogSlotsAreStillOccupied() { runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val libraries = async(Dispatchers.Default) { client.libraries() }
        val history = async(Dispatchers.Default) { client.continueWatching() }
        try {
            val paths = List(2) { server.takeRequest(5, TimeUnit.SECONDS)?.requestUrl?.encodedPath }.toSet()
            assertEquals(setOf("/libraries", "/continue-watching"), paths)
            server.enqueue(statusResponse())
            val status = withTimeout(2_000L) { client.spoilerStatus() }
            assertEquals(true, status.pinEnabled)
            assertEquals("/spoiler/client/status", server.takeRequest(1, TimeUnit.SECONDS)?.path)
            assertTrue("The status request did not wait for or cancel library loading", libraries.isActive)
            assertTrue("The status request did not wait for or cancel history loading", history.isActive)
            assertFalse(client.spoilerUnlocked)
        } finally {
            libraries.cancelAndJoin()
            history.cancelAndJoin()
        }
    } }

    @Test fun statusSendsOnlyTheCurrentAccountAndDeviceWithoutCreatingAGrant() { runBlocking {
        for (account in listOf("fixture-account", "cookie:fixture_session=value")) {
            client.token = account
            server.enqueue(MockResponse().setBody("""{"pin_enabled":true,"unlocked":true,
                "token":"spc_untrusted-status-token","expires_in":1800}"""))
            val status = client.spoilerStatus()
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("GET", request.method)
            assertEquals("/spoiler/client/status", request.path)
            assertEquals("fixture-device", request.getHeader("X-Device-Id"))
            assertEquals(if (account.startsWith("cookie:")) null else "Bearer $account", request.getHeader("Authorization"))
            assertEquals(if (account.startsWith("cookie:")) "fixture_session=value" else null, request.getHeader("Cookie"))
            assertNull(request.getHeader("X-Shyni-Spoiler"))
            assertFalse("A capability status must never authorize a private catalog", status.unlocked)
            assertFalse(client.spoilerUnlocked)
            assertEquals(account, client.token)
        }
    } }

    @Test fun advisoryStatusCannotReplaceOrRevokeAnExistingGrant() { runBlocking {
        server.enqueue(MockResponse().setBody("""{"token":"spc_fixture-grant","expires_in":1800}"""))
        client.unlockSpoiler("1234")
        server.takeRequest(2, TimeUnit.SECONDS)
        val expiry = client.spoilerExpiresAtMs
        server.enqueue(MockResponse().setBody("""{"available":false,"pin_enabled":false,"unlocked":false,
            "token":"spc_different-grant","expires_in":1}"""))
        val status = client.spoilerStatus()
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("spc_fixture-grant", request.getHeader("X-Shyni-Spoiler"))
        assertEquals("Bearer fixture-account", request.getHeader("Authorization"))
        assertEquals(false, status.pinEnabled)
        assertFalse(status.unlocked)
        assertTrue(client.spoilerUnlocked)
        assertEquals(expiry, client.spoilerExpiresAtMs)
        assertEquals("spc_fixture-grant", client.headersFor(address)["X-Shyni-Spoiler"])
    } }

    @Test fun statusBodyLimitAppliesToContentLengthAndChunkedResponses() { runBlocking {
        fun body(size: Int): String {
            val prefix = "{\"pin_enabled\":true,\"padding\":\""
            val suffix = "\"}"
            return prefix + "x".repeat(size - prefix.length - suffix.length) + suffix
        }
        // ASCII JSON keeps the intended byte boundary exact for both transfer encodings.
        for (chunked in listOf(false, true)) {
            val withinLimit = body(32_768)
            server.enqueue(if (chunked) MockResponse().setChunkedBody(withinLimit, 1_024)
                else MockResponse().setBody(withinLimit))
            assertEquals(true, client.spoilerStatus().pinEnabled)
            server.takeRequest(2, TimeUnit.SECONDS)
            val overLimit = body(32_769)
            server.enqueue(if (chunked) MockResponse().setChunkedBody(overLimit, 1_024)
                else MockResponse().setBody(overLimit))
            val failure = runCatching { client.spoilerStatus() }.exceptionOrNull()
            assertTrue(failure is ApiException)
            assertEquals("서버 응답이 너무 큽니다.", failure?.message)
            assertFalse(client.spoilerUnlocked)
            server.takeRequest(2, TimeUnit.SECONDS)
        }
    } }

    @Test fun failedStatusDoesNotRetryAnUnknownTransportOutcome() { runBlocking {
        server.enqueue(statusResponse())
        client.spoilerStatus()
        server.takeRequest(2, TimeUnit.SECONDS)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(statusResponse())
        val failure = withTimeout(2_000L) { runCatching { client.spoilerStatus() }.exceptionOrNull() }
        assertTrue(failure is ApiException)
        assertEquals(2, server.requestCount)
        assertEquals("/spoiler/client/status", server.takeRequest(2, TimeUnit.SECONDS)?.path)
        assertEquals(true, client.spoilerStatus().pinEnabled)
        assertEquals("Only the explicit next check can use the queued recovery response", 3, server.requestCount)
        assertFalse(client.spoilerUnlocked)
    } }

    @Test fun rejectedStatusPreservesAuthorizationFailureAndDoesNotUnlock() { runBlocking {
        for (code in listOf(401, 403)) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("{}"))
            val failure = runCatching { client.spoilerStatus() }.exceptionOrNull()
            assertTrue(failure is ApiException)
            assertEquals(code, (failure as ApiException).status)
            assertFalse(client.spoilerUnlocked)
            server.takeRequest(2, TimeUnit.SECONDS)
        }
        assertEquals(2, server.requestCount)
    } }
}
