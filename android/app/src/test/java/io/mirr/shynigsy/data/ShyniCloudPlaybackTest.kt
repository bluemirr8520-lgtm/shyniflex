package io.mirr.shynigsy.data

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ShyniCloudPlaybackTest {
    private val server = "https://server.example/".toHttpUrl()
    private fun asset() = JSONObject("""{"asset_id":"part-77","revision":"revision-1","content_length":123456,"container":"mkv","accept_ranges":true,"byte_identity_verified":true}""")
    private fun ready() = JSONObject("""{"status":"ready","part_id":77,"provider":"gdrive","url":"https://cdn.example/file",
        "headers":{"Authorization":"Bearer provider-only"},"credential_generation":"g1","refresh_after_sec":120,
        "stream_ticket":"server-subtitle-ticket","playback_context_token":"new-context","server_time":"2026-12-04T00:00:00Z",
        "context_expires_at":"2026-12-04T01:00:00Z","refresh_endpoint":"/playback/cloud-direct/77/refresh"}""").put("asset", asset())
    private fun parse(body: JSONObject, previous: CloudPlaybackSource? = null) = parseCloudPlaybackBundle(body, server, 77,
        "scope", "account-secret", previous = previous, nowMs = 1000)

    @Test fun readyUsesServerRelativeLifetimeAndKeepsVideoCredentialsSeparate() {
        val value = parse(ready())
        assertEquals(121000L, value.source.refreshAtMs)
        assertEquals(3601000L, value.source.contextExpiresAtMs)
        assertEquals("server-subtitle-ticket", value.streamTicket)
        assertEquals(mapOf("Authorization" to "Bearer provider-only"), value.source.mediaHeaders)
        assertFalse(value.toString().contains("ticket")); assertFalse(value.source.toString().contains("provider-only"))
    }

    @Test fun unchangedGenerationMayReusePreparedCredentialsButRotatedGenerationMustSupplyThem() {
        val previous = parse(ready()).source
        assertEquals(previous.mediaHeaders, parse(ready().apply { remove("headers") }, previous).source.mediaHeaders)
        rejects { parse(ready().put("credential_generation", "g2").apply { remove("headers") }, previous) }
        rejects { parse(ready().apply { remove("headers") }) }
    }

    @Test fun byteIdentityRevisionSizeAndPartAreAllRequired() {
        val previous = parse(ready()).source
        listOf("asset_id" to "part-78", "revision" to "other", "content_length" to 123455,
            "accept_ranges" to false, "byte_identity_verified" to false).forEach { (key, value) ->
            rejects { parse(ready().put("asset", asset().put(key, value)), previous) }
        }
        rejects { parse(ready().put("part_id", 78)) }
        rejects { parse(ready().put("asset", asset().put("content_length", 1.5))) }
        rejects { parse(ready().put("asset", asset().put("revision", JSONObject.NULL))) }
    }

    @Test fun providerHeadersCannotContainAccountCookiesControlHeadersOrLineBreaks() {
        listOf("Authorization" to "Bearer account-secret", "Cookie" to "session=x", "X-Shyni-Spoiler" to "private",
            "Host" to "server.example", "Range" to "bytes=0-", "Authorization" to "Bearer good\r\nCookie: bad").forEach { (key, value) ->
            rejects { parse(ready().put("headers", JSONObject().put(key, value))) }
        }
        rejects { parse(ready().put("headers", JSONObject().put("Authorization", "Bearer x").put("authorization", "Bearer y"))) }
    }

    @Test fun providerUrlAndRefreshEndpointCannotRedirectServerAuthorization() {
        listOf("http://cdn.example/file", "http://127.0.0.1:9080/file", "https://user:password@cdn.example/file", "https://server.example/file", "file:///tmp/a").forEach {
            rejects { parse(ready().put("url", it)) }
        }
        rejects { parse(ready().put("refresh_endpoint", "https://evil.example/refresh")) }
        rejects { parse(ready().put("refresh_endpoint", "/playback/cloud-direct/78/refresh")) }
    }

    @Test fun preparingKeepsProviderCredentialsOffProxyAndRequiresBoundServerTicket() {
        val body = JSONObject().put("status", "preparing").put("url", "/stream/77?ticket=proxy")
            .put("headers", JSONObject()).put("stream_ticket", "proxy").put("updates_url", "/ws/playback/cloud-source")
            .put("cloud_credentials", JSONObject().put("credential_generation", "g1")
                .put("headers", JSONObject().put("Authorization", "Bearer provider-only"))).put("asset", asset())
        val result = parseCloudPlaybackBundle(body, server, 77, "scope", "account-secret", providerHint = "gdrive")
        assertEquals("preparing", result.source.status)
        assertEquals("https://server.example/stream/77?ticket=proxy", result.source.mediaUrl)
        rejects { parseCloudPlaybackBundle(body.put("url", "https://evil.example/stream/77?ticket=proxy"), server, 77,
            "scope", "account-secret", providerHint = "gdrive") }
    }

    @Test fun onlyProviderAuthenticationCodesAreEligibleForForcedRefresh() {
        assertEquals("authError", cloudAuthenticationError("""{"error":{"errors":[{"reason":"authError"}]}}""".toByteArray()))
        assertEquals("UNAUTHENTICATED", cloudAuthenticationError("""{"error":{"status":"UNAUTHENTICATED"}}""".toByteArray()))
        assertNull(cloudAuthenticationError("""{"error":{"message":"authError","errors":[{"reason":"dailyLimitExceeded"}]}}""".toByteArray()))
        assertNull(cloudAuthenticationError(ByteArray(8193)))
    }

    private fun rejects(block: () -> Unit) { try { block(); fail("Untrusted cloud contract must be rejected") } catch (_: ApiException) { } }
}
