package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.scopedPlaybackHeaders
import org.junit.Assert.*
import org.junit.Test

class MpvCloudHttpPolicyTest {
    @Test fun onlyNegotiatedCloudSourcesDisableRedirectsAndNestedUrls() {
        assertTrue(mpvCloudHttpOptions(false).isEmpty())
        assertEquals(mapOf("stream-lavf-o" to "max_redirects=0", "access-references" to "no"), mpvCloudHttpOptions(true))
    }

    @Test fun providerHeadersStayOnTheExactByteOriginForBothEngines() {
        val headers = mapOf("Authorization" to "Bearer provider-only", "User-Agent" to "provider-agent")
        val source = "https://media.example:443/file?secret=one"
        assertEquals(headers, scopedPlaybackHeaders(source, "https://media.example/other-range?secret=two", headers))
        for (url in listOf("https://server.example/subtitles/1", "http://media.example/file",
            "https://media.example:8443/file", "https://media.example.attacker.invalid/file",
            "https://other.media.example/file", "file:///local/subtitle.srt", "not-a-url")) {
            assertTrue(scopedPlaybackHeaders(source, url, headers).isEmpty())
        }
        assertTrue(scopedPlaybackHeaders("invalid", source, headers).isEmpty())
    }
}
