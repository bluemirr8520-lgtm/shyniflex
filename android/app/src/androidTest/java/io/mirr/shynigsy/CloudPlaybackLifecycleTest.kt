package io.mirr.shynigsy

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.data.ShyniClient
import io.mirr.shynigsy.player.NativePlayerActivity
import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.encodePictureSettings
import io.mirr.shynigsy.player.subtitles.PlexSubtitleOverlayView
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/** Real decision, source WebSocket, HTTP Range and Activity paths. No real server/account is used. */
@RunWith(AndroidJUnit4::class)
class CloudPlaybackLifecycleTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun readyCloudDecodesWithoutLeakingOriginCredentialsAndKeepsServerSubtitleTicket() =
        withFixture(preparing = false) { fixture ->
            launch(fixture).use { scenario ->
                awaitVideo(scenario)
                scenario.onActivity { field<Player>(it, "player").pause() }
                assertPixels(scenario)
                assertEquals("A ready cloud source must bypass the failing origin stream", 0, fixture.originVideoRequests.get())
                assertCloudRequests(fixture, "/asset-1.mp4", PROVIDER_ONE)
                assertServerSubtitles(fixture)
                awaitCondition("The real HTTP progress payload must identify cloud delivery") {
                    fixture.httpProgress.any { it.optString("delivery_mode") == "cloud_direct" }
                }
                val progress = fixture.httpProgress.last { it.optString("delivery_mode") == "cloud_direct" }
                assertEquals(PART, progress.getInt("part_id"))
                assertEquals(ITEM, progress.getInt("metadata_item_id"))
                assertEquals(LIBRARY, progress.getInt("library_view_id"))
                assertEquals(VIEW, progress.getInt("view_item_id"))
                assertEquals(DEVICE, progress.getString("device_id"))
                assertEquals(CONTEXT, progress.getString("playback_context_token"))
                assertTrue(progress.getLong("position_ms") >= 1_000)
                awaitCondition("A rendered cloud copy must be acknowledged on the account server") {
                    fixture.originRequests.any { it.method == "POST" && it.path == "/playback/cloud-direct/$PART/active" }
                }
                assertEquals(0, fixture.extraTickets.get())
            }
        }

    @Test fun preparingWebSocketSwitchesToCloudWithoutLosingPausePositionSpeedOrSubtitle() =
        withFixture(preparing = true) { fixture ->
            launch(fixture).use { scenario ->
                awaitVideo(scenario)
                assertTrue(fixture.cloudHello.await(5, TimeUnit.SECONDS))
                val before = pauseSnapshot(scenario)
                fixture.pushReady()
                awaitCloudPaused(scenario, "/asset-1.mp4", before)
                assertPixels(scenario)
                assertCloudRequests(fixture, "/asset-1.mp4", PROVIDER_ONE)
                assertServerSubtitles(fixture)
                assertTrue("The preparing phase must have played the authorized origin", fixture.originVideoRequests.get() > 0)
                assertCloudHello(fixture)
            }
        }

    @Test fun changedAssetRevisionFromWebSocketIsRejectedBeforeAnyCdnRequest() =
        withFixture(preparing = true) { fixture ->
            launch(fixture).use { scenario ->
                awaitVideo(scenario)
                assertTrue(fixture.cloudHello.await(5, TimeUnit.SECONDS))
                val before = pauseSnapshot(scenario)
                fixture.pushReady(revision = "different-bytes", path = "/asset-invalid.mp4")
                assertTrue("Invalid immutable-byte proof must terminate this source subscription",
                    fixture.cloudClosed.await(5, TimeUnit.SECONDS))
                assertStable(scenario, 600) { activity ->
                    val active = field<Player>(activity, "player")
                    assertSame(before.player, active)
                    assertEquals(fixture.origin, originOf(active.currentMediaItem!!.localConfiguration!!.uri))
                    assertFalse(active.playWhenReady)
                    assertEquals("preparing", field<PlaybackSpec>(activity, "spec").cloudSource?.status)
                }
                assertTrue("Invalid source must never receive credentials or media requests", fixture.cdnRequests.isEmpty())
            }
        }

    @Test fun leavingPreparingPlaybackClosesTheSubscriptionAndPreventsLateSourceApply() =
        withFixture(preparing = true) { fixture ->
            val scenario = launch(fixture)
            try {
                awaitVideo(scenario)
                assertTrue(fixture.cloudHello.await(5, TimeUnit.SECONDS))
                scenario.close()
                assertTrue("Destroying playback must close the live source WebSocket",
                    fixture.cloudClosed.await(5, TimeUnit.SECONDS))
                val connections = fixture.cloudConnections.get()
                fixture.tryPushAfterClose()
                Thread.sleep(650)
                assertEquals("No source observer may reconnect after teardown", connections, fixture.cloudConnections.get())
                assertTrue("A late ready message must not start media after teardown", fixture.cdnRequests.isEmpty())
            } finally { scenario.close() }
        }

    @Test fun scheduledCredentialRefreshUsesNewProviderHeadersAndPreservesPausedPlayback() =
        withFixture(preparing = false, refreshSeconds = 1) { fixture ->
            launch(fixture).use { scenario ->
                awaitVideo(scenario)
                assertTrue("The production refresh timer must issue the authenticated refresh",
                    fixture.refreshRequested.await(8, TimeUnit.SECONDS))
                val before = pauseSnapshot(scenario)
                fixture.releaseRefresh.countDown()
                awaitCloudPaused(scenario, "/asset-2.mp4", before)
                assertPixels(scenario)
                assertCloudRequests(fixture, "/asset-1.mp4", PROVIDER_ONE)
                assertCloudRequests(fixture, "/asset-2.mp4", PROVIDER_TWO)
                assertEquals(1, fixture.refreshes.get())
                assertEquals("Bearer $ACCOUNT", fixture.refreshRequest.get()!!.headers["authorization"])
                scenario.onActivity {
                    assertEquals("g2", field<PlaybackSpec>(it, "spec").cloudSource?.credentialGeneration)
                    assertEquals("exo", it.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
                        .getString("playback_engine", null))
                }
                assertServerSubtitles(fixture, REFRESHED_TICKET)
            }
        }

    @Test fun cdnAuthenticationFailureDuringRejectedScheduledRefreshEndsWithManualRetry() =
        withFixture(preparing = false, refreshSeconds = 1, rejectScheduledRefresh = true) { fixture ->
            launch(fixture).use { scenario ->
                awaitVideo(scenario)
                assertTrue("A real scheduled refresh must be in flight before the CDN rejects playback",
                    fixture.refreshRequested.await(8, TimeUnit.SECONDS))
                fixture.rejectCdn.countDown()
                await(scenario, "A real CDN 401 must wait on the already-running refresh") { activity ->
                    fixture.unauthorizedResponses.get() > 0 &&
                        field<Player>(activity, "player").playerError != null &&
                        field<Boolean>(activity, "cloudAuthRefreshPending") &&
                        field<Boolean>(activity, "cloudRefreshInFlight")
                }
                assertEquals("The overlapping error must not create another refresh", 1, fixture.refreshes.get())
                fixture.releaseRefresh.countDown()
                await(scenario, "Refresh failure must replace the waiting message with a manual retry explanation") { activity ->
                    !field<Boolean>(activity, "cloudRefreshInFlight") &&
                        !field<Boolean>(activity, "cloudAuthRefreshPending") &&
                        field<View>(activity, "errorPanel").isShown &&
                        field<TextView>(activity, "errorText").text.contains("다시 시도")
                }
                val requests = fixture.cdnRequests.size
                assertStable(scenario, 1_200) { activity ->
                    assertTrue(field<Player>(activity, "player") is ExoPlayer)
                    assertNotNull(field<Player>(activity, "player").playerError)
                    assertNull(field<Runnable?>(activity, "pendingExoNetworkRecovery"))
                    assertFalse(field<TextView>(activity, "errorText").text.contains("갱신하고 있습니다"))
                }
                assertEquals("A failed authorization refresh must not loop", 1, fixture.refreshes.get())
                assertEquals("No decoder retry may continue behind the final error", requests, fixture.cdnRequests.size)
                assertCloudRequests(fixture, "/asset-1.mp4", PROVIDER_ONE)
            }
        }

    private data class Snapshot(val player: Player, val position: Long, val speed: Float, val subtitle: Int?)

    private fun pauseSnapshot(scenario: ActivityScenario<NativePlayerActivity>): Snapshot {
        lateinit var result: Snapshot
        scenario.onActivity {
            val active = field<Player>(it, "player")
            active.pause()
            result = Snapshot(active, active.currentPosition, active.playbackParameters.speed,
                field<Int?>(it, "externalSubtitleId"))
        }
        return result
    }

    private fun awaitVideo(scenario: ActivityScenario<NativePlayerActivity>) {
        await(scenario, "Selected Exo must decode actual video and the selected external caption") { activity ->
            val active = field<Player?>(activity, "player")
            active?.volume = 0f
            active is ExoPlayer && active.isPlaying && active.currentPosition >= 1_250 &&
                field<Boolean>(activity, "playbackFirstFrameReported") &&
                field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText == CAPTION
        }
    }

    private fun awaitCloudPaused(scenario: ActivityScenario<NativePlayerActivity>, path: String, before: Snapshot) {
        await(scenario, "The authorized cloud replacement must render at the latest paused source position") { activity ->
            val active = field<Player?>(activity, "player")
            active?.volume = 0f
            active is ExoPlayer && active.playbackState == Player.STATE_READY &&
                active.currentMediaItem?.localConfiguration?.uri?.path == path &&
                field<PlaybackSpec>(activity, "spec").isCloudDirect &&
                field<Boolean>(activity, "playbackFirstFrameReported") &&
                field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText == CAPTION
        }
        assertStable(scenario, 700) { activity ->
            val active = field<Player>(activity, "player")
            assertTrue("Source replacement must retain the selected Exo engine", active is ExoPlayer)
            assertFalse("A delayed source must not undo a user pause", active.playWhenReady)
            assertFalse(active.isPlaying)
            assertTrue("The paused source position must be preserved", abs(before.position - active.currentPosition) <= 180)
            assertEquals(before.speed, active.playbackParameters.speed, .001f)
            assertEquals(before.subtitle, field<Int?>(activity, "externalSubtitleId"))
            assertTrue(field<Boolean>(activity, "subtitlesEnabled"))
            assertEquals(CAPTION, field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText)
        }
    }

    private fun assertCloudRequests(fixture: Fixture, path: String, provider: String) {
        val requests = fixture.cdnRequests.filter { it.path == path }
        assertTrue("The real decoder must request the expected CDN source", requests.isNotEmpty())
        requests.forEach { request ->
            assertEquals(provider, request.headers["authorization"])
            assertFalse("No account/session token belongs on the CDN", request.headers.values.any {
                it.contains(ACCOUNT) || it.contains(CONTEXT) || it.contains(SERVER_TICKET)
            })
            assertFalse(request.headers.containsKey("cookie"))
            assertFalse(request.headers.keys.any { it.startsWith("x-shyni") })
            assertNull(Uri.parse(request.target).getQueryParameter("ticket"))
        }
    }

    private fun assertServerSubtitles(fixture: Fixture, expectedTicket: String = SERVER_TICKET) {
        val requests = fixture.originRequests.filter { it.path == "/subtitles/raw/$SUBTITLE" }
        assertTrue("The original server must still supply selected subtitles", requests.isNotEmpty())
        assertTrue("The active subtitle must use its current server-only ticket",
            requests.any { Uri.parse(it.target).getQueryParameter("ticket") == expectedTicket })
        requests.forEach {
            assertTrue(Uri.parse(it.target).getQueryParameter("ticket") in setOf(SERVER_TICKET, REFRESHED_TICKET))
            assertNotEquals(PROVIDER_ONE, it.headers["authorization"])
            assertNotEquals(PROVIDER_TWO, it.headers["authorization"])
        }
    }

    private fun assertCloudHello(fixture: Fixture) {
        val request = fixture.cloudHandshake.get()!!
        assertNull(request.headers["authorization"])
        assertNull(request.headers["cookie"])
        assertNull(Uri.parse(request.target).getQueryParameter("token"))
        val hello = fixture.cloudHelloBody.get()!!
        assertEquals(ACCOUNT, hello.getString("token"))
        assertEquals(PART, hello.getInt("part_id"))
        assertEquals(LIBRARY, hello.getInt("library_view_id"))
        assertEquals(VIEW, hello.getInt("view_item_id"))
        assertFalse(hello.getString("device_id").isBlank())
    }

    private fun launch(fixture: Fixture): ActivityScenario<NativePlayerActivity> {
        val item = MediaItem(ITEM, LIBRARY, "합성 클라우드 재생 검사", "movie", resumeMs = 1_000,
            durationMs = DURATION, viewItemId = VIEW, playbackPartId = PART,
            productionCountries = listOf("US"), originalLanguage = "en")
        val spec = runBlocking { ShyniClient(fixture.origin, ACCOUNT, deviceId = DEVICE).playback(item, PART) }
        assertNotNull("Decision playback_source must be accepted through the real API parser", spec.cloudSource)
        assertEquals(SERVER_TICKET, spec.serverStreamTicket)
        return ActivityScenario.launch<NativePlayerActivity>(Intent(instrumentation.targetContext, NativePlayerActivity::class.java)
            .putExtra("server", fixture.origin).putExtra("spec", spec.toJson())).also { scenario ->
                scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
    }

    private fun withFixture(preparing: Boolean, refreshSeconds: Int = 3_600,
        rejectScheduledRefresh: Boolean = false, test: (Fixture) -> Unit) {
        val context = instrumentation.targetContext
        assertTrue("Only the isolated synthetic application is permitted", context.packageName in setOf(
            "io.mirr.shyniflex.spoilerqa", "io.mirr.shyniflex.renewed.spoilerqa"))
        assertFalse("Unlock the device for real video output", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val keys = setOf("playback_engine", "playback_speed", "picture_settings_v1", "subtitle_vertical", "device_id")
        val previous = keys.associateWith { settings.all[it] }
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val oldServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        val clip = instrumentation.context.assets.open("media3/picture-perf-1080-h264.mp4").use { it.readBytes() }
        Fixture(clip, preparing, refreshSeconds, rejectScheduledRefresh).use { fixture ->
            try {
                settings.edit().putString("playback_engine", "exo").putString("device_id", DEVICE).putFloat("playback_speed", 1.25f)
                    .putString("picture_settings_v1", encodePictureSettings(PictureSettings()))
                    .putBoolean("subtitle_vertical", false).commit()
                sessions.save(fixture.origin, ACCOUNT, "합성 클라우드 검사")
                test(fixture)
                fixture.assertHealthy()
            } finally {
                fixture.releaseRefresh.countDown()
                sessions.clear(fixture.origin)
                encrypted.edit().apply { if (oldServer == null) remove("last_server") else putString("last_server", oldServer) }.commit()
                settings.edit().apply { previous.forEach { (key, value) -> when (value) {
                    null -> remove(key); is String -> putString(key, value); is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value); is Float -> putFloat(key, value)
                } } }.commit()
            }
        }
    }

    private fun await(scenario: ActivityScenario<NativePlayerActivity>, reason: String,
        predicate: (NativePlayerActivity) -> Boolean) {
        var diagnostic = "not sampled"
        val end = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < end) {
            var result = false
            scenario.onActivity { activity ->
                val active = field<Player?>(activity, "player")
                diagnostic = "engine=${active?.javaClass?.simpleName},state=${active?.playbackState}," +
                    "position=${active?.currentPosition},playing=${active?.playWhenReady},error=${active?.playerError?.errorCode}"
                result = predicate(activity)
            }
            if (result) return
            Thread.sleep(25)
        }
        fail("$reason ($diagnostic)")
    }

    private fun awaitCondition(reason: String, timeoutMs: Long = 8_000, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) { if (predicate()) return; Thread.sleep(25) }
        fail(reason)
    }

    private fun assertStable(scenario: ActivityScenario<NativePlayerActivity>, durationMs: Long,
        assertion: (NativePlayerActivity) -> Unit) {
        val end = SystemClock.elapsedRealtime() + durationMs
        do { scenario.onActivity { assertion(it) }; Thread.sleep(50) } while (SystemClock.elapsedRealtime() < end)
    }

    private fun assertPixels(scenario: ActivityScenario<NativePlayerActivity>) {
        val bitmap = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
        try {
            val done = CountDownLatch(1); val status = AtomicInteger(-1)
            scenario.onActivity { activity ->
                val surface = field<PlayerView>(activity, "playerView").videoSurfaceView as SurfaceView
                PixelCopy.request(surface, bitmap, { value -> status.set(value); done.countDown() }, Handler(Looper.getMainLooper()))
            }
            assertTrue(done.await(3, TimeUnit.SECONDS)); assertEquals(PixelCopy.SUCCESS, status.get())
            var visible = 0
            for (y in 12 until 78 step 6) for (x in 16 until 144 step 8) {
                val p = bitmap.getPixel(x, y)
                if (maxOf(Color.red(p), Color.green(p), Color.blue(p)) > 35) visible++
            }
            assertTrue("Video pixels must be visible, not merely a running clock", visible > 20)
        } finally { bitmap.recycle() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NativePlayerActivity, name: String): T =
        NativePlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private data class Request(val method: String, val target: String, val headers: Map<String, String>, val body: ByteArray) {
        val path: String get() = Uri.parse(target).path.orEmpty()
    }

    private class Fixture(private val video: ByteArray, private val preparing: Boolean, private val refreshSeconds: Int,
        private val rejectScheduledRefresh: Boolean) : AutoCloseable {
        private val failure = AtomicReference<Throwable?>()
        val originRequests = CopyOnWriteArrayList<Request>()
        val cdnRequests = CopyOnWriteArrayList<Request>()
        val httpProgress = CopyOnWriteArrayList<JSONObject>()
        val presenceMessages = CopyOnWriteArrayList<JSONObject>()
        val originVideoRequests = AtomicInteger()
        val extraTickets = AtomicInteger()
        val refreshes = AtomicInteger()
        val refreshRequested = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val rejectCdn = CountDownLatch(1)
        val unauthorizedResponses = AtomicInteger()
        val refreshRequest = AtomicReference<Request?>()
        val cloudHello = CountDownLatch(1)
        val cloudClosed = CountDownLatch(1)
        val cloudConnections = AtomicInteger()
        val cloudHandshake = AtomicReference<Request?>()
        val cloudHelloBody = AtomicReference<JSONObject?>()
        private val cloudPeer = AtomicReference<Socket?>()
        private val cdn = Endpoint { request, socket, _ ->
            cdnRequests += request
            if (rejectScheduledRefresh && rejectCdn.count == 0L) {
                unauthorizedResponses.incrementAndGet()
                bytes(socket, "application/json", "{\"error\":\"authError\"}".toByteArray(), "401 Unauthorized")
            } else video(socket, request, holdForAuthenticationFailure = rejectScheduledRefresh)
        }
        private val api = Endpoint { request, socket, input ->
            originRequests += request
            when (request.path) {
                "/playback/decision" -> json(socket, JSONObject().put("decision", "direct_play")
                    .put("selected", JSONObject().put("part_id", PART).put("duration_ms", DURATION)
                        .put("container", "mp4").put("video_codec", "h264").put("audio_codec", "aac"))
                    .put("library_view_id", LIBRARY).put("view_item_id", VIEW).put("playback_context_token", CONTEXT)
                    .put("selected_audio_language", "en").put("subtitle", JSONObject().put("id", SUBTITLE))
                    .put("cloud_direct", JSONObject().put("available", true).put("provider", "gdrive").put("asset", asset()))
                    .put("playback_source", if (preparing) preparingSource() else readySource(refreshSeconds = refreshSeconds)))
                "/stream/$PART" -> { originVideoRequests.incrementAndGet(); video(socket, request) }
                "/stream-ticket/$PART" -> { extraTickets.incrementAndGet(); json(socket, JSONObject().put("ticket", SERVER_TICKET)) }
                "/subtitles/$PART" -> json(socket, JSONArray().put(JSONObject().put("id", SUBTITLE).put("source", "external")
                    .put("format", "srt").put("playable", true).put("lang_code", "eng").put("label", "Synthetic cloud caption")))
                "/subtitles/raw/$SUBTITLE" -> bytes(socket, "application/x-subrip", "1\n00:00:00,000 --> 00:00:12,000\n$CAPTION\n".toByteArray())
                "/subtitles/track/$SUBTITLE.vtt" -> bytes(socket, "text/vtt", "WEBVTT\n\n00:00:00.000 --> 00:00:12.000\n$CAPTION\n".toByteArray())
                // Movie progress deliberately stays local until the exact ordered-part
                // contract is authorized. This fixture represents one verified file.
                "/libraries/$LIBRARY/movies/$ITEM" -> json(socket, JSONObject().put("id", ITEM)
                    .put("library_view_id", LIBRARY).put("view_item_id", VIEW).put("type", "movie")
                    .put("parts", JSONArray().put(JSONObject().put("part_id", PART)
                        .put("metadata_item_id", ITEM).put("part_index", 1))))
                "/playback/progress" -> {
                    if (request.method == "POST") { httpProgress += JSONObject(String(request.body)); json(socket, JSONObject().put("ok", true)) }
                    else json(socket, JSONObject().put("items", JSONArray().put(JSONObject().put("metadata_item_id", ITEM)
                        .put("library_view_id", LIBRARY).put("view_item_id", VIEW).put("part_id", PART)
                        .put("position_ms", 1_000).put("duration_ms", DURATION).put("completed", false)
                        .put("last_played_at", "2026-12-04T00:00:00Z"))))
                }
                "/playback/cloud-direct/$PART/refresh" -> {
                    refreshes.incrementAndGet(); refreshRequest.set(request); refreshRequested.countDown()
                    check(releaseRefresh.await(25, TimeUnit.SECONDS))
                    if (rejectScheduledRefresh) bytes(socket, "application/json",
                        "{\"detail\":\"Synthetic refresh unavailable\"}".toByteArray(), "503 Service Unavailable")
                    else json(socket, readySource(path = "/asset-2.mp4", generation = "g2", provider = PROVIDER_TWO,
                        serverTicket = REFRESHED_TICKET))
                }
                "/playback/cloud-direct/$PART/active" -> json(socket, JSONObject().put("ok", true))
                "/libraries/$LIBRARY/media_info/$PART" -> json(socket, JSONObject().put("item", JSONObject().put("id", ITEM))
                    .put("markers", JSONArray()).put("parts", JSONArray().put(JSONObject().put("id", PART)
                        .put("metadata_item_id", ITEM).put("file_path", "/synthetic/cloud/fixture.mp4")
                        .put("container", "mp4").put("video_codec", "h264").put("audio_codec", "aac")
                        .put("width", 1920).put("height", 1080).put("duration_ms", DURATION))))
                "/ws/playback/cloud-source", "/ws/playback" -> websocket(socket, input, request)
                else -> bytes(socket, "application/json", "{\"detail\":\"Synthetic endpoint not found\"}".toByteArray(), "404 Not Found")
            }
        }
        val origin: String get() = api.origin

        private fun asset(revision: String = "r1") = JSONObject().put("asset_id", "part-$PART").put("revision", revision)
            .put("content_length", video.size).put("container", "mp4").put("accept_ranges", true).put("byte_identity_verified", true)

        private fun readySource(path: String = "/asset-1.mp4", revision: String = "r1", generation: String = "g1",
            provider: String = PROVIDER_ONE, refreshSeconds: Int = 3_600, serverTicket: String = SERVER_TICKET): JSONObject = JSONObject()
            .put("status", "ready").put("part_id", PART).put("provider", "gdrive").put("url", cdn.origin + path)
            .put("headers", JSONObject().put("Authorization", provider)).put("credential_generation", generation)
            .put("refresh_after_sec", refreshSeconds).put("stream_ticket", serverTicket).put("playback_context_token", CONTEXT)
            .put("server_time", OffsetDateTime.now().toString()).put("context_expires_at", OffsetDateTime.now().plusHours(2).toString())
            .put("refresh_endpoint", "/playback/cloud-direct/$PART/refresh").put("asset", asset(revision))

        private fun preparingSource() = JSONObject().put("status", "preparing").put("part_id", PART).put("provider", "gdrive")
            .put("url", "$origin/stream/$PART?ticket=$SERVER_TICKET").put("headers", JSONObject())
            .put("stream_ticket", SERVER_TICKET).put("playback_context_token", CONTEXT)
            .put("updates_url", "/ws/playback/cloud-source").put("asset", asset())
            .put("cloud_credentials", JSONObject().put("headers", JSONObject().put("Authorization", PROVIDER_ONE)).put("credential_generation", "g1"))

        fun pushReady(revision: String = "r1", path: String = "/asset-1.mp4") {
            val source = readySource(path = path, revision = revision)
            writeFrame(checkNotNull(cloudPeer.get()), 1, JSONObject().put("type", "source").put("part_id", PART)
                .put("new_url", source.getString("url")).put("source", source).toString().toByteArray())
        }

        fun tryPushAfterClose() { runCatching { pushReady() } }

        private fun websocket(socket: Socket, input: BufferedInputStream, request: Request) {
            val key = checkNotNull(request.headers["sec-websocket-key"])
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            socket.getOutputStream().apply { write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
                "Connection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()); flush() }
            socket.soTimeout = 0
            val cloud = request.path.endsWith("cloud-source")
            if (cloud) { cloudConnections.incrementAndGet(); cloudHandshake.set(request); cloudPeer.set(socket) }
            try {
                while (true) {
                    val frame = readFrame(input) ?: break
                    when (frame.first) {
                        1 -> {
                            val body = JSONObject(String(frame.second))
                            if (cloud) { cloudHelloBody.compareAndSet(null, body); cloudHello.countDown() } else presenceMessages += body
                        }
                        8 -> { runCatching { writeFrame(socket, 8, frame.second) }; break }
                        9 -> writeFrame(socket, 10, frame.second)
                    }
                }
            } finally { if (cloud) cloudClosed.countDown() }
        }

        private fun readFrame(input: BufferedInputStream): Pair<Int, ByteArray>? {
            val first = input.read(); if (first < 0) return null
            val second = input.read(); if (second < 0) throw EOFException()
            val marker = second and 127
            check(marker != 127) // This bounded fixture never exchanges 64-bit-length frames.
            val length = if (marker == 126) (readByte(input) shl 8) or readByte(input) else marker
            check(length < 65_536)
            val mask = if (second and 128 != 0) ByteArray(4) { readByte(input).toByte() } else null
            val data = ByteArray(length) { index -> (readByte(input) xor (mask?.get(index % 4)?.toInt()?.and(255) ?: 0)).toByte() }
            return (first and 15) to data
        }

        private fun readByte(input: BufferedInputStream): Int = input.read().also { if (it < 0) throw EOFException() }

        private fun writeFrame(socket: Socket, opcode: Int, data: ByteArray) = synchronized(socket) {
            check(data.size < 65_536)
            val out = socket.getOutputStream(); out.write(128 or opcode)
            if (data.size < 126) out.write(data.size) else { out.write(126); out.write(data.size ushr 8); out.write(data.size and 255) }
            out.write(data); out.flush()
        }

        private fun video(socket: Socket, request: Request, holdForAuthenticationFailure: Boolean = false) {
            val range = request.headers["range"]?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) ?: error("Invalid synthetic Range") }
            val start = range?.groupValues?.get(1)?.toInt() ?: 0
            val end = range?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(video.lastIndex) ?: video.lastIndex
            if (start !in video.indices || end < start) { bytes(socket, "text/plain", byteArrayOf(), "416 Range Not Satisfiable"); return }
            val contentRange = if (range == null) "" else "Content-Range: bytes $start-$end/${video.size}\r\n"
            socket.getOutputStream().apply {
                write(("HTTP/1.1 ${if (range == null) "200 OK" else "206 Partial Content"}\r\n" +
                    "Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${end-start+1}\r\n" +
                    contentRange + "Connection: close\r\n\r\n").toByteArray())
                if (request.method != "HEAD") {
                    val count = if (holdForAuthenticationFailure) minOf(end-start+1, video.size / 3) else end-start+1
                    write(video, start, count)
                    flush()
                    if (holdForAuthenticationFailure) {
                        // Decode real initial frames, then truncate this body and reject the
                        // decoder's next Range request while the refresh response is held.
                        check(rejectCdn.await(25, TimeUnit.SECONDS))
                    }
                }
                flush()
            }
        }

        private fun json(socket: Socket, value: Any) = bytes(socket, "application/json", value.toString().toByteArray())
        private fun bytes(socket: Socket, type: String, data: ByteArray, status: String = "200 OK") {
            socket.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(data); flush()
            }
        }

        private inner class Endpoint(private val handler: (Request, Socket, BufferedInputStream) -> Unit) : AutoCloseable {
            private val server = ServerSocket(0, 24, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
            private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
            private val workers = Executors.newFixedThreadPool(10)
            val origin get() = "http://127.0.0.1:${server.localPort}"
            private val listener = thread(name = "synthetic-cloud-endpoint", isDaemon = true) {
                while (!server.isClosed) try {
                    val socket = server.accept(); sockets += socket
                    workers.execute { serve(socket) }
                } catch (_: SocketTimeoutException) { }
                catch (error: IOException) { if (!server.isClosed) failure.compareAndSet(null, error) }
            }
            private fun serve(socket: Socket) {
                var request: Request? = null
                try {
                    socket.use {
                        socket.soTimeout = 3_000
                        val input = BufferedInputStream(socket.getInputStream())
                        val start = line(input)?.split(' ') ?: return
                        check(start.size == 3)
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val row = line(input) ?: throw EOFException()
                            if (row.isEmpty()) break
                            check(headers.size < 64)
                            val colon = row.indexOf(':'); check(colon > 0)
                            headers[row.substring(0, colon).lowercase()] = row.substring(colon + 1).trim()
                        }
                        val length = headers["content-length"]?.toIntOrNull() ?: 0
                        check(length in 0..65_536)
                        request = Request(start[0], start[1], headers, ByteArray(length) { readByte(input).toByte() })
                        handler(request!!, socket, input)
                    }
                } catch (error: IOException) {
                    // Real players close Range and WebSocket transports during replacement/teardown.
                    if (!server.isClosed && request?.path?.let { !it.startsWith("/asset-") && !it.startsWith("/stream/") && !it.startsWith("/ws/") } == true)
                        failure.compareAndSet(null, error)
                } catch (error: Exception) { if (!server.isClosed) failure.compareAndSet(null, error) }
                finally { sockets -= socket; runCatching { socket.close() } }
            }
            override fun close() {
                server.close(); synchronized(sockets) { sockets.toList().forEach { runCatching { it.close() } } }
                workers.shutdownNow(); listener.join(1_000)
            }
        }

        private fun line(input: BufferedInputStream): String? {
            val buffer = ByteArrayOutputStream()
            while (buffer.size() < 8_192) {
                val value = input.read()
                if (value < 0) return if (buffer.size() == 0) null else throw EOFException()
                if (value == 10) return buffer.toString("UTF-8").trimEnd('\r')
                buffer.write(value)
            }
            error("Synthetic header too long")
        }

        fun assertHealthy() { failure.get()?.let { throw AssertionError("Synthetic cloud fixture failed", it) } }
        override fun close() { releaseRefresh.countDown(); rejectCdn.countDown(); api.close(); cdn.close() }
    }

    companion object {
        private const val ITEM = 11
        private const val LIBRARY = 5
        private const val VIEW = 17
        private const val PART = 77
        private const val SUBTITLE = 787
        private const val DURATION = 12_000L
        private const val ACCOUNT = "synthetic-origin-account"
        private const val DEVICE = "synthetic-cloud-device"
        private const val CONTEXT = "synthetic-origin-context"
        private const val SERVER_TICKET = "synthetic-server-subtitle-ticket"
        private const val REFRESHED_TICKET = "synthetic-server-subtitle-ticket-refreshed"
        private const val PROVIDER_ONE = "Bearer synthetic-provider-one"
        private const val PROVIDER_TWO = "Bearer synthetic-provider-two"
        private const val CAPTION = "Cloud lifecycle caption"
        private fun originOf(uri: Uri) = "${uri.scheme}://${uri.host}:${uri.port}"
    }
}
