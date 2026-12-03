package io.mirr.shynigsy.plex

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.view.WindowManager
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.PlexClient
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.encodePictureSettings
import io.mirr.shynigsy.player.NativePlayerActivity
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A Plex protocol fixture, deliberately separate from Shyni's EVENT HLS API. */
@RunWith(AndroidJUnit4::class)
class PlexExoConversionPlaybackTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun convertedMkvResumesSeeksAndReportsSourceTimeInExo() = verifyConversion(false)

    @Test fun disablingColorEffectsRenewsPlexAtTheSourcePositionAndPause() = verifyConversion(true)

    @Test fun renewalKeepsAnExplicitTargetWhenTheOldDecoderShowsAnotherPosition() = verifyConversion(false, true)

    private fun verifyConversion(disableColorEffects: Boolean, explicitRenewal: Boolean = false) {
        val context = instrumentation.targetContext
        assumeTrue("Use only the isolated QA package", context.packageName.endsWith(".spoilerqa"))
        assertFalse((context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val savedSettings = settings.all.toMap()
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val savedLast = encrypted.getString("last_server", null)
        val store = SessionStore(context)
        val media = instrumentation.context.assets.open("media3/exo-embedded-subrip.mkv").use { it.readBytes() }
        val firstStream = CountDownLatch(1)
        val releaseStream = CountDownLatch(1)
        val firstFrame = AtomicBoolean()
        val failure = AtomicReference<Throwable?>()
        val offsets = CopyOnWriteArrayList<String>()
        val decisions = CopyOnWriteArrayList<String>()
        val reports = CopyOnWriteArrayList<Pair<Long, Long>>()
        val sessions = CopyOnWriteArrayList<String>()
        val closedSessions = CopyOnWriteArrayList<String>()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = try {
                    val url = requireNotNull(request.requestUrl)
                    val path = url.encodedPath
                    val stream = path == "/video/:/transcode/universal/start.mkv"
                    check((if (stream) url.queryParameter("X-Plex-Token") else request.getHeader("X-Plex-Token")) == TOKEN)
                    when (path) {
                        "/library/metadata/$ITEM" -> json("""{"Metadata":[$METADATA]}""")
                        "/video/:/transcode/universal/decision" -> {
                            check(url.queryParameter("videoResolution") == "854x480")
                            check(url.queryParameter("X-Plex-Session-Identifier") == PLAYER_SESSION)
                            decisions += requireNotNull(url.queryParameter("offset"))
                            json("""{"generalDecisionCode":1001,"transcodeDecisionCode":1001}""")
                        }
                        "/video/:/transcode/universal/start.mkv" -> {
                            offsets += requireNotNull(url.queryParameter("offset"))
                            sessions += requireNotNull(url.queryParameter("transcodeSessionId"))
                            firstStream.countDown()
                            check(releaseStream.await(20, TimeUnit.SECONDS))
                            val start = request.getHeader("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                            if (start !in media.indices) MockResponse().setResponseCode(416)
                            else MockResponse().setHeader("Content-Type", "video/x-matroska")
                                .setHeader("Accept-Ranges", "bytes").apply {
                                    if (request.getHeader("Range") != null) setResponseCode(206)
                                        .setHeader("Content-Range", "bytes $start-${media.lastIndex}/${media.size}")
                                }.setBody(Buffer().write(media, start, media.size - start))
                        }
                        "/:/timeline" -> {
                            check(url.queryParameter("ratingKey") == ITEM.toString())
                            reports += requireNotNull(url.queryParameter("time")).toLong() to requireNotNull(url.queryParameter("duration")).toLong()
                            json("{}")
                        }
                        "/video/:/transcode/universal/stop" -> {
                            closedSessions += requireNotNull(url.queryParameter("transcodeSessionId"))
                            json("{}")
                        }
                        else -> json("{}")
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                    MockResponse().setResponseCode(500)
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val origin = server.url("/").toString().trimEnd('/')
            try {
                settings.edit().putString("playback_engine", "exo").putFloat("playback_speed", 1f)
                    .putBoolean("continuous_playback", false).putBoolean("language_study_auto_open", false)
                    .putInt("resize_mode", 0).putFloat("resize_scale", 1f).apply {
                        if (disableColorEffects) putString("picture_settings_v1", encodePictureSettings(PictureSettings(brightness = 8)))
                        else remove("picture_settings_v1")
                    }.commit()
                store.save(origin, TOKEN, "Plex 변환 합성 검사")
                val item = MediaItem(ITEM, VIEW, "Plex 변환 합성 회차", "episode", durationMs = DURATION,
                    playbackPartId = PART, viewItemId = ITEM)
                val original = PlaybackSpec(item.title, "$origin/library/parts/$PART/file.mkv", itemId = ITEM,
                    libraryId = VIEW, partId = PART, viewItemId = ITEM, durationMs = DURATION, sessionId = PLAYER_SESSION,
                    sourceItem = item, selectedAudioStreamIndex = 1)
                val spec = runBlocking { PlexClient(origin, TOKEN, "synthetic-plex-conversion")
                    .convertPlayback(original, 480, ORIGIN, 1, null) }
                assertEquals(ORIGIN, spec.streamStartPositionMs)
                val intent = Intent(context, NativePlayerActivity::class.java)
                    .putExtra("server", origin).putExtra("spec", spec.toJson())
                ActivityScenario.launch<NativePlayerActivity>(intent).use { scenario ->
                    assertTrue(firstStream.await(12, TimeUnit.SECONDS))
                    scenario.onActivity { activity ->
                        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        val player = field<Player>(activity, "player")
                        assertTrue(player is ExoPlayer)
                        assertFalse(field<Boolean>(activity, "mpvProbePending"))
                        player.volume = 0f
                        player.addListener(object : Player.Listener {
                            override fun onRenderedFirstFrame() { firstFrame.set(true) }
                        })
                    }
                    releaseStream.countDown()
                    await(scenario, "Converted MKV must render in Exo at the source offset") { activity ->
                        val player = field<Player?>(activity, "player")
                        firstFrame.get() && player is ExoPlayer && player.isPlaying &&
                            (player.videoSize.width > 0 || (player.videoFormat?.width ?: 0) > 0) &&
                            player.currentPosition in (ORIGIN + 250)..(ORIGIN + 8_000)
                    }
                    lateinit var initial: Player
                    scenario.onActivity { activity ->
                        initial = field(activity, "player")
                        initial.pause()
                        assertEquals(DURATION, initial.duration)
                        assertNull(initial.playerError)
                        postProgress(activity)
                    }
                    waitUntil("Plex timeline must receive the source offset before a seek") {
                        reports.any { it.first in ORIGIN..(ORIGIN + 8_000) && it.second == DURATION }
                    }
                    scenario.onActivity { field<Player>(it, "player").seekTo(TARGET) }
                    await(scenario, "A source seek must reopen Plex conversion and retain Exo/pause") { activity ->
                        val player = field<Player?>(activity, "player")
                        player is ExoPlayer && player !== initial && player.playbackState == Player.STATE_READY &&
                            !player.playWhenReady && kotlin.math.abs(player.currentPosition - TARGET) < 400
                    }
                    scenario.onActivity { activity ->
                        val player = field<Player>(activity, "player")
                        assertEquals(DURATION, player.duration)
                        assertEquals(TARGET, field<PlaybackSpec>(activity, "spec").streamStartPositionMs)
                        assertEquals(PLAYER_SESSION, field<PlaybackSpec>(activity, "spec").sessionId)
                        assertEquals("exo", settings.getString("playback_engine", null))
                        postProgress(activity)
                        player.play()
                    }
                    await(scenario, "Replacement MKV must advance from the original target") { activity ->
                        val player = field<Player?>(activity, "player")
                        player is ExoPlayer && player.isPlaying && player.currentPosition in (TARGET + 250)..(TARGET + 8_000)
                    }
                    scenario.onActivity { field<Player>(it, "player").pause(); postProgress(it) }
                    waitUntil("Plex timeline must save the source seek position") {
                        reports.any { it.first in TARGET..(TARGET + 8_000) && it.second == DURATION }
                    }
                    assertEquals(setOf("30", "60"), offsets.map { it.toDouble().toLong().toString() }.toSet())
                    assertEquals(listOf("30", "60"), decisions.map { it.toDouble().toLong().toString() })
                    waitUntil("The prior Plex encoder must be stopped") { sessions.first() in closedSessions }
                    if (explicitRenewal) {
                        val requestedPosition = 72_000L
                        lateinit var oldPlayer: Player
                        scenario.onActivity { activity ->
                            oldPlayer = field(activity, "player")
                            assertTrue(kotlin.math.abs(oldPlayer.currentPosition - requestedPosition) > 3_000)
                            NativePlayerActivity::class.java.getDeclaredMethod("refreshTicketAndRestart",
                                Boolean::class.javaPrimitiveType, Long::class.javaObjectType)
                                .apply { isAccessible = true }.invoke(activity, false, requestedPosition)
                        }
                        await(scenario, "Renewal must use the explicit source target, not the old decoder position") { activity ->
                            val active = field<Player?>(activity, "player")
                            active is ExoPlayer && active !== oldPlayer && active.playbackState == Player.STATE_READY &&
                                !active.playWhenReady && kotlin.math.abs(active.currentPosition - requestedPosition) < 400 &&
                                field<PlaybackSpec>(activity, "spec").resumeMs == requestedPosition
                        }
                        assertEquals(72.0, decisions.last().toDouble(), 0.002)
                        waitUntil("The paused handoff must save the requested source position") {
                            reports.any { it.first == requestedPosition && it.second == DURATION }
                        }
                    }
                    if (disableColorEffects) {
                        lateinit var corrected: Player
                        var sourcePosition = 0L
                        var previousTransport: String? = null
                        scenario.onActivity { activity ->
                            corrected = field(activity, "player")
                            corrected.pause()
                            sourcePosition = corrected.currentPosition
                            assertNotNull(field<ExoPlayer?>(activity, "exoPictureOwner"))
                            NativePlayerActivity::class.java.getDeclaredField("speed").apply { isAccessible = true }.setFloat(activity, 1.25f)
                            corrected.setPlaybackSpeed(1.25f)
                            previousTransport = sessions.last()
                            NativePlayerActivity::class.java.getDeclaredField("pictureSettings")
                                .apply { isAccessible = true }.set(activity, PictureSettings())
                            settings.edit().putString("picture_settings_v1", encodePictureSettings(PictureSettings())).commit()
                            NativePlayerActivity::class.java.getDeclaredMethod("applyPictureToPlayer")
                                .apply { isAccessible = true }.invoke(activity)
                        }
                        await(scenario, "Disabling effects must retain Exo, pause, speed and the original clock") { activity ->
                            val active = field<Player?>(activity, "player")
                            active is ExoPlayer && active !== corrected && active.playbackState == Player.STATE_READY &&
                                !active.playWhenReady && kotlin.math.abs(active.currentPosition - sourcePosition) < 400 &&
                                active.duration == DURATION && active.playbackParameters.speed == 1.25f &&
                                field<ExoPlayer?>(activity, "exoPictureOwner") == null &&
                                field<Boolean>(activity, "playbackFirstFrameReported")
                        }
                        scenario.onActivity { activity ->
                            // Pausing and changing speed can settle the source clock one
                            // millisecond later. Keep the same 2 ms precision as the
                            // converter request below, not the wider render tolerance.
                            assertTrue("Conversion start must preserve the paused source clock to millisecond precision",
                                kotlin.math.abs(sourcePosition - field<PlaybackSpec>(activity, "spec").streamStartPositionMs) <= 2L)
                            assertEquals("exo", settings.getString("playback_engine", null))
                            assertNotEquals(previousTransport, sessions.last())
                            assertEquals(sourcePosition / 1000.0, decisions.last().toDouble(), 0.002)
                            field<Player>(activity, "player").play()
                        }
                        await(scenario, "Direct output must resume from that same conversion source position") { activity ->
                            val active = field<Player?>(activity, "player")
                            active is ExoPlayer && active.isPlaying && active.currentPosition > sourcePosition + 200
                        }
                        waitUntil("The superseded Plex encoder must retire without stopping the new one") {
                            previousTransport in closedSessions && sessions.last() !in closedSessions
                        }
                    }
                    failure.get()?.let { throw AssertionError("Plex conversion fixture failed", it) }
                }
            } finally {
                releaseStream.countDown(); store.clear(origin)
                encrypted.edit().apply { if (savedLast == null) remove("last_server") else putString("last_server", savedLast) }.commit()
                settings.edit().clear().apply { savedSettings.forEach { (key, value) -> when (value) {
                    is String -> putString(key, value); is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value); is Long -> putLong(key, value); is Float -> putFloat(key, value)
                    is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
                    else -> Unit
                } } }.commit()
            }
        }
    }

    private fun postProgress(activity: NativePlayerActivity) {
        NativePlayerActivity::class.java.getDeclaredMethod("enqueueProgress", String::class.java)
            .apply { isAccessible = true }.invoke(activity, "paused")
    }
    private fun await(scenario: ActivityScenario<NativePlayerActivity>, message: String, predicate: (NativePlayerActivity) -> Boolean) =
        waitUntil(message) { var matched = false; scenario.onActivity { matched = predicate(it) }; matched }
    private fun waitUntil(message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) { if (predicate()) return; Thread.sleep(40) }
        fail(message)
    }
    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NativePlayerActivity, name: String): T =
        NativePlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
    private fun json(container: String) = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("{\"MediaContainer\":$container}")

    private companion object {
        const val ITEM = 31; const val VIEW = 1; const val PART = 41
        const val ORIGIN = 30_000L; const val TARGET = 60_000L; const val DURATION = 100_000L
        const val TOKEN = "synthetic-plex-conversion-token"
        const val PLAYER_SESSION = "synthetic-plex-conversion-session"
        val METADATA = """{"ratingKey":"31","key":"/library/metadata/31","librarySectionID":"1","type":"episode","title":"Plex synthetic",
            "duration":100000,"Media":[{"id":1,"container":"mkv","videoCodec":"h264","audioCodec":"aac","width":320,"height":180,"duration":100000,
            "Part":[{"id":41,"key":"/library/parts/41/file.mkv","duration":100000,"container":"mkv",
            "Stream":[{"id":501,"streamType":1,"index":0,"codec":"h264"},{"id":502,"streamType":2,"index":1,"codec":"aac","selected":true,"languageCode":"eng"}]}]}]}"""
    }
}
