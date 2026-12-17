package io.mirr.shynigsy.data

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlexPlaybackPreparationTest {
    private val item = MediaItem(42, 9, "Fixture", "movie")
    private fun client(server: MockWebServer, token: String = "fixture-token") =
        PlexClient(server.url("/").toString(), token, "fixture-device")

    private fun metadata(title: String = "Fixture", duration: Long = 600_000): MockResponse {
        val row = JSONObject("""{"ratingKey":"42","librarySectionID":9,"type":"movie","title":"Fixture",
            "duration":600000,"viewOffset":65000,"Media":[{"id":70,"container":"mkv","videoCodec":"h264",
            "audioCodec":"aac","videoResolution":"1080","width":1920,"height":1080,"Part":[{"id":90,
            "key":"/library/parts/90/file.mkv","container":"mkv","Stream":[
            {"id":21,"index":1,"streamType":2,"codec":"aac","languageCode":"eng"},
            {"id":22,"index":2,"streamType":2,"codec":"aac","languageCode":"kor","selected":true},
            {"id":700,"index":3,"streamType":3,"codec":"srt","key":"/library/streams/700","languageCode":"eng","selected":true}
            ]}]}]}""").put("title", title).put("duration", duration)
        return response(JSONObject().put("Metadata", JSONArray().put(row)))
    }
    private fun response(container: JSONObject) = MockResponse().setBody(
        JSONObject().put("MediaContainer", container).toString())
    private fun decision() = response(JSONObject().put("generalDecisionCode", 1001).put("transcodeDecisionCode", 1001))

    @Test fun initialCellularConversionUsesOneFreshMetadataSnapshotAndRetainsTrackIdentity() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata())
            server.enqueue(decision())
            val spec = client(server).preparePlayback(item, 90, false, { PlaybackNetwork.CELLULAR })
            assertEquals(2, server.requestCount)
            val source = server.takeRequest()
            val convert = server.takeRequest()
            assertEquals("/library/metadata/42", source.requestUrl!!.encodedPath)
            assertEquals("Android", source.getHeader("X-Plex-Platform"))
            assertEquals("fixture-token", source.getHeader("X-Plex-Token"))
            assertEquals("/video/:/transcode/universal/decision", convert.requestUrl!!.encodedPath)
            assertEquals("fixture-token", convert.getHeader("X-Plex-Token"))
            assertEquals("854x480", convert.requestUrl!!.queryParameter("videoResolution"))
            assertEquals("1500", convert.requestUrl!!.queryParameter("maxVideoBitrate"))
            assertEquals("Generic", convert.getHeader("X-Plex-Platform"))
            val stream = spec.url.toHttpUrl()
            assertEquals("/video/:/transcode/universal/start.mkv", stream.encodedPath)
            assertEquals(convert.requestUrl!!.encodedQuery, stream.encodedQuery)
            assertEquals("Generic", stream.queryParameter("X-Plex-Platform"))
            assertEquals("Generic", stream.queryParameter("X-Plex-Client-Profile-Name"))
            assertEquals("1", stream.queryParameter("hasMDE"))
            assertEquals("0", stream.queryParameter("autoAdjustQuality"))
            assertEquals("0", stream.queryParameter("directPlay"))
            assertEquals("0", stream.queryParameter("directStream"))
            assertNull(stream.queryParameter("X-Plex-Token"))
            assertEquals("65", convert.requestUrl!!.queryParameter("offset"))
            assertEquals("22", convert.requestUrl!!.queryParameter("audioStreamID"))
            assertEquals(spec.sessionId, convert.requestUrl!!.queryParameter("X-Plex-Session-Identifier"))
            assertEquals(90, spec.partId)
            assertEquals(480, spec.conversionHeight)
            assertEquals(65_000L, spec.resumeMs)
            assertEquals(65_000L, spec.streamStartPositionMs)
            assertEquals(2, spec.selectedAudioStreamIndex)
            assertEquals(700, spec.selectedSubtitleId)
            assertEquals("/library/streams/700", spec.subtitles.single().url.toHttpUrl().encodedPath)
        }
    }

    @Test fun wifiOriginalAndStartOverDoNotRequestConversion() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata())
            val spec = client(server).preparePlayback(item, 90, true, { PlaybackNetwork.WIFI })
            assertEquals(1, server.requestCount)
            assertEquals(0L, spec.resumeMs)
            assertNull(spec.conversionHeight)
            assertEquals("/library/parts/90/file.mkv", spec.url.toHttpUrl().encodedPath)
        }
    }

    @Test fun networkIsCheckedAfterDelayedMetadataSoSwitchingToCellularStillUses480p() = runBlocking {
        MockWebServer().use { server ->
            val network = AtomicReference(PlaybackNetwork.WIFI)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.requestUrl!!.encodedPath == "/library/metadata/42") {
                        network.set(PlaybackNetwork.CELLULAR)
                        metadata()
                    } else decision()
            }
            val spec = client(server).preparePlayback(item, 90, false, network::get)
            assertEquals(480, spec.conversionHeight)
            assertEquals(2, server.requestCount)
            assertEquals("/library/metadata/42", server.takeRequest().requestUrl!!.encodedPath)
            assertEquals("854x480", server.takeRequest().requestUrl!!.queryParameter("videoResolution"))
        }
    }

    @Test fun manualConversionStillRevalidatesMetadataInsteadOfReusingAnOldSnapshot() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server)
            server.enqueue(metadata())
            val original = client.preparePlayback(item, 90, false, { PlaybackNetwork.WIFI })
            server.enqueue(metadata("Fresh server title", 900_000))
            server.enqueue(decision())
            val converted = client.convertPlayback(original, 720, 123_000, 2, null)
            assertEquals(3, server.requestCount)
            assertEquals("/library/metadata/42", server.takeRequest().requestUrl!!.encodedPath)
            assertEquals("/library/metadata/42", server.takeRequest().requestUrl!!.encodedPath)
            val request = server.takeRequest().requestUrl!!
            assertEquals("1280x720", request.queryParameter("videoResolution"))
            assertEquals("123", request.queryParameter("offset"))
            assertEquals("22", request.queryParameter("audioStreamID"))
            assertEquals("Fresh server title", converted.sourceItem?.title)
            assertEquals(900_000L, converted.durationMs)
            assertEquals(original.sessionId, converted.sessionId)
        }
    }

    @Test fun anotherStartAndAccountAlwaysFetchFreshMetadata() = runBlocking {
        MockWebServer().use { server ->
            val firstClient = client(server)
            server.enqueue(metadata())
            firstClient.preparePlayback(item, null, false, { PlaybackNetwork.WIFI })
            server.enqueue(metadata("Updated"))
            assertEquals("Updated", firstClient.preparePlayback(item, null, false, { PlaybackNetwork.WIFI }).title)
            server.enqueue(metadata("Other account"))
            assertEquals("Other account", client(server, "other-token")
                .preparePlayback(item, null, false, { PlaybackNetwork.WIFI }).title)
            assertEquals(3, server.requestCount)
            assertEquals("fixture-token", server.takeRequest().getHeader("X-Plex-Token"))
            assertEquals("fixture-token", server.takeRequest().getHeader("X-Plex-Token"))
            assertEquals("other-token", server.takeRequest().getHeader("X-Plex-Token"))
        }
    }

    @Test fun authorizationFailureNeverFallsBackOrAttemptsConversion() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(403))
            val failure = runCatching { client(server).preparePlayback(item, null, false, { PlaybackNetwork.CELLULAR }) }.exceptionOrNull()
            assertEquals(403, (failure as? PlexRequestException)?.status)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun missingSelectedPartDoesNotSwitchToAnotherFile() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata())
            assertTrue(runCatching { client(server).preparePlayback(item, 999, false, { PlaybackNetwork.CELLULAR }) }.isFailure)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun changedSourceStopsBeforeTheDataSavingDecision() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata())
            val failure = runCatching { client(server).preparePlayback(item, null, false, { PlaybackNetwork.CELLULAR }) {
                throw CancellationException("Changed owner")
            } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun topLevelConversionDecisionIsAcceptedWithoutLooseningMetadataParsing() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata())
            server.enqueue(MockResponse().setBody("""{"transcodeDecisionCode":"1001"}"""))
            val spec = client(server).preparePlayback(item, null, false, { PlaybackNetwork.CELLULAR })
            assertEquals(480, spec.conversionHeight)
            assertEquals(65_000L, spec.streamStartPositionMs)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun explicitDirectOnlyOrMalformedDecisionCannotBeOverriddenByAGenericSuccess() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server)
            val invalid = listOf(
                """{"generalDecisionCode":1001,"transcodeDecisionCode":1000}""",
                """{"generalDecisionCode":1001,"transcodeDecisionCode":"invalid"}""",
                """{"transcodeDecisionCode":1001,"terminationCode":1}""",
                """{"transcodeDecisionCode":1001,"mdeDecisionCode":2000}""",
                """{"MediaContainer":{},"transcodeDecisionCode":1001}""",
                """{}""",
            )
            for (body in invalid) {
                server.enqueue(metadata())
                server.enqueue(MockResponse().setBody(body))
                val failure = runCatching { client.preparePlayback(item, null, false, { PlaybackNetwork.CELLULAR }) }.exceptionOrNull()
                assertTrue(body, failure is ApiException)
            }
            assertEquals(2 * invalid.size, server.requestCount)
        }
    }

    @Test fun refusedDataSavingDecisionDoesNotReturnOriginalPlayback() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(metadata())
            server.enqueue(response(JSONObject().put("generalDecisionCode", 2001)))
            assertTrue(runCatching { client(server).preparePlayback(item, null, false, { PlaybackNetwork.CELLULAR }) }
                .exceptionOrNull() is ApiException)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun metadataMappingKeepsNetworkAndOwnershipCallbacksOnTheCallerDispatcher() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { caller ->
            MockWebServer().use { server ->
                server.enqueue(metadata())
                server.enqueue(decision())
                withContext(caller) {
                    val callerThread = Thread.currentThread()
                    var checkedNetwork = false
                    var checkedOwnership = false
                    val spec = client(server).preparePlayback(item, 90, false, {
                        assertSame(callerThread, Thread.currentThread())
                        checkedNetwork = true
                        PlaybackNetwork.CELLULAR
                    }) {
                        assertSame(callerThread, Thread.currentThread())
                        checkedOwnership = true
                    }
                    assertTrue(checkedNetwork)
                    assertTrue(checkedOwnership)
                    assertEquals(90, spec.partId)
                    assertEquals(2, spec.selectedAudioStreamIndex)
                    assertEquals(700, spec.selectedSubtitleId)
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }

    @Test fun sourceChangeQueuedWhileConversionMetadataMapsStopsBeforeDecision() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { caller ->
            MockWebServer().use { server ->
                server.enqueue(metadata())
                withContext(caller) {
                    var current = true
                    var networkRead = false
                    var changeQueued = false
                    val failure = runCatching {
                        client(server).preparePlayback(item, 90, false, {
                            networkRead = true
                            PlaybackNetwork.CELLULAR
                        }) {
                            if (!current) throw CancellationException("Changed owner during mapping")
                            if (networkRead && !changeQueued) {
                                changeQueued = true
                                // This caller event runs when conversion's pure mapping yields to Default.
                                executor.execute { current = false }
                            }
                        }
                    }.exceptionOrNull()
                    assertTrue(changeQueued)
                    assertTrue(failure is CancellationException)
                    assertEquals(1, server.requestCount)
                }
            }
        }
    }

    @Test fun playbackPreparationBypassesSaturatedBrowseQueueWithoutReleasingSlowCatalogRequests() = runBlocking {
        val blocked = CountDownLatch(2)
        val release = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                    "/library/sections" -> {
                        blocked.countDown()
                        release.await(15, TimeUnit.SECONDS)
                        response(JSONObject().put("Directory", JSONArray()))
                    }
                    "/library/metadata/42" -> metadata()
                    "/video/:/transcode/universal/decision" -> decision()
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val browser = client(server)
            val player = client(server)
            val reads = (1..4).map { async { browser.libraries() } }
            try {
                withTimeout(5_000) { while (blocked.count > 0) delay(5) }
                val spec = withTimeout(5_000) { player.preparePlayback(item, 90, false, { PlaybackNetwork.CELLULAR }) }
                assertEquals(480, spec.conversionHeight)
                assertEquals(1L, release.count)
                assertTrue(reads.all { !it.isCompleted })
            } finally {
                release.countDown()
                reads.awaitAll()
            }
        }
    }
}
