package io.mirr.shynigsy.plex

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.mirr.shynigsy.R
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.NativePlayerActivity
import io.mirr.shynigsy.player.PlaybackCompletionSignals
import io.mirr.shynigsy.updates.UpdateCandidate
import io.mirr.shynigsy.updates.UpdateSource
import io.mirr.shynigsy.updates.UpdateViewModel
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** The actual Plex detail controls must open each selected physical file, not the first same-resolution Part. */
@RunWith(AndroidJUnit4::class)
class PlexIndividualFilePlaybackTest {
    @get:Rule val screen = createEmptyComposeRule()

    @Test fun sameResolutionCd2AndCd1OpenIndividuallyAndSelectionSurvivesReturnAndReload() =
        startFreshFiles("mpv")

    @Test fun freshExoFilesStartAtZeroAndRetainTheSelectedPart() = startFreshFiles("exo")

    /** The only way into the synthetic hub is a real stopped timeline with a partial time. */
    @Test fun freshPlaybackRegistersContinueWatchingAndResumesAfterRelaunch() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".debug") || context.packageName.endsWith(".spoilerqa"))
        val sessions = SessionStore(context)
        assertNull("Requires an unused test account store", sessions.loadLast())
        assertNull("No linked Plex account may be active", PlexAccountStore(context).load())
        val preferences = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val saved = HashMap(preferences.all)
        val clip = instrumentation.context.assets.open("media3/gesture-av.mp4").use { it.readBytes() }
        val stopped = AtomicLong()
        val hubReads = AtomicInteger()
        val marked = AtomicInteger()
        val opened = AtomicInteger()
        val native = AtomicReference<NativePlayerActivity?>()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val offline = object : UpdateSource {
            override suspend fun latest(installed: Long): UpdateCandidate? = null
            override suspend fun download(candidate: UpdateCandidate, progress: (Int) -> Unit): File = error("No update")
            override fun verify(file: File, candidate: UpdateCandidate) = error("No update")
        }
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is PlexMainActivity && stage == Stage.PRE_ON_CREATE) {
                // Supply the fake before the launcher's startup check can contact GitHub.
                ViewModelProvider(activity.viewModelStore, object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T =
                        UpdateViewModel(activity.application, offline) as T
                })[UpdateViewModel::class.java]
            }
            if (activity is NativePlayerActivity) {
                if (stage == Stage.RESUMED) native.set(activity)
                if (stage == Stage.DESTROYED) native.compareAndSet(activity, null)
            }
        }
        fun playThenBack(expected: Long, scenario: ActivityScenario<PlexMainActivity>) {
            waitFor("Expected the synthetic video to decode from $expected") {
                var played = false
                instrumentation.runOnMainSync {
                    val activity = native.get() ?: return@runOnMainSync
                    val player = activity.findViewById<PlayerView>(R.id.media_player_view)?.player ?: return@runOnMainSync
                    player.volume = 0f
                    player.playerError?.let { throw AssertionError("Synthetic video failed", it) }
                    if (player.isPlaying && player.videoSize.width > 0 &&
                        player.currentPosition >= expected + (if (expected == 0L) 1_600L else 150L)) {
                        val spec = NativePlayerActivity::class.java.getDeclaredField("spec")
                            .apply { isAccessible = true }.get(activity) as PlaybackSpec
                        assertEquals(51, spec.itemId)
                        assertEquals(71, spec.partId)
                        assertEquals(expected, spec.resumeMs)
                        played = true
                        activity.onBackPressedDispatcher.onBackPressed()
                    }
                }
                played
            }
            waitFor("Back should flush progress and return to the real browser") {
                scenario.state == Lifecycle.State.RESUMED && native.get() == null &&
                    PlaybackCompletionSignals.progressWriters.value == 0 && stopped.get() > 0
            }
        }
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = requireNotNull(request.requestUrl)
                    if (request.getHeader("X-Plex-Token") != TOKEN && url.queryParameter("X-Plex-Token") != TOKEN)
                        return MockResponse().setResponseCode(401)
                    val offset = stopped.get()
                    val row = """{"ratingKey":"51","librarySectionID":"1","type":"movie","title":"Fixture",
                        "duration":6000,"viewOffset":$offset,"Media":[{"id":61,"container":"mp4","videoCodec":"h264",
                        "audioCodec":"aac","Part":[{"id":71,"key":"/library/parts/71/clip.mp4","duration":6000}]}]}"""
                    val data = when (url.encodedPath) {
                        "/library/sections" -> """{"Directory":[{"key":"1","type":"movie","title":"Fixture movies"}]}"""
                        "/library/metadata/51" -> """{"Metadata":[$row]}"""
                        "/hubs/continueWatching" -> {
                            hubReads.incrementAndGet()
                            if (offset == 0L) """{"Metadata":[]}""" else """{"Metadata":[$row]}"""
                        }
                        "/library/parts/71/clip.mp4", "/video/:/transcode/universal/start.mkv" -> {
                            opened.incrementAndGet()
                            return video(clip, request)
                        }
                        "/video/:/transcode/universal/decision" -> """{"generalDecisionCode":1001,"transcodeDecisionCode":1001}"""
                        "/:/scrobble" -> { marked.incrementAndGet(); "{}" }
                        "/:/timeline" -> {
                            val time = url.queryParameter("time")?.toLongOrNull() ?: 0L
                            val duration = url.queryParameter("duration")?.toLongOrNull() ?: 0L
                            if (url.queryParameter("ratingKey") == "51" && url.queryParameter("state") == "stopped" &&
                                url.queryParameter("key") == "/library/metadata/51" && time in 1 until duration &&
                                time * 100 < duration * 95) stopped.set(time)
                            "{}"
                        }
                        else -> """{"Metadata":[]}"""
                    }
                    return MockResponse().setHeader("Content-Type", "application/json")
                        .setBody("""{"MediaContainer":$data}""")
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val address = server.url("/").toString().trimEnd('/')
            monitor.addLifecycleCallback(callback)
            try {
                preferences.edit().putString("playback_engine", "exo").putFloat("playback_speed", 1f)
                    .putBoolean("continuous_playback", false).putBoolean("audio_passthrough", false).commit()
                sessions.save(address, TOKEN, "Fixture")
                ActivityScenario.launch(PlexMainActivity::class.java).use { scenario ->
                    waitFor("The fresh account must have an empty hub") {
                        var ready = false
                        scenario.onActivity {
                            val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                            val home = model.page as? PlexPage.Home
                            ready = home != null && !model.busy && !home.continueLoading && home.ongoing.isEmpty() &&
                                home.continueError == null && hubReads.get() > 0
                        }
                        ready
                    }
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java]
                        .openItem(MediaItem(51, 1, "Fixture", "movie", durationMs = 6_000)) }
                    waitFor("The movie must load before Play") {
                        var ready = false
                        scenario.onActivity {
                            val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                            ready = !model.busy && (model.page as? PlexPage.Detail)?.item?.playbackPartId == 71
                        }
                        ready
                    }
                    screen.onNodeWithTag("compact-detail-play").performScrollTo().performClick()
                    playThenBack(0L, scenario)
                }
                val offset = stopped.get()
                assertTrue("The stopped timeline must reflect real playback", offset in 1_000L..5_699L)
                assertEquals(0, marked.get())
                val priorReads = hubReads.get()
                val priorOpens = opened.get()
                ActivityScenario.launch(PlexMainActivity::class.java).use { scenario ->
                    waitFor("A new launch must fetch the server's partial position") {
                        var ready = false
                        scenario.onActivity {
                            val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                            val item = (model.page as? PlexPage.Home)?.ongoing?.singleOrNull()
                            ready = !model.busy && item?.id == 51 && !item.watched && item.resumeMs == offset &&
                                hubReads.get() > priorReads
                        }
                        ready
                    }
                    val tile = hasTestTag("tv-media-1-51") and hasAnyAncestor(hasTestTag("home-continue-row"))
                    screen.onNode(tile).performScrollTo().assertIsDisplayed().performClick()
                    playThenBack(offset, scenario)
                    assertTrue("Resume must reopen the actual video", opened.get() > priorOpens)
                    assertEquals(0, marked.get())
                }
            } finally {
                monitor.removeLifecycleCallback(callback)
                instrumentation.runOnMainSync { native.get()?.let { if (!it.isFinishing && !it.isDestroyed) it.finish() } }
                sessions.clear(address)
                restore(preferences, saved)
            }
        }
    }

    private fun startFreshFiles(engine: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".debug") || context.packageName.endsWith(".spoilerqa"))
        val sessions = SessionStore(context)
        assertNull("Use a clean isolated fixture installation", sessions.loadLast())
        val preferences = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val saved = HashMap(preferences.all)
        val clip = instrumentation.context.assets.open("media3/gesture-av.mp4").use { it.readBytes() }
        val opened = ConcurrentLinkedQueue<Int>()
        val native = AtomicReference<NativePlayerActivity?>()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is NativePlayerActivity) {
                if (stage == Stage.RESUMED) native.set(activity)
                if (stage == Stage.DESTROYED) native.compareAndSet(activity, null)
            }
        }
        monitor.addLifecycleCallback(callback)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (request.getHeader("X-Plex-Token") != TOKEN && request.requestUrl?.queryParameter("X-Plex-Token") != TOKEN)
                        return MockResponse().setResponseCode(401)
                    val part = Regex("/library/parts/(11|12)/clip.mp4").matchEntire(path)?.groupValues?.get(1)?.toInt()
                    if (part != null) {
                        opened += part
                        return video(clip, request)
                    }
                    val container = when (path) {
                        "/library/sections" -> """{"Directory":[{"key":"1","type":"movie","title":"Synthetic files"}]}"""
                        "/library/metadata/1", "/library/sections/1/all" -> """{"Metadata":[$METADATA]}"""
                        else -> "{}"
                    }
                    return MockResponse().setHeader("Content-Type", "application/json")
                        .setBody("""{"MediaContainer":$container}""")
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val address = server.url("/").toString().trimEnd('/')
            try {
                preferences.edit().putString("playback_engine", engine).putFloat("playback_speed", 1f)
                    .remove("picture_settings_v1").putBoolean("picture_smooth_playback_migrated_v1", true)
                    .putBoolean("continuous_playback", false).putBoolean("audio_passthrough", false).commit()
                ActivityScenario.launch(PlexMainActivity::class.java).use { scenario ->
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java].connect(address, TOKEN) }
                    waitFor("Synthetic Plex connection opens") {
                        var ready = false
                        scenario.onActivity { val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                            ready = model.page is PlexPage.Home && !model.busy }
                        ready
                    }
                    scenario.onActivity { ViewModelProvider(it)[PlexBrowseModel::class.java]
                        .openItem(MediaItem(1, 1, "Synthetic movie", "movie", durationMs = 12_000)) }
                    awaitDetail(scenario)
                    for (partId in listOf(12, 11)) {
                        if (screen.onAllNodesWithTag("compact-detail-file-choice").fetchSemanticsNodes().isNotEmpty())
                            screen.onNodeWithTag("compact-detail-file-choice").performScrollTo().performClick()
                        screen.onNodeWithTag("individual-file-$partId").performScrollTo().performClick()
                        scenario.onActivity { assertEquals(partId,
                            (ViewModelProvider(it)[PlexBrowseModel::class.java].page as PlexPage.Detail).selectedPartId) }
                        opened.clear()
                        val button = screen.onNodeWithTag("compact-detail-play").performScrollTo()
                        val clickAt = android.os.SystemClock.elapsedRealtime()
                        button.performClick()
                        waitFor("The selected CD$partId must decode a real video frame") {
                            var ready = false
                            instrumentation.runOnMainSync {
                                native.get()?.let { activity ->
                                    val active = activity.findViewById<PlayerView>(R.id.media_player_view)?.player
                                    active?.volume = 0f
                                    val firstFrame = NativePlayerActivity::class.java.getDeclaredField("playbackFirstFrameReported")
                                        .apply { isAccessible = true }.getBoolean(activity)
                                    ready = active?.playbackState == Player.STATE_READY && active.videoSize.width > 0 && firstFrame
                                    if (ready) {
                                        active!!.pause()
                                        val spec = NativePlayerActivity::class.java.getDeclaredField("spec")
                                            .apply { isAccessible = true }.get(activity) as PlaybackSpec
                                        assertEquals(partId, spec.partId)
                                        assertEquals(0L, spec.resumeMs)
                                        assertEquals(engine == "exo", active is androidx.media3.exoplayer.ExoPlayer)
                                        android.util.Log.i("PlexStartTest", "engine=$engine part=$partId clickToObservedMs=" +
                                            (android.os.SystemClock.elapsedRealtime() - clickAt))
                                        assertTrue(spec.url.contains("/library/parts/$partId/clip.mp4"))
                                    }
                                    active?.playerError?.let { throw AssertionError("Selected file failed to play", it) }
                                }
                            }
                            ready
                        }
                        assertTrue("The selected file URL must be requested", partId in opened)
                        assertTrue("No sibling file may substitute for the selection", opened.all { it == partId })
                        instrumentation.runOnMainSync { requireNotNull(native.get()).onBackPressedDispatcher.onBackPressed() }
                        waitFor("The actual list resumes after Back") { scenario.state == Lifecycle.State.RESUMED && native.get() == null }
                        awaitDetail(scenario)
                        scenario.onActivity {
                            val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
                            assertEquals(partId, (model.page as PlexPage.Detail).selectedPartId)
                            model.reload()
                        }
                        awaitDetail(scenario)
                        scenario.onActivity { assertEquals("Reload must retain the chosen same-resolution file", partId,
                            (ViewModelProvider(it)[PlexBrowseModel::class.java].page as PlexPage.Detail).selectedPartId) }
                    }
                }
            } finally {
                monitor.removeLifecycleCallback(callback)
                instrumentation.runOnMainSync { native.get()?.let { if (!it.isFinishing && !it.isDestroyed) it.finish() } }
                sessions.clear(address)
                restore(preferences, saved)
            }
        }
    }

    private fun awaitDetail(scenario: ActivityScenario<PlexMainActivity>) = waitFor("Both physical files must appear in the actual detail model") {
        var ready = false
        scenario.onActivity { val model = ViewModelProvider(it)[PlexBrowseModel::class.java]
            ready = (model.page as? PlexPage.Detail)?.versions?.map { file -> file.partId } == listOf(11, 12) && !model.busy }
        ready
    }

    private fun video(bytes: ByteArray, request: RecordedRequest): MockResponse {
        val offset = request.getHeader("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull()
        if (offset != null && offset !in bytes.indices) return MockResponse().setResponseCode(416)
        return MockResponse().setHeader("Content-Type", "video/mp4").setHeader("Accept-Ranges", "bytes").apply {
            if (offset != null) setResponseCode(206).setHeader("Content-Range", "bytes $offset-${bytes.lastIndex}/${bytes.size}")
            setBody(Buffer().write(bytes, offset ?: 0, bytes.size - (offset ?: 0)))
        }
    }

    private fun restore(preferences: SharedPreferences, saved: Map<String, *>) {
        preferences.edit().clear().apply { for ((key, value) in saved) when (value) {
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
            is Float -> putFloat(key, value)
            is String -> putString(key, value)
            is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
        } }.commit()
    }

    private fun waitFor(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 25_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        fail(message)
    }

    private companion object {
        const val TOKEN = "synthetic-individual-files-token"
        val METADATA = """{"ratingKey":"1","librarySectionID":"1","type":"movie","title":"Synthetic movie","duration":12000,
            "Media":[{"container":"mp4","videoCodec":"h264","audioCodec":"aac","videoResolution":"1080","width":1920,"height":1080,
            "Part":[{"id":11,"key":"/library/parts/11/clip.mp4","file":"/synthetic/movie/Movie - CD1.mp4","duration":6000},
                    {"id":12,"key":"/library/parts/12/clip.mp4","file":"/synthetic/movie/Movie - CD2.mp4","duration":6000}]}]}"""
    }
}
