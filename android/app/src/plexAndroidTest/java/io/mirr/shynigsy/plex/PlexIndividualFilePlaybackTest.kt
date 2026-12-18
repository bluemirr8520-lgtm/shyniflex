package io.mirr.shynigsy.plex

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

/** The actual Plex detail controls must open each selected physical file, not the first same-resolution Part. */
@RunWith(AndroidJUnit4::class)
class PlexIndividualFilePlaybackTest {
    @get:Rule val screen = createEmptyComposeRule()

    @Test fun sameResolutionCd2AndCd1OpenIndividuallyAndSelectionSurvivesReturnAndReload() =
        startFreshFiles("mpv")

    @Test fun freshExoFilesStartAtZeroAndRetainTheSelectedPart() = startFreshFiles("exo")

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
