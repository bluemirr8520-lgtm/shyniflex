package io.mirr.shynigsy.data

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlexPlaybackHintTest {
    private val item = MediaItem(42, 9, "Fixture", "movie", resumeMs = 65_000, playbackPartId = 90)
    private fun client(server: MockWebServer, token: String = "first") =
        PlexClient(server.url("/").toString(), token, "device")

    private fun metadata(offset: Int = 65_000, part: Int = 90) = MockResponse().setBody(
        """{"MediaContainer":{"Metadata":[{"ratingKey":"42","librarySectionID":9,"type":"movie",
            "title":"Fixture","duration":600000,"viewOffset":$offset,"Media":[{"id":70,"container":"mkv",
            "videoCodec":"h264","audioCodec":"aac","Part":[{"id":$part,"key":"/library/parts/$part/file.mkv",
            "container":"mkv","Stream":[{"id":21,"index":1,"streamType":2,"codec":"aac"}]}]}]}]}}""")

    @Test fun unseenMovieStartsAtZeroFromItsDetailResponseWithoutASecondRead() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata(0))
            server.enqueue(MockResponse().setResponseCode(500))
            val active = client(server)
            val info = active.selectedItemInfo(item.copy(resumeMs = 0, playbackPartId = null))
            val original = active.preparePlayback(info.item, null, false, { PlaybackNetwork.WIFI })
            assertEquals(0L, original.resumeMs)
            assertEquals(90, original.partId)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun detailPlayUsesOneReadThenAlwaysChecksAgain() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata())
            server.enqueue(metadata(72_000))
            val active = client(server)
            val info = active.selectedItemInfo(item)
            assertEquals(1, server.requestCount)
            val first = active.preparePlayback(info.item, 90, false, { PlaybackNetwork.WIFI })
            assertEquals(65_000L, first.resumeMs)
            assertEquals(1, server.requestCount)
            val next = active.preparePlayback(info.item, 90, false, { PlaybackNetwork.WIFI })
            assertEquals(72_000L, next.resumeMs)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun inFlightSelectionSharesOneGetAndCellularDecisionOnlyRunsAtPlay() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata().setBodyDelay(40, TimeUnit.MILLISECONDS))
            server.enqueue(MockResponse().setBody("""{"MediaContainer":{
                "generalDecisionCode":1001,"transcodeDecisionCode":1001}}"""))
            val active = client(server)
            val card = async(start = CoroutineStart.UNDISPATCHED) { active.selectedItemInfo(item) }
            val result = withTimeout(5_000) {
                active.preparePlayback(item, null, true, { PlaybackNetwork.CELLULAR })
            }
            card.await()
            assertEquals(2, server.requestCount)
            assertEquals("/library/metadata/42", server.takeRequest().requestUrl!!.encodedPath)
            assertEquals("/video/:/transcode/universal/decision", server.takeRequest().requestUrl!!.encodedPath)
            assertEquals(480, result.conversionHeight)
            assertEquals(0L, result.resumeMs)
        }
    }

    @Test fun staleProgressChangedPartAndExplicitInvalidationForceFreshReads() = runBlocking {
        MockWebServer().use { server ->
            val active = client(server)
            server.enqueue(metadata())
            server.enqueue(metadata(70_000))
            active.selectedItemInfo(item)
            val updated = active.preparePlayback(item.copy(resumeMs = 70_000), null, false, { PlaybackNetwork.WIFI })
            assertEquals(70_000L, updated.resumeMs)
            server.enqueue(metadata())
            server.enqueue(metadata(part = 91))
            active.selectedItemInfo(item)
            assertEquals(91, active.preparePlayback(item, 91, false, { PlaybackNetwork.WIFI }).partId)
            server.enqueue(metadata())
            server.enqueue(metadata(81_000))
            active.selectedItemInfo(item)
            active.playbackHint.invalidate()
            assertEquals(81_000L, active.preparePlayback(item, null, false, { PlaybackNetwork.WIFI }).resumeMs)
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun failedReadAndDifferentAccountDoNotReuseMetadata() = runBlocking {
        MockWebServer().use { server ->
            val active = client(server)
            server.enqueue(metadata())
            server.enqueue(metadata(70_000))
            active.selectedItemInfo(item)
            val other = client(server, "second")
            assertEquals(70_000L, other.preparePlayback(item, null, false, { PlaybackNetwork.WIFI }).resumeMs)
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(metadata(72_000))
            assertTrue(runCatching { active.selectedItemInfo(item) }.isFailure)
            assertEquals(72_000L, active.preparePlayback(item, null, false, { PlaybackNetwork.WIFI }).resumeMs)
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun expiryTimeoutAndCancellationNeverRepublishAnOldSelection() = runBlocking {
        var clock = 0L
        val hint = PlexPlaybackHint { clock }
        val snapshot = PlexItemInfo(item, emptyList(), emptyList(), emptyList()) to JSONObject().put("librarySectionID", 9)
        hint.capture(item) { snapshot }
        clock += 4_000
        assertNull(hint.take(item, null) {})
        val gate = CompletableDeferred<Unit>()
        val slow = async(start = CoroutineStart.UNDISPATCHED) {
            hint.capture(item) { gate.await(); snapshot }
        }
        assertNull(withTimeout(2_000) { hint.take(item, null) {} })
        gate.complete(Unit)
        slow.await()
        assertNull(hint.take(item, null) {})
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            hint.capture(item) { CompletableDeferred<Unit>().await(); snapshot }
        }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { hint.take(item, null) {} }
        cancelled.cancelAndJoin()
        assertNull(waiting.await())
        assertNull(hint.take(item, null) {})
    }
}
