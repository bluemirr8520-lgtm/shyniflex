package io.mirr.shynigsy.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ShyniCloudClientTest {
    private val item = MediaItem(23, 8, "synthetic", "movie", viewItemId = 501, durationMs = 120000)
    private fun asset() = JSONObject("""{"asset_id":"part-77","revision":"r1","content_length":123456,"container":"mkv","accept_ranges":true,"byte_identity_verified":true}""")
    private fun ready(generation: String = "g1") = JSONObject("""{"status":"ready","part_id":77,"provider":"gdrive","url":"https://cdn.example/file",
        "headers":{"Authorization":"Bearer provider-$generation"},"credential_generation":"$generation","refresh_after_sec":300,
        "stream_ticket":"subtitle-$generation","playback_context_token":"context-$generation","server_time":"2026-12-04T00:00:00Z",
        "context_expires_at":"2026-12-04T01:00:00Z","refresh_endpoint":"/playback/cloud-direct/77/refresh"}""").put("asset", asset())
    private fun preparing() = JSONObject().put("status", "preparing").put("url", "/stream/77?ticket=proxy")
        .put("headers", JSONObject()).put("stream_ticket", "proxy").put("updates_url", "/ws/playback/cloud-source")
        .put("asset", asset()).put("cloud_credentials", JSONObject().put("credential_generation", "g1")
            .put("headers", JSONObject().put("Authorization", "Bearer provider-g1")))
    private fun decision(source: JSONObject) = JSONObject().put("selected", JSONObject().put("part_id", 77).put("container", "mkv"))
        .put("decision", "direct_play").put("library_view_id", 8).put("view_item_id", 501)
        .put("playback_context_token", "initial-context").put("playback_source", source)
        .put("cloud_direct", JSONObject().put("available", true).put("provider", "gdrive").put("asset", asset()))
    private fun json(value: Any, status: Int = 200) = MockResponse().setResponseCode(status).setBody(value.toString())

    private inner class Fixture(source: JSONObject) : AutoCloseable {
        val server = MockWebServer()
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        var refresh: (RecordedRequest) -> MockResponse = { json(ready("g2")) }
        var decide: () -> JSONObject = { decision(source) }
        var ws: WebSocketListener? = null
        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    return when (request.requestUrl!!.encodedPath) {
                        "/playback/decision" -> json(decide())
                        "/stream-ticket/77" -> json("""{"ticket":"server-renewed","library_view_id":8,"view_item_id":501}""")
                        "/playback/progress" -> json("{}")
                        "/subtitles/77" -> json("""[{"id":4,"source":"embedded","format":"srt","lang_code":"en","playable":true,"stream_index":2}]""")
                        "/playback/cloud-direct/77/refresh" -> refresh(request)
                        "/playback/cloud-direct/77/active" -> json("{\"ok\":true}")
                        "/ws/playback/cloud-source" -> ws?.let { MockResponse().withWebSocketUpgrade(it) } ?: json("{}", 404)
                        else -> json("{}", 404)
                    }
                }
            }
            server.start()
        }
        val client get() = ShyniClient(server.url("/").toString(), "account-secret", deviceId = "fixture-device")
        override fun close() { server.shutdown() }
    }

    @Test fun initialReadyUsesOfficialUrlAndSeparateSubtitleTicketWithoutExtraTicketCall() = runBlocking {
        withTimeout(15000) { Fixture(ready()).use { fixture ->
            val client = fixture.client
            val spec = client.playback(item, deferSubtitles = true)
            assertTrue(spec.isCloudDirect); assertEquals("https://cdn.example/file", spec.url)
            assertEquals("Bearer provider-g1", client.playbackHeaders(spec)["Authorization"])
            assertEquals("subtitle-g1", spec.serverStreamTicket)
            assertEquals(0, fixture.requests.count { it.requestUrl!!.encodedPath.startsWith("/stream-ticket/") })
            val restored = PlaybackSpec.fromJson(spec.toJson())
            assertEquals(spec.cloudSource, restored.cloudSource)
            val subtitle = client.playbackSubtitles(restored).single()
            assertTrue(subtitle.url.contains("ticket=subtitle-g1"))
            val request = fixture.requests.single { it.requestUrl!!.encodedPath == "/subtitles/77" }
            assertEquals("Bearer account-secret", request.getHeader("Authorization"))
            assertFalse(request.headers.toString().contains("provider-g1"))
            assertEquals("cloud_direct", client.progressBody(restored, 1000, 120000, "playing", 1000).getString("delivery_mode"))
        } }
    }

    @Test fun refreshKeepsOwnerSessionAndUpdatesProviderAndSubtitleCredentialsTogether() = runBlocking {
        withTimeout(15000) { Fixture(ready()).use { fixture ->
            val client = fixture.client
            val spec = client.playback(item).copy(resumeMs = 42000)
            val updated = client.refreshCloudPlayback(spec)
            assertEquals(spec.sessionId, updated.sessionId); assertEquals(spec.partId, updated.partId)
            assertEquals(spec.resumeMs, updated.resumeMs)
            assertEquals("Bearer provider-g2", updated.headers["Authorization"])
            assertEquals("context-g2", updated.progressToken); assertEquals("subtitle-g2", updated.serverStreamTicket)
            assertTrue(updated.subtitles.single().url.contains("ticket=subtitle-g2"))
            client.markCloudPlaybackActive(updated)
            val request = fixture.requests.single { it.requestUrl!!.encodedPath.endsWith("/refresh") }
            assertEquals("Bearer account-secret", request.getHeader("Authorization"))
            assertFalse(request.headers.toString().contains("provider-"))
            assertEquals("context-g1", JSONObject(request.body.readUtf8()).getString("playback_context_token"))
        } }
    }

    @Test fun missingInitialAssetKeepsAuthorizedProxyButNeverAcceptsCloudCredentials() = runBlocking {
        withTimeout(15000) { Fixture(ready().apply { remove("asset") }).use { fixture ->
            val client = fixture.client
            val spec = client.playback(item, deferSubtitles = true)
            assertNull(spec.cloudSource); assertFalse(spec.cloudOriginalAvailable)
            assertTrue(spec.url.startsWith(fixture.server.url("/stream/77").toString()))
            assertEquals("server-renewed", spec.serverStreamTicket)
            assertTrue(client.playbackHeaders(spec).isEmpty())
            assertEquals(1, fixture.requests.count { it.requestUrl!!.encodedPath == "/stream-ticket/77" })
        } }
    }

    @Test fun forbiddenAndMissingCopiesAreSingleAttemptsWithoutProxyOrFreshPreparation() = runBlocking {
        withTimeout(15000) { for (status in listOf(403, 409)) Fixture(ready()).use { fixture ->
            fixture.refresh = { json("{}", status) }
            val client = fixture.client; val spec = client.playback(item, deferSubtitles = true)
            assertEquals(status, (runCatching { client.refreshCloudPlayback(spec) }.exceptionOrNull() as ApiException).status)
            assertEquals(1, fixture.requests.count { it.requestUrl!!.encodedPath.endsWith("/refresh") })
            assertEquals(0, fixture.requests.count { it.requestUrl!!.encodedPath.startsWith("/stream/") })
        } }
    }

    @Test fun credentialsReturningAfterManualSubtitleSelectionPreserveCurrentUiState() = runBlocking {
        withTimeout(15000) { Fixture(ready()).use { fixture ->
            val arrived = CountDownLatch(1); val release = CountDownLatch(1)
            fixture.refresh = { arrived.countDown(); release.await(5, TimeUnit.SECONDS); json(ready("g2")) }
            val client = fixture.client; val captured = client.playback(item)
            val pending = async(Dispatchers.Default) { client.refreshCloudPlayback(captured) }
            try {
                assertTrue(withContext(Dispatchers.IO) { arrived.await(5, TimeUnit.SECONDS) })
                val manual = SubtitleTrack(9001, "manual", "content://synthetic/subtitle.srt", mimeType = "application/x-subrip")
                val current = captured.copy(title = "new metadata", resumeMs = 42000, durationMs = 125000,
                    selectedSubtitleId = manual.id, selectedAudioStreamIndex = 7, qualitySelectionExplicit = true,
                    navigationQuery = "latest filter", subtitles = captured.subtitles + manual,
                    sourceItem = captured.sourceItem!!.copy(summary = "new description"))
                release.countDown()
                val response = pending.await()
                val merged = client.mergeCurrentCloudPlayback(current, response)
                assertEquals("new metadata", merged.title); assertEquals(42000L, merged.resumeMs)
                assertEquals(125000L, merged.durationMs); assertEquals(current.sourceItem, merged.sourceItem)
                assertEquals(manual.id, merged.selectedSubtitleId); assertEquals(7, merged.selectedAudioStreamIndex)
                assertTrue(merged.qualitySelectionExplicit); assertEquals("latest filter", merged.navigationQuery)
                assertEquals(manual, merged.subtitles.single { it.id == manual.id })
                assertTrue(merged.subtitles.single { it.id == 4 }.url.contains("ticket=subtitle-g2"))
                assertEquals("context-g2", merged.progressToken); assertEquals("Bearer provider-g2", merged.headers["Authorization"])
                assertEquals(captured.sessionId, merged.sessionId)
                val wrongAsset = response.copy(cloudSource = response.cloudSource!!.copy(asset = response.cloudSource!!.asset.copy(revision = "other")))
                assertEquals(403, (runCatching { client.mergeCurrentCloudPlayback(current, wrongAsset) }.exceptionOrNull() as ApiException).status)
            } finally { release.countDown(); pending.cancelAndJoin() }
        } }
    }

    @Test fun expiredContextUsesExplicitViewAndGenericForbiddenNeverForcesProviderRefresh() = runBlocking {
        withTimeout(15000) { Fixture(ready()).use { fixture ->
            val client = fixture.client; val spec = client.playback(item, deferSubtitles = true)
            val expired = spec.copy(cloudSource = spec.cloudSource!!.copy(contextExpiresAtMs = 1))
            client.refreshCloudPlayback(expired, "resume")
            val body = JSONObject(fixture.requests.last().body.readUtf8())
            assertFalse(body.has("playback_context_token")); assertEquals(8, body.getInt("library_view_id"))
            assertEquals(501, body.getInt("view_item_id"))
            val count = fixture.requests.size
            assertEquals(400, (runCatching { client.refreshCloudPlayback(spec, "auth_error", 403, "quotaExceeded") }.exceptionOrNull() as ApiException).status)
            assertEquals(count, fixture.requests.size)
        } }
    }

    @Test fun wakingReadyCloudRefreshesExpiredContextBeforeReturningProviderCredentials() = runBlocking {
        withTimeout(15000) { Fixture(ready()).use { fixture ->
            val client = fixture.client
            val original = client.playback(item).let { it.copy(cloudSource = it.cloudSource!!.copy(contextExpiresAtMs = 1),
                selectedSubtitleId = 4, qualitySelectionExplicit = true) }
            val before = fixture.requests.size
            val resumed = client.resumePlayback(PlaybackSpec.fromJson(original.toJson()), 42000, 5)
            assertEquals(original.sessionId, resumed.sessionId); assertEquals(original.partId, resumed.partId)
            assertEquals(original.cloudSource!!.asset, resumed.cloudSource!!.asset)
            assertEquals(42000L, resumed.resumeMs); assertEquals(42000L, resumed.sourceItem!!.resumeMs)
            assertEquals(5, resumed.selectedAudioStreamIndex); assertEquals(4, resumed.selectedSubtitleId)
            assertTrue(resumed.qualitySelectionExplicit); assertEquals("context-g2", resumed.progressToken)
            assertEquals("Bearer provider-g2", resumed.headers["Authorization"])
            assertTrue(resumed.subtitles.single().url.contains("ticket=subtitle-g2"))
            val requests = fixture.requests.drop(before)
            assertEquals(listOf("/playback/cloud-direct/77/refresh"), requests.map { it.requestUrl!!.encodedPath })
            val body = JSONObject(requests.single().body.readUtf8())
            assertEquals("resume", body.getString("reason")); assertFalse(body.has("playback_context_token"))
            assertEquals(8, body.getInt("library_view_id")); assertEquals(501, body.getInt("view_item_id"))
        } }
    }

    @Test fun wakingPreparingCloudReauthorizesTheSameAssetWithoutReusingItsOldContext() = runBlocking {
        withTimeout(15000) { Fixture(preparing()).use { fixture ->
            val client = fixture.client
            val original = client.playback(item, deferSubtitles = true)
            fixture.decide = { decision(ready("g2")) }
            val before = fixture.requests.size
            val resumed = client.resumePlayback(original, 42000, 5)
            assertTrue(resumed.isCloudDirect); assertEquals(original.sessionId, resumed.sessionId)
            assertEquals(original.cloudSource!!.asset, resumed.cloudSource!!.asset)
            assertEquals("context-g2", resumed.progressToken); assertEquals(42000L, resumed.resumeMs)
            assertEquals(5, resumed.selectedAudioStreamIndex)
            val requests = fixture.requests.drop(before)
            assertEquals(listOf("/playback/decision"), requests.map { it.requestUrl!!.encodedPath })
            val body = JSONObject(requests.single().body.readUtf8())
            assertEquals(77, body.getInt("part_id")); assertEquals(original.sessionId, body.getString("client_session_id"))
            assertFalse(body.has("playback_context_token"))
        } }
    }

    @Test fun preparingWakeRejectsChangedAssetOrFileAndReadyWakeDoesNotBypassForbiddenRefresh() = runBlocking {
        withTimeout(15000) { Fixture(preparing()).use { fixture ->
            val client = fixture.client
            val original = client.playback(item, deferSubtitles = true)
            fixture.decide = { decision(ready("g2").put("asset", asset().put("revision", "different-bytes"))) }
            assertEquals(502, (runCatching { client.resumePlayback(original, 42000) }.exceptionOrNull() as ApiException).status)
            fixture.decide = { decision(ready("g2")).put("selected", JSONObject().put("part_id", 78)) }
            assertEquals(403, (runCatching { client.resumePlayback(original, 42000) }.exceptionOrNull() as ApiException).status)
        } }
        withTimeout(15000) { Fixture(ready()).use { fixture ->
            val client = fixture.client; val original = client.playback(item, deferSubtitles = true)
            fixture.refresh = { json("{}", 403) }
            val before = fixture.requests.size
            assertEquals(403, (runCatching { client.resumePlayback(original, 42000) }.exceptionOrNull() as ApiException).status)
            assertEquals(listOf("/playback/cloud-direct/77/refresh"), fixture.requests.drop(before).map { it.requestUrl!!.encodedPath })
        } }
    }

    @Test fun returningFromConversionUsesFreshOfficialOriginalWithoutChangingPartOrSession() = runBlocking {
        withTimeout(15000) { Fixture(ready()).use { fixture ->
            val client = fixture.client; val original = client.playback(item, deferSubtitles = true)
            val converted = original.copy(url = fixture.server.url("/transcode/77?ticket=video&mode=video").toString(),
                headers = emptyMap(), cloudSource = null, conversionHeight = 480, decision = "video_transcode")
            val restored = client.convertPlayback(converted, null, 42000)
            assertTrue(restored.isCloudDirect); assertNull(restored.conversionHeight)
            assertEquals(original.sessionId, restored.sessionId); assertEquals(original.partId, restored.partId)
            assertEquals(42000L, restored.resumeMs); assertEquals(original.cloudOriginalAsset, restored.cloudOriginalAsset)
            assertEquals(2, fixture.requests.count { it.requestUrl!!.encodedPath == "/playback/decision" })
        } }
    }

    @Test fun preparingRenewRetainsTheSubscriptionContractWithANewServerTicket() = runBlocking {
        withTimeout(15000) { Fixture(preparing()).use { fixture ->
            val client = fixture.client; val original = client.playback(item, deferSubtitles = true)
            val renewed = client.renewPlayback(original, 42000)
            assertEquals("preparing", renewed.cloudSource?.status)
            assertTrue(renewed.url.endsWith("ticket=server-renewed")); assertTrue(client.playbackHeaders(renewed).isEmpty())
            assertEquals(original.sessionId, renewed.sessionId); assertEquals(42000L, renewed.resumeMs)
            assertEquals(original.cloudSource?.asset, renewed.cloudSource?.asset)
        } }
    }

    @Test fun accountChangedDuringRefreshCannotPublishTheNewCredentials() = runBlocking {
        withTimeout(15000) { Fixture(ready()).use { fixture ->
            val arrived = CountDownLatch(1); val release = CountDownLatch(1)
            fixture.refresh = { arrived.countDown(); release.await(5, TimeUnit.SECONDS); json(ready("g2")) }
            val client = fixture.client; val spec = client.playback(item, deferSubtitles = true)
            val task = async(Dispatchers.Default) { runCatching { client.refreshCloudPlayback(spec) } }
            try {
                assertTrue(withContext(Dispatchers.IO) { arrived.await(5, TimeUnit.SECONDS) })
                client.token = "other-account"; release.countDown()
                assertEquals(401, (task.await().exceptionOrNull() as ApiException).status)
            } finally { release.countDown(); task.cancelAndJoin() }
        } }
    }

    @Test fun preparingWebSocketAuthenticatesFirstMessageAndMergesSameGenerationHeaders() = runBlocking {
        withTimeout(15000) { Fixture(preparing()).use { fixture ->
            val firstMessage = AtomicReference<JSONObject>()
            val closed = CountDownLatch(1)
            fixture.ws = object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    firstMessage.set(JSONObject(text))
                    webSocket.send(JSONObject().put("type", "source").put("part_id", 77).put("new_url", "https://cdn.example/file")
                        .put("source", ready().apply { remove("headers") }).toString())
                }
                // A real server acknowledges the client's close frame. MockWebServer's
                // default listener leaves the upgraded socket waiting for 60 seconds.
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.countDown() }
            }
            val client = fixture.client; val spec = client.playback(item, deferSubtitles = true)
            assertFalse(spec.isCloudDirect); assertTrue(client.playbackHeaders(spec).isEmpty())
            val updated = client.awaitCloudPlayback(spec)!!
            assertTrue(updated.isCloudDirect); assertEquals("Bearer provider-g1", updated.headers["Authorization"])
            assertEquals(spec.sessionId, updated.sessionId)
            assertEquals("account-secret", firstMessage.get().getString("token"))
            val handshake = fixture.requests.single { it.requestUrl!!.encodedPath.startsWith("/ws/") }
            assertNull(handshake.getHeader("Authorization")); assertNull(handshake.getHeader("Cookie"))
            assertNull(handshake.requestUrl!!.query)
            assertTrue("The completed subscription must finish its close handshake",
                withContext(Dispatchers.IO) { closed.await(5, TimeUnit.SECONDS) })
        } }
    }

    @Test fun wrongAssetOrChangedAccountCannotPromoteAWebSocketResult() = runBlocking {
        withTimeout(20000) { for (changeAccount in listOf(false, true)) Fixture(preparing()).use { fixture ->
            val arrived = CountDownLatch(1); val closed = CountDownLatch(1); val socket = AtomicReference<WebSocket>()
            fixture.ws = object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) { socket.set(webSocket); arrived.countDown() }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.countDown() }
            }
            val client = fixture.client; val spec = client.playback(item, deferSubtitles = true)
            val task = async(Dispatchers.Default) { runCatching { client.awaitCloudPlayback(spec) } }
            try {
                assertTrue(withContext(Dispatchers.IO) { arrived.await(5, TimeUnit.SECONDS) })
                if (changeAccount) client.token = "new-account"
                val result = ready().also { if (!changeAccount) it.put("asset", asset().put("revision", "changed")) }
                socket.get().send(JSONObject().put("type", "source").put("part_id", 77).put("source", result).toString())
                assertEquals(if (changeAccount) 401 else 502, (task.await().exceptionOrNull() as ApiException).status)
                assertTrue("A rejected source must close the authenticated subscription",
                    withContext(Dispatchers.IO) { closed.await(5, TimeUnit.SECONDS) })
            } finally { task.cancelAndJoin() }
        } }
    }

    @Test fun cancelingPreparationClosesTheRealWebSocketWithoutLatePromotion() = runBlocking {
        withTimeout(15000) { Fixture(preparing()).use { fixture ->
            val arrived = CountDownLatch(1); val closed = CountDownLatch(1)
            fixture.ws = object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) { arrived.countDown() }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.countDown() }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { closed.countDown(); webSocket.close(code, null) }
            }
            val client = fixture.client; val spec = client.playback(item, deferSubtitles = true)
            val task = async(Dispatchers.Default) { client.awaitCloudPlayback(spec) }
            assertTrue(withContext(Dispatchers.IO) { arrived.await(5, TimeUnit.SECONDS) })
            task.cancelAndJoin()
            assertTrue(withContext(Dispatchers.IO) { closed.await(5, TimeUnit.SECONDS) })
            assertEquals(1, fixture.requests.count { it.requestUrl!!.encodedPath.startsWith("/ws/") })
        } }
    }
}
