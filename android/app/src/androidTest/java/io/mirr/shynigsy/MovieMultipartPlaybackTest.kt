package io.mirr.shynigsy

import android.app.KeyguardManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MultipartResumeStore
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.data.ShyniClient
import io.mirr.shynigsy.data.multipartProgressRevision
import io.mirr.shynigsy.data.verifiedMultipartResumePosition
import io.mirr.shynigsy.player.NativePlayerActivity
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/** Isolated loopback fixtures only: never uses a real account, server, or installed release app. */
@RunWith(AndroidJUnit4::class)
class MovieMultipartPlaybackTest {
    @Test fun firstDiscContinuesToSecondWithoutMarkingMovieWatched() = withFixture { fixture, scenario, store ->
        preparePaused(scenario)
        seekPaused(scenario, 5_000)
        scenario.onActivity { setField(it, "lastSyncAt", 0L) }
        waitUntil("The first disc must be saved locally before handoff", 12_000) {
            store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false)?.let {
                it.partId == FIRST && it.positionMs >= 4_500
            } == true
        }
        assertFalse("The server must not receive first-disc progress", fixture.progress().any { it.body.optInt("part_id") == FIRST })
        assertEquals("The movie must not be marked watched for the first disc", 0, fixture.count("/continue-watching/$ITEM/watch-state"))
        scenario.onActivity { player(it).play() }
        waitFor(scenario, "The next disc must start even when episode autoplay is disabled", 20_000) {
            spec(it).partId == SECOND && field<Boolean>(it, "playbackFirstFrameReported") && player(it).playbackState == Player.STATE_READY
        }
        assertFalse(fixture.progress().any { it.body.optInt("part_id") == FIRST })
        assertEquals(0, fixture.count("/continue-watching/$ITEM/watch-state"))
        assertTrue(fixture.requests().any { it.path == "/playback/decision" && it.body.optInt("part_id") == SECOND })
        seekPaused(scenario, 4_500)
        scenario.onActivity { player(it).play() }
        waitUntil("The final disc must be marked watched after playback", 20_000) {
            fixture.requests().any { it.path == "/continue-watching/$ITEM/watch-state" && it.body.optInt("part_id") == SECOND && it.body.optBoolean("watched") }
        }
        assertTrue("Only the final disc may submit completed progress", fixture.progress().none {
            it.body.optInt("part_id") == FIRST || (it.body.optString("state") == "completed_candidate" && it.body.optInt("part_id") != SECOND)
        })
        waitUntil("After confirmed server progress, stale local disc state must be cleared", 8_000) {
            store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false) == null
        }
        fixture.assertHealthy()
    }

    @Test fun failedSecondDiscKeepsFirstDiscLocalForSafeRetry() = withFixture(denySecond = true) { fixture, scenario, store ->
        preparePaused(scenario)
        seekPaused(scenario, 5_000)
        scenario.onActivity { player(it).play() }
        waitUntil("The next disc request must be attempted", 20_000) { fixture.count("/playback/decision") > 0 }
        waitUntil("Failed handoff must return without completing the movie", 20_000) { scenario.state == Lifecycle.State.DESTROYED }
        waitUntil("The previous disc position must survive failed handoff", 8_000) {
            store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false)?.partId == FIRST
        }
        val saved = requireNotNull(store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false))
        assertTrue(saved.positionMs >= 4_500)
        assertTrue(fixture.progress().none { it.body.optInt("part_id") == FIRST })
        assertEquals(0, fixture.count("/continue-watching/$ITEM/watch-state"))
        // Exercise the same authenticated server/part/revision checks used for local restore.
        val restored = runBlocking {
            val item = movie().copy(navigationPartId = FIRST)
            val client = ShyniClient(fixture.origin, SESSION, deviceId = DEVICE)
            val playback = client.playback(item, FIRST, deferSubtitles = true)
            val parts = client.movieParts(playback)
            verifiedMultipartResumePosition(saved, parts, playback.partId, playback.durationMs, playback.multipartServerRevision)
        }
        assertNotNull("The saved position must revalidate against the same server revision and part", restored)
        assertTrue(requireNotNull(restored) >= 4_500)
        // Drive the actual AppViewModel path as well as the isolated data checks.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        lateinit var model: AppViewModel
        lateinit var state: MutableStateFlow<AppState>
        instrumentation.runOnMainSync {
            model = AppViewModel(context.applicationContext as Application)
            AppViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }
                .set(model, ShyniClient(fixture.origin, SESSION, deviceId = DEVICE))
            @Suppress("UNCHECKED_CAST")
            val reflected = AppViewModel::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
                .get(model) as MutableStateFlow<AppState>
            state = reflected
            state.value = AppState(loggedIn = true, server = fixture.origin,
                libraries = listOf(Library(VIEW, "Synthetic", "movie")))
            model.playContinue(movie())
        }
        try {
            waitUntil("AppViewModel must restore the verified local first-disc position", 20_000) {
                state.value.playback?.let { it.partId == FIRST && it.resumeMs >= 4_500 } == true
            }
            instrumentation.runOnMainSync {
                model.consumePlayback()
                model.play(movie(), startOver = true)
            }
            waitUntil("Explicit start-over must take precedence over the saved position", 20_000) {
                state.value.playback?.let { it.partId == FIRST && it.resumeMs == 0L } == true
            }
            assertNull("Successful explicit restart must remove the old local record",
                store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false))
        } finally {
            instrumentation.runOnMainSync { model.viewModelScope.cancel() }
        }
        fixture.assertHealthy()
    }

    @Test fun ordinarySingleFileStillSavesAndMarksCompletion() = withFixture(single = true) { fixture, scenario, _ ->
        preparePaused(scenario)
        seekPaused(scenario, 4_500)
        scenario.onActivity { player(it).play() }
        waitUntil("An ordinary single-file movie must still save progress", 20_000) { fixture.progress().isNotEmpty() }
        waitUntil("An ordinary single-file movie must still be marked watched", 20_000) {
            fixture.requests().any { it.path == "/continue-watching/$ITEM/watch-state" && it.body.optBoolean("watched") }
        }
        fixture.assertHealthy()
    }

    @Test fun singleMovieSavesNormallyAfterMovieDetailTemporarilyFails() =
        withFixture(single = true, detailFailures = 1) { fixture, scenario, _ ->
            preparePaused(scenario)
            assertTrue("Movie details must have been retried", fixture.count("/libraries/$VIEW/movies/$ITEM") >= 2)
            waitUntil("A resolved single movie must resume server progress", 12_000) { fixture.progress().isNotEmpty() }
            assertEquals(0, fixture.count("/continue-watching/$ITEM/watch-state"))
            fixture.assertHealthy()
        }

    @Test fun singleMovieKeepsServerProgressWithLegacyProgressFormat() =
        withFixture(single = true, initialRevisionUnknown = true, legacyProgress = true) { fixture, scenario, _ ->
            preparePaused(scenario)
            scenario.onActivity { setField(it, "lastSyncAt", 0L) }
            waitUntil("A single movie must still save progress with legacy responses", 15_000) {
                fixture.progress().any { it.body.optInt("part_id") == FIRST }
            }
            fixture.assertHealthy()
        }

    @Test fun singleMovieKeepsServerProgressWhenProgressReadFails() =
        withFixture(single = true, initialRevisionUnknown = true, progressFailures = Int.MAX_VALUE) { fixture, scenario, _ ->
            preparePaused(scenario)
            scenario.onActivity { setField(it, "lastSyncAt", 0L) }
            waitUntil("A verified single movie must still save when the progress read fails", 15_000) {
                fixture.progress().any { it.body.optInt("part_id") == FIRST }
            }
            fixture.assertHealthy()
        }

    @Test fun unresolvedMoviePartsNeverMarkTheMovieWatched() =
        withFixture(detailFailures = Int.MAX_VALUE) { fixture, scenario, store ->
            waitFor(scenario, "Playback may start while movie details are unavailable", 15_000) {
                it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val active = player(it)
                active.volume = 0f; active.pause()
                active.playbackState == Player.STATE_READY && field<Boolean>(it, "prepared")
            }
            seekPaused(scenario, 5_000)
            scenario.onActivity { player(it).play() }
            waitUntil("After exhausting detail retries the player must close safely", 20_000) {
                scenario.state == Lifecycle.State.DESTROYED
            }
            waitUntil("The unresolved movie must retain its local position", 8_000) {
                store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false)?.partId == FIRST
            }
            assertTrue("Unknown parts must not be sent to server progress", fixture.progress().isEmpty())
            assertEquals("Unknown parts must not be marked watched", 0, fixture.count("/continue-watching/$ITEM/watch-state"))
            fixture.assertHealthy()
        }

    @Test fun intermediateDiscResumesLocalSavingWhenProgressLookupRecovers() =
        withFixture(progressFailures = 1, initialRevisionUnknown = true) { fixture, scenario, store ->
            preparePaused(scenario)
            waitFor(scenario, "The authenticated progress revision must recover after a transient failure", 20_000) {
                spec(it).multipartServerRevision != null && fixture.progressReads() >= 2
            }
            seekPaused(scenario, 5_000)
            scenario.onActivity { setField(it, "lastSyncAt", 0L) }
            waitUntil("The first disc position must be saved once progress access recovers", 12_000) {
                store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false)?.let {
                    it.partId == FIRST && it.positionMs >= 4_500
                } == true
            }
            assertTrue(fixture.progress().isEmpty())
            assertEquals(0, fixture.count("/continue-watching/$ITEM/watch-state"))
            fixture.assertHealthy()
        }

    @Test fun changedServerProgressBlocksAutomaticSecondDisc() =
        assertSecondDiscBlockedWhenServerProgressChanges(failRead = false)

    @Test fun unavailableServerProgressBlocksAutomaticSecondDisc() =
        assertSecondDiscBlockedWhenServerProgressChanges(failRead = true)

    @Test fun failedFinalDiscWriteKeepsPositionAgainstLatestServerRevision() =
        withFixture { fixture, scenario, store ->
            preparePaused(scenario)
            seekPaused(scenario, 5_000)
            scenario.onActivity { player(it).play() }
            waitFor(scenario, "The final disc must start", 20_000) {
                spec(it).partId == SECOND && field<Boolean>(it, "playbackFirstFrameReported") &&
                    player(it).playbackState == Player.STATE_READY
            }
            scenario.onActivity { player(it).pause(); setField(it, "lastSyncAt", 0L) }
            waitUntil("The final disc must first save to the server", 12_000) {
                fixture.progress().any { it.body.optInt("part_id") == SECOND }
            }
            waitFor(scenario, "The latest server revision must reach the active playback", 12_000) {
                spec(it).multipartServerPartId == SECOND && spec(it).multipartServerRevision != null
            }
            fixture.failProgressWrites()
            seekPaused(scenario, 3_500)
            scenario.onActivity { setField(it, "lastSyncAt", 0L) }
            waitUntil("A later failed write must retain the newer local position", 12_000) {
                store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false)?.let {
                    it.partId == SECOND && it.positionMs >= 3_000
                } == true
            }
            val saved = requireNotNull(store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false))
            val restored = runBlocking {
                val client = ShyniClient(fixture.origin, SESSION, deviceId = DEVICE)
                val playback = client.playback(movie().copy(navigationPartId = SECOND))
                verifiedMultipartResumePosition(saved, client.movieParts(playback), playback.partId,
                    playback.durationMs, playback.multipartServerRevision)
            }
            assertNotNull("The last successful server revision must permit recovery", restored)
            assertTrue(requireNotNull(restored) >= 3_000)
            fixture.assertHealthy()
        }

    private fun assertSecondDiscBlockedWhenServerProgressChanges(failRead: Boolean) =
        withFixture { fixture, scenario, store ->
            preparePaused(scenario)
            seekPaused(scenario, 5_000)
            scenario.onActivity { setField(it, "lastSyncAt", 0L) }
            waitUntil("The first disc must be safely saved before testing the handoff", 12_000) {
                store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false)?.let {
                    it.partId == FIRST && it.positionMs >= 4_500
                } == true
            }
            fixture.overrideNextProgress(failRead)
            scenario.onActivity { player(it).play() }
            waitUntil("The next disc must be considered", 20_000) {
                fixture.requests().any { it.path == "/playback/decision" && it.body.optInt("part_id") == SECOND }
            }
            Thread.sleep(2_000)
            assertFalse("Unverified progress must not open the second disc", fixture.requests().any { it.path == "/stream/$SECOND" })
            assertTrue("The first disc must remain available for a safe retry",
                store.load(fixture.origin, SESSION, VIEW, VIEW_ITEM, ITEM, false, false)?.partId == FIRST)
            assertTrue("Conflicting or unavailable progress must not be overwritten", fixture.progress().isEmpty())
            assertEquals(0, fixture.count("/continue-watching/$ITEM/watch-state"))
            fixture.assertHealthy()
        }

    private fun withFixture(single: Boolean = false, denySecond: Boolean = false, detailFailures: Int = 0,
        progressFailures: Int = 0, initialRevisionUnknown: Boolean = false, legacyProgress: Boolean = false,
        test: (Fixture, ActivityScenario<NativePlayerActivity>, MultipartResumeStore) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // This must be checked before accessing any preferences, session, or socket.
        assumeTrue("Only the isolated synthetic QA package may run movie tests", context.packageName.endsWith(".spoilerqa"))
        assertFalse("Unlock the device before testing playback", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val beforeDevice = settings.getString("device_id", null)
        val beforeSpeed = settings.getFloat("playback_speed", 1f)
        val hadContinuous = settings.contains("continuous_playback")
        val beforeContinuous = settings.getBoolean("continuous_playback", false)
        val beforeEngine = settings.getString("playback_engine", null)
        val sessions = SessionStore(context)
        val store = MultipartResumeStore(context)
        val clip = instrumentation.context.assets.open("media3/gesture-av.mp4").use { it.readBytes() }
        Fixture(clip, single, denySecond, detailFailures, progressFailures, legacyProgress).use { fixture ->
            try {
                settings.edit().putString("device_id", DEVICE).putFloat("playback_speed", 1f)
                    .putBoolean("continuous_playback", false).putString("playback_engine", "mpv").commit()
                sessions.save(fixture.origin, SESSION, "synthetic-multipart-test")
                val item = movie()
                val initial = PlaybackSpec(item.title, "${fixture.origin}/stream/$FIRST?ticket=$FIRST_TICKET",
                    itemId = ITEM, libraryId = VIEW, partId = FIRST, viewItemId = VIEW_ITEM,
                    resumeMs = 500, durationMs = 6_000, sessionId = "synthetic-multipart-first-session",
                    progressToken = CONTEXT, decision = "direct_play", sourceItem = item,
                    multipartServerRevision = if (initialRevisionUnknown) null
                        else multipartProgressRevision(JSONObject().put("items", JSONArray()), ITEM))
                val intent = Intent(context, NativePlayerActivity::class.java)
                    .putExtra("server", fixture.origin).putExtra("spec", initial.toJson())
                ActivityScenario.launch<NativePlayerActivity>(intent).use { scenario -> test(fixture, scenario, store) }
            } finally {
                store.clearAccount(fixture.origin, SESSION)
                sessions.clear(fixture.origin)
                settings.edit().apply {
                    if (beforeDevice == null) remove("device_id") else putString("device_id", beforeDevice)
                    putFloat("playback_speed", beforeSpeed)
                    if (hadContinuous) putBoolean("continuous_playback", beforeContinuous) else remove("continuous_playback")
                    if (beforeEngine == null) remove("playback_engine") else putString("playback_engine", beforeEngine)
                }.commit()
            }
        }
    }

    private fun movie() = MediaItem(ITEM, VIEW, "Synthetic multipart movie", "movie", durationMs = 6_000,
        viewItemId = VIEW_ITEM, playbackPartId = FIRST)

    private fun preparePaused(scenario: ActivityScenario<NativePlayerActivity>) = waitFor(scenario,
        "The first stream and its authenticated movie-part list must prepare", 20_000) { activity ->
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val active = player(activity)
        active.volume = 0f
        active.pause()
        active.playbackState == Player.STATE_READY && field<Boolean>(activity, "prepared") &&
            field<Boolean>(activity, "moviePartsResolved") && field<Any?>(activity, "movieParts") != null
    }

    private fun seekPaused(scenario: ActivityScenario<NativePlayerActivity>, position: Long) {
        scenario.onActivity { player(it).pause(); player(it).seekTo(position) }
        waitFor(scenario, "The requested source position must settle", 10_000) {
            player(it).playbackState == Player.STATE_READY && !player(it).playWhenReady &&
                abs(player(it).currentPosition - position) < 150
        }
    }

    private fun waitFor(scenario: ActivityScenario<NativePlayerActivity>, message: String, timeoutMs: Long,
        predicate: (NativePlayerActivity) -> Boolean) = waitUntil(message, timeoutMs) {
        assertNotEquals("The player closed unexpectedly", Lifecycle.State.DESTROYED, scenario.state)
        var matches = false
        scenario.onActivity { matches = predicate(it) }
        matches
    }

    private fun waitUntil(message: String, timeoutMs: Long, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) { if (condition()) return; Thread.sleep(40) }
        assertTrue(message, condition())
    }

    @Suppress("UNCHECKED_CAST") private fun <T> field(activity: NativePlayerActivity, name: String): T =
        NativePlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
    private fun setField(activity: NativePlayerActivity, name: String, value: Any?) =
        NativePlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    private fun player(activity: NativePlayerActivity): Player = field(activity, "player")
    private fun spec(activity: NativePlayerActivity): PlaybackSpec = field(activity, "spec")

    private data class Request(val method: String, val path: String, val body: JSONObject)

    private class Fixture(private val clip: ByteArray, private val single: Boolean, private val denySecond: Boolean,
        detailFailures: Int, progressFailures: Int, private val legacyProgress: Boolean) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
        private val workers = Executors.newFixedThreadPool(6) { task -> Thread(task, "movie-cd-qa").apply { isDaemon = true } }
        private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
        private val records = Collections.synchronizedList(mutableListOf<Request>())
        private val failure = AtomicReference<Throwable?>()
        private val remainingDetailFailures = AtomicInteger(detailFailures)
        private val remainingProgressFailures = AtomicInteger(progressFailures)
        private val progressOverride = AtomicInteger(0)
        private val serverProgress = AtomicReference<JSONObject?>(null)
        private val progressSequence = AtomicInteger(0)
        private val failWrites = AtomicBoolean(false)
        val origin get() = "http://127.0.0.1:${server.localPort}"
        private val listener = thread(name = "movie-cd-loopback", isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); sockets += socket; workers.execute { handle(socket) }
            } catch (_: SocketTimeoutException) {
            } catch (error: SocketException) { if (!server.isClosed) failure.compareAndSet(null, error) }
        }

        fun requests(): List<Request> = synchronized(records) { records.toList() }
        fun count(path: String) = requests().count { it.path == path }
        fun progress() = requests().filter { it.path == "/playback/progress" && it.method == "POST" }
        fun progressReads() = requests().count { it.path == "/playback/progress" && it.method == "GET" }
        fun overrideNextProgress(failRead: Boolean) { progressOverride.set(if (failRead) 2 else 1) }
        fun failProgressWrites() { failWrites.set(true) }
        fun assertHealthy() { failure.get()?.let { throw AssertionError("Synthetic multipart server failed", it) } }

        private fun handle(socket: Socket) {
            var cancellable = false
            try {
                socket.use { connection ->
                    connection.soTimeout = 3_000
                    val input = BufferedInputStream(connection.getInputStream())
                    val first = line(input)?.split(' ') ?: return
                    check(first.size == 3)
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val row = line(input) ?: error("Incomplete test header")
                        if (row.isEmpty()) break
                        val colon = row.indexOf(':'); check(colon > 0 && headers.size < 64)
                        headers[row.substring(0, colon).lowercase()] = row.substring(colon + 1).trim()
                    }
                    val size = headers["content-length"]?.toInt() ?: 0
                    check(size in 0..16_384)
                    val bytes = ByteArray(size)
                    var offset = 0
                    while (offset < size) { val count = input.read(bytes, offset, size - offset); check(count > 0); offset += count }
                    val uri = Uri.parse(first[1])
                    val request = Request(first[0], uri.path.orEmpty(), if (size == 0) JSONObject() else JSONObject(String(bytes, Charsets.UTF_8)))
                    records += request
                    if (request.path == "/stream/$FIRST" || request.path == "/stream/$SECOND") {
                        cancellable = true
                        val expected = if (request.path == "/stream/$FIRST") FIRST_TICKET else SECOND_TICKET
                        check(uri.getQueryParameter("ticket") == expected)
                        video(connection, request.method, headers["range"])
                        return
                    }
                    check(headers["authorization"] == "Bearer $SESSION")
                    check(headers["x-device-id"] == DEVICE)
                    cancellable = request.method == "GET"
                    when (request.path) {
                        "/libraries/$VIEW/movies/$ITEM" -> {
                            if (remainingDetailFailures.getAndUpdate { if (it > 0) it - 1 else 0 } > 0)
                                json(connection, JSONObject().put("detail", "synthetic unavailable"), 503)
                            else json(connection, JSONObject().put("id", ITEM)
                                .put("library_view_id", VIEW).put("view_item_id", VIEW_ITEM).put("parts", parts()))
                        }
                        "/libraries/$VIEW/media_info/$FIRST", "/libraries/$VIEW/media_info/$SECOND",
                        "/libraries/$VIEW/media_info/item/$ITEM" -> json(connection, JSONObject()
                            .put("item", JSONObject().put("id", ITEM).put("library_view_id", VIEW).put("view_item_id", VIEW_ITEM))
                            .put("parts", JSONArray().put(physical(FIRST, 1)).apply { if (!single) put(physical(SECOND, 2)) }))
                        "/playback/decision" -> {
                            val part = request.body.optInt("part_id", FIRST)
                            check(part == FIRST || (!single && part == SECOND))
                            if (part == SECOND && denySecond) json(connection, JSONObject().put("detail", "synthetic denied"), 403)
                            else json(connection, JSONObject().put("decision", "direct_play").put("library_view_id", VIEW)
                                .put("view_item_id", VIEW_ITEM).put("playback_context_token", CONTEXT)
                                .put("selected", JSONObject().put("part_id", part).put("metadata_item_id", ITEM).put("duration_ms", 6_000)))
                        }
                        "/playback/versions" -> json(connection, JSONObject().put("options", JSONArray().put(
                            JSONObject().put("part_id", FIRST).put("metadata_item_id", ITEM).put("resolution_label", "1080p"))))
                        "/stream-ticket/$FIRST", "/stream-ticket/$SECOND" -> {
                            val part = if (request.path.endsWith("/$FIRST")) FIRST else SECOND
                            json(connection, JSONObject().put("ticket", if (part == FIRST) FIRST_TICKET else SECOND_TICKET)
                                .put("library_view_id", VIEW).put("view_item_id", VIEW_ITEM).put("part_id", part))
                        }
                        "/subtitles/$FIRST", "/subtitles/$SECOND" -> json(connection, JSONObject().put("subtitles", JSONArray()))
                        "/playback/progress" -> {
                            val mode = if (request.method == "GET") progressOverride.get() else 0
                            if (mode == 2 || (request.method == "GET" && remainingProgressFailures.getAndUpdate { if (it > 0) it - 1 else 0 } > 0))
                                json(connection, JSONObject().put("detail", "synthetic unavailable"), 503)
                            else if (mode == 1) json(connection, JSONObject().put("items", JSONArray().put(
                                JSONObject().put("metadata_item_id", ITEM).put("part_id", SECOND).put("position_ms", 2_000)
                                    .put("completed", false).put("last_played_at", "2026-11-30T00:00:00Z"))))
                            else if (request.method == "GET" && legacyProgress) json(connection, JSONObject().put(ITEM.toString(),
                                JSONObject().put("part_id", FIRST).put("position_ms", 1_000).put("completed", false)))
                            else if (request.method == "GET") json(connection, JSONObject().put("items", JSONArray().apply {
                                serverProgress.get()?.let { put(JSONObject(it.toString())) }
                            }))
                            else if (failWrites.get()) json(connection, JSONObject().put("detail", "synthetic unavailable"), 503)
                            else {
                                val row = JSONObject().put("metadata_item_id", ITEM).put("library_view_id", VIEW)
                                    .put("view_item_id", VIEW_ITEM).put("part_id", request.body.getInt("part_id"))
                                    .put("position_ms", request.body.optLong("position_ms"))
                                    .put("completed", false).put("last_played_at", "synthetic-${progressSequence.incrementAndGet()}")
                                serverProgress.set(row)
                                json(connection, row)
                            }
                        }
                        "/continue-watching/$ITEM/watch-state" -> json(connection, JSONObject().put("ok", true).put("watched", true))
                        else -> json(connection, JSONObject().put("detail", "not found"), 404)
                    }
                }
            } catch (error: SocketException) {
                if (!cancellable && !server.isClosed) failure.compareAndSet(null, error)
            } catch (error: Throwable) {
                if (!server.isClosed) failure.compareAndSet(null, error)
            } finally { sockets -= socket }
        }

        private fun parts(): JSONArray = JSONArray().put(JSONObject().put("part_id", FIRST).put("part_index", 1))
            .apply { if (!single) put(JSONObject().put("part_id", SECOND).put("part_index", 2)) }
        private fun physical(part: Int, index: Int): JSONObject = JSONObject().put("id", part).put("metadata_item_id", ITEM)
            .put("part_index", index).put("file_path", "/synthetic/movie/CD$index.mp4")

        private fun line(input: BufferedInputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (bytes.size() < 8_192) {
                val next = input.read()
                if (next < 0) return if (bytes.size() == 0) null else error("Incomplete test request")
                if (next == 10) return bytes.toString("US-ASCII").trimEnd('\r')
                bytes.write(next)
            }
            error("Oversized test request")
        }

        private fun json(socket: Socket, value: JSONObject, status: Int = 200) {
            val bytes = value.toString().toByteArray(Charsets.UTF_8)
            socket.getOutputStream().apply {
                write("HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                write(bytes); flush()
            }
        }

        private fun video(socket: Socket, method: String, rangeHeader: String?) {
            val range = rangeHeader?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
            val start = range?.groupValues?.get(1)?.toInt() ?: 0
            val end = range?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(clip.lastIndex) ?: clip.lastIndex
            socket.getOutputStream().apply {
                if (start >= clip.size) {
                    write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${clip.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                } else {
                    check(start >= 0 && end >= start)
                    val partial = if (range == null) "" else "Content-Range: bytes $start-$end/${clip.size}\r\n"
                    write("HTTP/1.1 ${if (range == null) "200 OK" else "206 Partial Content"}\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n${partial}Connection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") write(clip, start, end - start + 1)
                }
                flush()
            }
        }

        override fun close() {
            server.close()
            synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
            listener.join(1_000)
            workers.shutdownNow(); workers.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    private companion object {
        const val ITEM = 11
        const val VIEW = 5
        const val VIEW_ITEM = 17
        const val FIRST = 77
        const val SECOND = 78
        const val DEVICE = "synthetic-multipart-device"
        const val SESSION = "synthetic-multipart-account-token"
        const val FIRST_TICKET = "synthetic-first-ticket"
        const val SECOND_TICKET = "synthetic-second-ticket"
        const val CONTEXT = "synthetic-multipart-context"
    }
}
