package io.mirr.shynigsy.player

import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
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

class ExoPlaybackHttpTransportTest {
    private fun server(host: String = "127.0.0.1") = MockWebServer().apply { start(InetAddress.getByName(host), 0) }
    private fun MockWebServer.address(path: String = "/video", host: String = "127.0.0.1"): HttpUrl =
        url(path).newBuilder().host(host).build()

    private fun fetch(url: HttpUrl, headers: Map<String, String> = emptyMap()): Int {
        val request = Request.Builder().url(url).apply { headers.forEach { (key, value) -> header(key, value) } }.build()
        return ExoPlaybackHttpTransport.client.newCall(request).execute().use { response ->
            response.body?.string()
            response.code
        }
    }

    @Test fun firstRangeCanReuseTheMetadataSocketWithoutInheritingCredentialsOrDispatcher() {
        server().use { server ->
            val api = io.mirr.shynigsy.data.MediaHttpTransport.newBuilder()
                .addInterceptor { chain ->
                    chain.proceed(chain.request().newBuilder().header("Authorization", "synthetic").build())
                }.build()
            assertNotSame(api.dispatcher, ExoPlaybackHttpTransport.client.dispatcher)
            server.enqueue(MockResponse().setHeader("Set-Cookie", "opaque=secret; Path=/").setBody("{}"))
            server.enqueue(MockResponse().setResponseCode(206).setBody("abc"))
            api.newCall(Request.Builder().url(server.address("/metadata")).build()).execute().use { it.body?.string() }
            assertEquals(206, fetch(server.address("/media"), mapOf("Range" to "bytes=0-2")))
            assertEquals("synthetic", requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).getHeader("Authorization"))
            val video = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals(1, video.sequenceNumber)
            assertEquals("bytes=0-2", video.getHeader("Range"))
            assertNull(video.getHeader("Authorization"))
            assertNull(video.getHeader("Cookie"))
        }
    }

    @Test fun sharedTransportContainsNoAccountStateAndKeepsExistingTimeouts() {
        val client = ExoPlaybackHttpTransport.client
        assertSame(client, ExoPlaybackHttpTransport.client)
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertSame(Authenticator.NONE, client.authenticator)
        assertSame(Authenticator.NONE, client.proxyAuthenticator)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertTrue(client.interceptors.isEmpty())
        assertTrue(client.networkInterceptors.isEmpty())
        assertNull(client.cache)
        assertEquals(20_000, client.connectTimeoutMillis)
        assertEquals(20_000, client.readTimeoutMillis)
    }

    @Test fun nextSourceReusesTheConnectionButNeverThePreviousAccountHeadersOrCookie() {
        server().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Set-Cookie", "session=old-account; Path=/").setBody("abc"))
            server.enqueue(MockResponse().setResponseCode(206).setBody("def"))
            server.enqueue(MockResponse().setBody("next"))
            assertEquals(206, fetch(server.address("/first"), mapOf("Authorization" to "Bearer account-a", "X-Spoiler-Token" to "grant-a", "Range" to "bytes=10-12")))
            assertEquals(206, fetch(server.address("/second"), mapOf("Authorization" to "Bearer account-b", "Range" to "bytes=50-52")))
            assertEquals(200, fetch(server.address("/public")))
            val first = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            val second = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            val third = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals(listOf(0, 1, 2), listOf(first.sequenceNumber, second.sequenceNumber, third.sequenceNumber))
            assertEquals("Bearer account-a", first.getHeader("Authorization"))
            assertEquals("grant-a", first.getHeader("X-Spoiler-Token"))
            assertEquals("bytes=10-12", first.getHeader("Range"))
            assertEquals("Bearer account-b", second.getHeader("Authorization"))
            assertEquals("bytes=50-52", second.getHeader("Range"))
            assertNull(second.getHeader("X-Spoiler-Token"))
            assertNull(second.getHeader("Cookie"))
            for (name in listOf("Authorization", "X-Spoiler-Token", "Cookie", "Range")) assertNull(third.getHeader(name))
        }
    }

    @Test fun anotherHostReceivesOnlyItsOwnRequestsHeaders() {
        server().use { accountServer -> server("127.0.0.2").use { otherServer ->
            accountServer.enqueue(MockResponse().setBody("a"))
            otherServer.enqueue(MockResponse().setBody("public"))
            otherServer.enqueue(MockResponse().setBody("b"))
            fetch(accountServer.address(), mapOf("Authorization" to "Bearer private-a", "X-Spoiler-Token" to "grant-a"))
            fetch(otherServer.address("/public", "127.0.0.2"))
            fetch(otherServer.address("/private", "127.0.0.2"), mapOf("Authorization" to "Bearer private-b"))
            val original = requireNotNull(accountServer.takeRequest(5, TimeUnit.SECONDS))
            val public = requireNotNull(otherServer.takeRequest(5, TimeUnit.SECONDS))
            val other = requireNotNull(otherServer.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("Bearer private-a", original.getHeader("Authorization"))
            assertNull(public.getHeader("Authorization")); assertNull(public.getHeader("X-Spoiler-Token"))
            assertEquals("Bearer private-b", other.getHeader("Authorization"))
            assertNull(other.getHeader("X-Spoiler-Token"))
        } }
    }

    @Test fun redirectsDoNotSendSignedUrlsOrAuthorizationToAnotherDestination() {
        server().use { source -> server().use { target ->
            source.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target.address("/redirected")))
            assertEquals(302, fetch(source.address("/signed?ticket=synthetic"), mapOf("Authorization" to "Bearer private")))
            assertEquals(1, source.requestCount)
            assertNull(target.takeRequest(250, TimeUnit.MILLISECONDS))
            assertEquals(0, target.requestCount)
        } }
    }

    @Test fun authenticationChallengeDoesNotRetryWithAnotherAccountsCredentials() {
        server().use { server ->
            server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Basic realm=synthetic"))
            assertEquals(401, fetch(server.address(), mapOf("Authorization" to "Bearer rejected")))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun cancellingOneStreamDoesNotCancelTheNextSourceOrSharedTransport() {
        server().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val completed = CountDownLatch(1)
            val failure = AtomicReference<IOException?>()
            val unexpectedResponse = AtomicReference<Response?>()
            val call = ExoPlaybackHttpTransport.client.newCall(Request.Builder().url(server.address("/blocked"))
                .header("Authorization", "Bearer previous").header("Range", "bytes=100-").build())
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) { failure.set(error); completed.countDown() }
                override fun onResponse(call: Call, response: Response) { unexpectedResponse.set(response); response.close(); completed.countDown() }
            })
            try {
                val blocked = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("bytes=100-", blocked.getHeader("Range"))
                call.cancel()
                assertTrue("Cancellation must finish without waiting for the 20-second read timeout", completed.await(5, TimeUnit.SECONDS))
                assertTrue(call.isCanceled())
                assertNotNull(failure.get())
                assertNull(unexpectedResponse.get())
                server.enqueue(MockResponse().setBody("next source"))
                assertEquals(200, fetch(server.address("/next"), mapOf("Authorization" to "Bearer next")))
                val next = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("/next", next.path)
                assertEquals("Bearer next", next.getHeader("Authorization"))
                assertNull(next.getHeader("Range"))
            } finally { call.cancel() }
        }
    }
}
