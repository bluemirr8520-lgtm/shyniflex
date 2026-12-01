package io.mirr.shynigsy.data

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ShyniHlsSessionTest {
    private val origin = "https://example.invalid:8443/".toHttpUrl()
    private val id = "0123456789abcdef0123456789abcdef"
    private fun response(path: String = "/transcode/hls/$id/index.m3u8") = JSONObject()
        .put("session_id", id).put("playlist", path).put("start_ms", 42_000).put("segment_format", "mpegts")
    private fun spec(url: String = "https://example.invalid:8443/transcode/hls/$id/index.m3u8?ticket=opaque") =
        PlaybackSpec("영상", url, itemId = 1, libraryId = 2, partId = 3,
            sessionId = "reporting-uuid", hlsSessionId = id, hlsMode = "audio", hlsSegmentFormat = "mpegts",
            resumeMs = 42_000, streamStartPositionMs = 42_000)

    @Test fun relativeAndSameOriginMasterAttachOnlyScopedTicket() {
        for (path in listOf("/transcode/hls/$id/index.m3u8", "https://example.invalid:8443/transcode/hls/$id/master.m3u8")) {
            val result = parseShyniHlsSession(response(path), origin, "scoped &? ticket", 42_000)
            assertEquals(id, result.id)
            assertEquals("scoped &? ticket", result.url.toHttpUrl().queryParameter("ticket"))
            assertEquals(42_000L, result.startMs)
        }
    }

    @Test fun serverCannotRedirectCredentialsOrChooseAnotherSession() {
        for (path in listOf("https://foreign.invalid/transcode/hls/$id/index.m3u8",
            "http://example.invalid:8443/transcode/hls/$id/index.m3u8",
            "https://user:password@example.invalid:8443/transcode/hls/$id/index.m3u8",
            "/transcode/hls/${"a".repeat(32)}/index.m3u8", "/transcode/hls/$id/index.m3u8?ticket=other",
            "/transcode/hls/$id/index.m3u8#fragment", "/stream/3")) {
            assertTrue(path, runCatching { parseShyniHlsSession(response(path), origin, "secret", 42_000) }.exceptionOrNull() is ApiException)
        }
    }

    @Test fun malformedIdentityFormatAndTimebaseFailClosed() {
        for (bad in listOf(response().put("session_id", "../bad"), response().put("start_ms", 0),
            response().put("start_ms", 42_000.5), response().put("start_ms", "42000"),
            response().put("segment_format", "unknown"))) {
            assertTrue(runCatching { parseShyniHlsSession(bad, origin, "secret", 42_000) }.exceptionOrNull() is ApiException)
        }
    }

    @Test fun serverIdleLeaseIsValidatedAndSavedAcrossActivityRestore() {
        val parsed = parseShyniHlsSession(response().put("idle_ttl_sec", 45), origin, "opaque", 42_000)
        assertEquals(45, parsed.idleTtlSeconds)
        assertEquals(45, PlaybackSpec.fromJson(spec().copy(hlsIdleTtlSeconds = 45).toJson()).hlsIdleTtlSeconds)
        for (bad in listOf(-1, 0, 90.5, 90_000, "short"))
            assertEquals(90, parseShyniHlsSession(response().put("idle_ttl_sec", bad), origin, "opaque", 42_000).idleTtlSeconds)
    }

    @Test fun replacementGateSharesOnlySameServerAccountAndPlayerWithoutKeepingRawCredentialKeys() {
        val scope = ShyniHlsCreateGate.scope(origin, "account-secret", "player-session")
        assertFalse(scope.contains("account-secret"))
        assertEquals(scope, ShyniHlsCreateGate.scope(origin, "account-secret", "player-session"))
        assertNotEquals(scope, ShyniHlsCreateGate.scope(origin, "another-account", "player-session"))
        assertNotEquals(scope, ShyniHlsCreateGate.scope(origin, "account-secret", "other-session"))
        assertNotEquals(scope, ShyniHlsCreateGate.scope("https://another.invalid/".toHttpUrl(), "account-secret", "player-session"))
    }

    @Test fun controlTargetsExactSessionAndNeverTrustsStoredForeignUrl() {
        val close = shyniHlsControlUrl(spec(), origin, close = true)!!
        assertEquals("/transcode/hls/$id", close.encodedPath)
        assertEquals("opaque", close.queryParameter("ticket"))
        assertNull(shyniHlsControlUrl(spec("https://foreign.invalid/transcode/hls/$id/index.m3u8?ticket=opaque"), origin, true))
        assertNull(shyniHlsControlUrl(spec().copy(hlsSessionId = "a".repeat(32)), origin, true))
        assertNull(shyniHlsControlUrl(spec(spec().url + "&ticket=second"), origin, true))
    }

    @Test fun audioAndRemuxKeepExplicitTransportAcrossStateRestoreWithoutVideoHeight() {
        for (mode in listOf("audio", "remux", "video")) {
            val source = spec().copy(hlsMode = mode)
            val restored = PlaybackSpec.fromJson(source.toJson())
            assertTrue(restored.isHlsConversion)
            assertTrue(restored.isServerConversion)
            assertNull(restored.conversionHeight)
            assertEquals(id, restored.hlsSessionId)
            assertEquals(mode, restored.hlsMode)
            assertEquals(42_000L, restored.streamStartPositionMs)
        }
        assertFalse(spec().copy(hlsSessionId = "invalid").isHlsConversion)
        assertFalse(spec().copy(hlsMode = "music").isHlsConversion)
    }
}
