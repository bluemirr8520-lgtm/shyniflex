package io.mirr.shynigsy.player.subtitles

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
import java.util.concurrent.TimeUnit

class HlsSubtitlePreviewTest {
    private val server = MockWebServer()
    private val directory = "/transcode/hls/0123456789abcdef0123456789abcdef/"
    private val playlist get() = server.url(directory + "index_vtt.m3u8?ticket=scoped")
    private val loader = SubtitleLoader(headersFor = { error("HLS must not read account headers") })

    @Before fun setUp() { server.start() }
    @After fun tearDown() { server.shutdown() }

    private fun queue(text: String) { server.enqueue(MockResponse().setBody(text)) }
    private fun manifest(vararg names: String) =
        "#EXTM3U\n" + names.joinToString("") { "#EXTINF:3,\n$it\n" } + "#EXT-X-ENDLIST\n"

    @Test fun growsOnTheSourceClockAfterSeekAndUsesOnlyTheSessionTicket() = runBlocking {
        queue(manifest("index0.vtt?ticket=ignored", "index1.vtt", "index1.vtt?ticket=another", "index2.vtt"))
        queue("WEBVTT\n\n")
        queue("WEBVTT\n\n00:03.500 --> 00:05.000\n첫 문장\n")
        queue("WEBVTT\n\n00:06.000 --> 00:07.000\n다음 문장\n")
        val updates = mutableListOf<SubtitleTimeline>()
        loader.streamHlsSubtitles(playlist, 92_000L, { 92_000L }) { updates.add(it) }
        assertEquals(2, updates.size)
        assertEquals("", updates.first().textAt(3_600))
        assertEquals("첫 문장", updates.first().textAt(95_600))
        assertEquals("", updates.first().textAt(98_100))
        assertEquals("첫 문장", updates.last().textAt(95_600))
        assertEquals("다음 문장", updates.last().textAt(98_100))
        assertEquals(4, server.requestCount)
        for (name in listOf("index_vtt.m3u8", "index0.vtt", "index1.vtt", "index2.vtt")) {
            val request = server.takeRequest()
            assertEquals(directory + name + "?ticket=scoped", request.path)
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("Cookie"))
        }
    }

    @Test fun ignoresUnsafePathsAndRejectsRedirectsMissingAndMappedFragments() = runBlocking {
        queue(manifest("https://example.invalid/index0.vtt", "//other.invalid/index1.vtt",
            "../index2.vtt", "/index3.vtt", "a/index4.vtt", "%2e%2e/index5.vtt", "index6.vtt?url=bad",
            "index7.vtt", "index8.vtt", "index9.vtt", "index10.vtt"))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/not-allowed")))
        server.enqueue(MockResponse().setResponseCode(404))
        queue("WEBVTT\nX-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:90000\n\n00:01.000 --> 00:02.000\nwrong\n")
        queue("WEBVTT\n\n00:30.000 --> 00:32.000\nok\n")
        val updates = mutableListOf<SubtitleTimeline>()
        loader.streamHlsSubtitles(playlist, 0L, { 16_000L }) { updates.add(it) }
        assertEquals("ok", updates.single().textAt(31_000))
        assertEquals("", updates.single().textAt(1_500))
        assertEquals(5, server.requestCount)
        server.takeRequest()
        for (i in 7..10) assertEquals(directory + "index$i.vtt?ticket=scoped", server.takeRequest().path)
    }

    @Test fun limitsFragmentBytesAndFallsBackForAnUnreadableRendition() = runBlocking {
        queue(manifest("index0.vtt"))
        queue("WEBVTT\n\n00:01.000 --> 00:02.000\n" + "x".repeat(65_536))
        assertFalse(loader.streamHlsSubtitles(playlist, 0, { 0L }) { fail("oversized response") })
        assertEquals(2, server.requestCount)
    }

    @Test fun readsPastTheOldTimeoutWithoutLaunchingFullExtraction() = runBlocking {
        queue(manifest(*(0..25).map { "index$it.vtt" }.toTypedArray()))
        for (index in 0..25) {
            val stamp = (index * 3).let { "%02d:%02d".format(java.util.Locale.US, it / 60, it % 60) }
            queue("WEBVTT\n\n$stamp.000 --> $stamp.950\nline $index\n")
        }
        var position = 60_000L
        var latest: SubtitleTimeline? = null
        withTimeout(8_000) {
            assertTrue(loader.streamHlsSubtitles(playlist, 60_000, { position }) {
                latest = it
                position += 3_000
            })
        }
        assertEquals("line 25", latest!!.textAt(135_100))
        assertEquals(27, server.requestCount)
    }

    @Test fun pollsAnEventPlaylistWithoutRequestingEmptyFragmentsTwice() = runBlocking {
        queue(manifest("index0.vtt").substringBefore("#EXT-X-ENDLIST"))
        queue("WEBVTT\n\n")
        queue(manifest("index0.vtt", "index1.vtt"))
        queue("WEBVTT\n\n00:03.500 --> 00:04.000\nnew\n")
        val updates = mutableListOf<SubtitleTimeline>()
        loader.streamHlsSubtitles(playlist, 0, { 0L }) { updates.add(it) }
        assertEquals("new", updates.single().textAt(3_800))
        assertEquals(4, server.requestCount)
    }

    @Test fun cancellationWhileFetchingDoesNotPublishOrPollAgain() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = async(Dispatchers.IO) {
            loader.streamHlsSubtitles(playlist, 0, { 0L }) { fail("stale preview") }
        }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        withTimeout(2_000) { pending.cancelAndJoin() }
        assertTrue(pending.isCancelled)
        assertEquals(1, server.requestCount)
    }
}
