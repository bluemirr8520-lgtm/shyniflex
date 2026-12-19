package io.mirr.shynigsy

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.data.SubtitleTrack
import io.mirr.shynigsy.player.NativePlayerActivity
import io.mirr.shynigsy.player.PlaybackEnginePreference
import io.mirr.shynigsy.player.Media3GestureView
import io.mirr.shynigsy.player.mpv.MpvPlayer
import io.mirr.shynigsy.player.subtitles.PlexSubtitleOverlayView
import `is`.xyz.mpv.MPVLib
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Device-only playback against synthetic files and an isolated loopback account. */
@RunWith(AndroidJUnit4::class)
class ExoEmbeddedSubtitlePlaybackTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun subripReselectionKeepsExoAfterExternalAndOff() = verify("subrip", "Embedded SubRip cue")
    @Test fun exoBitmapCaptionUsesItsOwnSubtitleViewWithoutChangingEngine() =
        verify("subrip", "Embedded SubRip cue", bitmapCues = true)
    @Test fun subripPausedSeekStaysInExoAtTheTarget() = verify("subrip", "Embedded SubRip cue", seekOnly = true)
    @Test fun subripPlayingSeekStaysInExoAtTheTarget() = verify("subrip", "Embedded SubRip cue", seekOnly = true, seekWhilePlaying = true)
    @Test fun subripRemoteSeekNearEofRetainsPausedTarget() = verify("subrip", "Embedded SubRip cue", seekOnly = true, seekNearEnd = true)
    @Test fun subripResumeStaysInExoAndRetainsTheCueAfterSeeking() =
        verify("subrip", "Embedded SubRip cue", resumeMs = 600, seekOnly = true)
    @Test fun preloadedSubripResumesInExoWithoutServerVtt() =
        verify("subrip", "Embedded SubRip cue", resumeMs = 600, seekOnly = true, preloaded = true)
    @Test fun manualSwitchKeepsPlayingSubripWithoutServerVtt() =
        verify("subrip", "Embedded SubRip cue", resumeMs = 600, switchFromMpv = true)
    @Test fun manualSwitchKeepsSecondNativeSubripWhenServerListsNoSubtitles() =
        verify("subrip", "Second same-language caption", resumeMs = 600, switchFromMpv = true, unlisted = true)
    @Test fun tvFourKHdrKeepsKoreanSubripAcrossPlayingHandoffAndSeeks() {
        assumeTrue(instrumentation.targetContext.isTelevision())
        verify("subrip", "일반 자막", resumeMs = 1_200, preloaded = true, koreanHdr = true)
    }
    @Test fun tvFourKHdrStartsWithKoreanSubripAtResume() {
        assumeTrue(instrumentation.targetContext.isTelevision())
        verify("subrip", "일반 자막", resumeMs = 3_200, preloaded = true, koreanHdr = true, switchFromMpv = true)
    }
    @Test fun tvRemoteKeepsNonDefaultAudioAndEmbeddedSubripAcrossBothEngines() {
        assumeTrue(instrumentation.targetContext.isTelevision())
        verify("subrip", "Embedded SubRip cue", resumeMs = 1_000, switchFromMpv = true,
            preloaded = true, tvAudioMime = "audio/mp4a-latm")
    }
    @Test fun tvRemoteDecodesSelectedTrueHdAndKeepsSubripAcrossBothEngines() {
        assumeTrue(instrumentation.targetContext.isTelevision())
        verify("subrip", "Embedded SubRip cue", resumeMs = 1_000, switchFromMpv = true,
            preloaded = true, tvAudioMime = "audio/true-hd")
    }
    @Test fun phoneTouchKeepsNonDefaultAudioAndEmbeddedSubripAcrossBothEngines() {
        assumeTrue(!instrumentation.targetContext.isTelevision())
        verify("subrip", "Embedded SubRip cue", resumeMs = 1_000, switchFromMpv = true,
            preloaded = true, tvAudioMime = "audio/mp4a-latm")
    }
    @Test fun phoneTouchDecodesSelectedTrueHdAndKeepsSubripAcrossBothEngines() {
        assumeTrue(!instrumentation.targetContext.isTelevision())
        verify("subrip", "Embedded SubRip cue", resumeMs = 1_000, switchFromMpv = true,
            preloaded = true, tvAudioMime = "audio/true-hd")
    }
    @Test fun unsupportedWebmWebvttReportsCaptionFailureAndKeepsExo() = verify("webvtt", "Embedded WebVTT cue")
    @Test fun mismatchedServerSubtitleMetadataKeepsExoAndReportsTheCaption() = verify("subrip", "Embedded SubRip cue", reportedFormat = "webvtt")
    @Test fun manualInitialUnlistedSubripResumesAndSeeksInExoWithoutServerVtt() =
        verify("subrip", "Embedded SubRip cue", resumeMs = 600, seekOnly = true, unsafeInventory = "missing")
    @Test fun manualInitialMultipleSubripDoesNotSwitchEnginesWhenServerChoiceIsAmbiguous() =
        verify("subrip", "Second same-language caption", resumeMs = 600, unsafeInventory = "multiple")

    private fun verify(format: String, cue: String, reportedFormat: String = format, resumeMs: Long = 0,
        seekOnly: Boolean = false, seekWhilePlaying: Boolean = false, seekNearEnd: Boolean = false,
        switchFromMpv: Boolean = false, unlisted: Boolean = false, unsafeInventory: String? = null,
        preloaded: Boolean = false, bitmapCues: Boolean = false, tvAudioMime: String? = null,
        koreanHdr: Boolean = false) {
        val context = instrumentation.targetContext
        assumeTrue("Only the isolated synthetic QA package may use these fixtures", context.packageName.endsWith(".spoilerqa"))
        assertFalse("Unlock the device before rendering", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val multipleNativeTracks = unlisted || unsafeInventory == "multiple"
        val asset = when {
            koreanHdr -> "hdr-korean-subrip.mkv"
            tvAudioMime == "audio/true-hd" -> "exo-dual-audio-truehd-subrip.mkv"
            tvAudioMime != null -> "exo-dual-audio-subrip.mkv"
            multipleNativeTracks -> "exo-native-multiple-subrip.mkv"
            else -> "exo-embedded-$format.mkv"
        }
        val bytes = instrumentation.context.assets.open("media3/$asset").use { it.readBytes() }
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val keys = listOf("playback_engine", "playback_speed", "resize_mode", "resize_scale", "subtitle_vertical", "picture_settings_v1", "audio_passthrough")
        val old = keys.associateWith { settings.all[it] }
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val oldLast = encrypted.getString("last_server", null)
        val store = SessionStore(context)
        Fixture(bytes, reportedFormat, unlisted, unsafeInventory).use { fixture ->
            try {
                settings.edit().putString("playback_engine", if (switchFromMpv) "mpv" else "exo").putFloat("playback_speed", 1f)
                    .putInt("resize_mode", 0).putFloat("resize_scale", 1f).putBoolean("subtitle_vertical", true)
                    .apply { if (tvAudioMime != null) putBoolean("audio_passthrough", false) }
                    .remove("picture_settings_v1").commit()
                store.save(fixture.origin, "synthetic-exo-token", "fixture")
                val durationMs = if (multipleNativeTracks) 100_000L else 20_000L
                val item = MediaItem(ITEM, VIEW, "Synthetic caption", "movie", durationMs = durationMs,
                    viewItemId = VIEW_ITEM, playbackPartId = PART)
                val spec = PlaybackSpec(item.title, "${fixture.origin}/stream/$PART?ticket=fixture",
                    itemId = ITEM, libraryId = VIEW, partId = PART, viewItemId = VIEW_ITEM, resumeMs = resumeMs,
                    durationMs = durationMs, sessionId = "synthetic-exo-session", progressToken = "synthetic-exo-context",
                    sourceItem = item, subtitles = if (koreanHdr) koreanTracks(fixture.origin)
                    else if (preloaded) listOf(SubtitleTrack(EMBEDDED, "Synthetic embedded",
                        "${fixture.origin}/subtitles/track/$EMBEDDED.vtt?ticket=fixture", "text/vtt",
                        source = "embedded", language = "eng", streamIndex = 2, format = "subrip")) else emptyList(),
                    selectedSubtitleId = when {
                        unlisted || unsafeInventory == "missing" -> null
                        unsafeInventory == "multiple" -> SECOND_EMBEDDED
                        else -> EMBEDDED
                    }, subtitlesPending = !preloaded)
                val intent = Intent(context, NativePlayerActivity::class.java)
                    .putExtra("server", fixture.origin).putExtra("spec", spec.toJson())
                ActivityScenario.launch<NativePlayerActivity>(intent).use { scenario ->
                    scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                    if (koreanHdr) {
                        verifyHdrHandoff(scenario, cue, switchFromMpv, resumeMs)
                        fixture.assertHealthy()
                        assertEquals("Original SRT must not need a server conversion", 0, fixture.serverVttRequests.get())
                        return@use
                    }
                    if (tvAudioMime != null) {
                        verifyTvEngineRoundTrip(scenario, cue, tvAudioMime)
                        fixture.assertHealthy()
                        return@use
                    }
                    if (switchFromMpv) {
                        if (unlisted) {
                            await(scenario, "MPV must expose both original subtitle tracks") { activity ->
                                val mpv = field<Player?>(activity, "player") as? MpvPlayer
                                if (mpv?.playbackState != Player.STATE_READY) return@await false
                                val options = mpv.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                                    .flatMap { group -> (0 until group.length).map { group to it } }
                                if (options.size != 2) return@await false
                                val (group, index) = options.last()
                                mpv.trackSelectionParameters = mpv.trackSelectionParameters.buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                    .setOverrideForType(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, index)).build()
                                true
                            }
                        }
                        // The fixture serves the original MKV and its subtitle metadata, but
                        // returns HTTP 404 for /subtitles/track/{id}.vtt.
                        await(scenario, "The source MPV must display the selected SubRip cue") { activity ->
                            val active = field<Player?>(activity, "player") as? MpvPlayer
                            val selected = active?.playbackState == Player.STATE_READY &&
                                field<Int?>(activity, "embeddedServerSubtitleId") == EMBEDDED.takeUnless { unlisted } &&
                                field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText == cue
                            if (selected) active?.pause()
                            selected
                        }
                        val position = java.util.concurrent.atomic.AtomicLong()
                        scenario.onActivity { activity ->
                            position.set(field<Player>(activity, "player").currentPosition)
                            NativePlayerActivity::class.java.getDeclaredMethod("applyPlaybackEnginePreference",
                                PlaybackEnginePreference::class.java).apply { isAccessible = true }
                                .invoke(activity, PlaybackEnginePreference.EXO)
                        }
                        await(scenario, "Exo must show the paused source caption at the handoff position") { activity ->
                            val active = field<Player?>(activity, "player") as? ExoPlayer
                            active != null && active.playbackState == Player.STATE_READY && !active.playWhenReady &&
                                kotlin.math.abs(active.currentPosition - position.get()) < 500 &&
                                active.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.isSelected } &&
                                field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText == cue
                        }
                        if (unlisted) verifyNativeSubripSkips(scenario)
                        fixture.assertHealthy()
                        return@use
                    }
                    // D_WEBVTT/SUBTITLES is not exposed by Media3's Matroska extractor;
                    // this fixture also refuses the server's extracted VTT fallback.
                    if (format == "webvtt" || reportedFormat != format || unsafeInventory == "multiple") {
                        await(scenario, "Ambiguous server subtitles must not replace the selected Exo engine") { activity ->
                            val active = field<Player?>(activity, "player")
                            active is ExoPlayer && active.playbackState == Player.STATE_READY &&
                                field<Boolean>(activity, "playbackFirstFrameReported") &&
                                (field<String?>(activity, "exoSubtitleUnavailable") != null ||
                                    (format != "webvtt" && field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText == cue))
                        }
                        scenario.onActivity { activity ->
                            val active = field<Player>(activity, "player")
                            assertTrue(active is ExoPlayer)
                            assertFalse(field<Boolean>(activity, "mpvProbePending"))
                            assertEquals("exo", settings.getString("playback_engine", null))
                            if (format == "webvtt") {
                                // Keep the selected embedded row's extraction failure; never
                                // silently replace it with the separately available external SRT.
                                assertEquals(EMBEDDED, field<Int?>(activity, "externalSubtitleId"))
                                assertNull(field<Any?>(activity, "subtitleTimeline"))
                                assertEquals("", field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText)
                                assertTrue(active.currentTracks.groups.none { it.type == C.TRACK_TYPE_TEXT && it.isSelected })
                            }
                            active.pause()
                        }
                        fixture.assertHealthy()
                        return@use
                    }
                    await(scenario, "Exo must decode and display the selected embedded cue") { activity ->
                        val active = field<Player?>(activity, "player")
                        if (active is ExoPlayer) active.volume = 0f
                        val overlay = field<PlexSubtitleOverlayView>(activity, "subtitleOverlay")
                        // Pause well inside the cue rather than at its first decoded
                        // frame, so the MPV handoff is not a frame-boundary test.
                        val matched = active is ExoPlayer && active.currentPosition >= 600 && overlay.subtitleText == cue &&
                            active.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.isSelected }
                        if (matched) active?.pause()
                        matched
                    }
                    scenario.onActivity { activity ->
                        val active = field<Player>(activity, "player")
                        assertNull(active.playerError)
                        assertTrue(field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").appearance.verticalWriting)
                    }
                    if (bitmapCues) {
                        scenario.onActivity { activity ->
                            val original = field<Player>(activity, "player")
                            val image = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
                            val cues = androidx.media3.common.text.CueGroup(listOf(
                                androidx.media3.common.text.Cue.Builder().setBitmap(image).build()), 0)
                            NativePlayerActivity::class.java.getDeclaredMethod("renderEmbeddedCues",
                                androidx.media3.common.text.CueGroup::class.java).apply { isAccessible = true }.invoke(activity, cues)
                            assertSame(original, field<Player>(activity, "player"))
                            assertTrue(original is ExoPlayer)
                            assertEquals(android.view.View.VISIBLE, field<PlayerView>(activity, "playerView").subtitleView!!.visibility)
                            assertEquals(android.view.View.GONE, field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").visibility)
                        }
                        return@use
                    }
                    if (unsafeInventory == "multiple") {
                        verifyNativeSubripSkips(scenario)
                        assertEquals("Native SubRip must not download a server VTT", 0, fixture.serverVttRequests.get())
                        fixture.assertHealthy()
                        return@use
                    }
                    if (seekOnly) {
                        lateinit var initial: ExoPlayer
                        scenario.onActivity {
                            initial = field(it, "player")
                            if (seekWhilePlaying) initial.play()
                            if (seekNearEnd) {
                                val gestures = field<Media3GestureView>(it, "gestures")
                                assertTrue("The remote seek gesture must start", gestures.beginRemoteSeek(true))
                                gestures.previewRemoteSeek(initial.duration - 2)
                                gestures.finishRemoteSeek()
                            } else initial.seekTo(8_000)
                        }
                        await(scenario, "Seeking must retain the Exo instance, target cue and playback intent") {
                            val active = field<Player?>(it, "player")
                            active === initial && initial.playbackState == Player.STATE_READY &&
                                initial.playWhenReady == seekWhilePlaying && !field<Boolean>(it, "playerGestureActive") &&
                                (if (seekNearEnd) initial.currentPosition >= 18_500 else initial.currentPosition in 7_500..9_500) &&
                                field<PlexSubtitleOverlayView>(it, "subtitleOverlay").subtitleText == (if (seekNearEnd) "" else cue)
                        }
                        if (unsafeInventory != null || preloaded || resumeMs > 0) {
                            assertEquals("Native SubRip must not download a server VTT", 0, fixture.serverVttRequests.get())
                            fixture.assertHealthy()
                        }
                        return@use
                    }
                    selectMenu(scenario, "Synthetic external")
                    await(scenario, "The external subtitle selection must replace the embedded caption") {
                        field<Player>(it, "player") is ExoPlayer &&
                            field<PlexSubtitleOverlayView>(it, "subtitleOverlay").subtitleText == EXTERNAL_CUE
                    }
                    selectMenu(scenario, "자막 끄기")
                    await(scenario, "Subtitle off must clear the caption without switching engines") {
                        field<Player>(it, "player") is ExoPlayer &&
                            !field<Boolean>(it, "subtitlesEnabled") &&
                            field<PlexSubtitleOverlayView>(it, "subtitleOverlay").subtitleText.isEmpty()
                    }
                    selectMenu(scenario, "Synthetic embedded")
                    await(scenario, "Reselecting the embedded subtitle must retain Exo and restore its cue") {
                        field<Player>(it, "player") is ExoPlayer &&
                            field<PlexSubtitleOverlayView>(it, "subtitleOverlay").subtitleText == cue
                    }
                    fixture.assertHealthy()
                }
            } finally {
                store.clear(fixture.origin)
                encrypted.edit().apply { if (oldLast == null) remove("last_server") else putString("last_server", oldLast) }.commit()
                settings.edit().apply {
                    old.forEach { (key, value) -> when (value) {
                        null -> remove(key); is Boolean -> putBoolean(key, value); is Int -> putInt(key, value)
                        is Float -> putFloat(key, value); is String -> putString(key, value); is Long -> putLong(key, value)
                    } }
                }.commit()
            }
        }
    }

    private fun koreanTracks(origin: String) = listOf(EMBEDDED, SECOND_EMBEDDED).mapIndexed { index, id ->
        val sdh = index == 1
        SubtitleTrack(id, if (sdh) "한국어 (청각장애인용, SRT)" else "한국어 (SRT)",
            "$origin/subtitles/track/$id.vtt?ticket=fixture", source = "embedded", language = "kor",
            streamIndex = 2 + index, format = "srt", forced = false, sdh = sdh)
    }

    private fun verifyHdrHandoff(scenario: ActivityScenario<NativePlayerActivity>, cue: String,
        startWithMpv: Boolean, resumeMs: Long) {
        fun assertAdvancing(stage: String, mpv: Boolean, near: Long): Long {
            val start = SystemClock.elapsedRealtime()
            var firstPosition = -1L
            var firstCaption = ""
            var position = 0L
            await(scenario, stage) { activity ->
                val active = field<Player?>(activity, "player") ?: return@await false
                if ((mpv && active !is MpvPlayer) || (!mpv && active !is ExoPlayer)) return@await false
                if (!active.isPlaying || active.playerError != null || !field<Boolean>(activity, "playbackFirstFrameReported") ||
                    field<View>(activity, "errorPanel").isShown) return@await false
                val text = field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText
                if (!text.startsWith("$cue ")) return@await false
                val second = text.substringAfterLast(' ').toLongOrNull() ?: return@await false
                position = if (mpv) {
                    if (MPVLib.getPropertyBoolean("vo-configured") != true ||
                        MPVLib.getPropertyBoolean("seeking") == true) return@await false
                    ((MPVLib.getPropertyDouble("time-pos") ?: return@await false) * 1000).toLong()
                } else active.currentPosition
                if (position < near - 350 || position - second * 1000 !in -200L..1250L) return@await false
                if (firstPosition == -1L) {
                    firstPosition = position
                    firstCaption = text
                }
                if (position < firstPosition + 800 || firstCaption == text) return@await false
                val output = if (mpv) {
                    val vo = MPVLib.getPropertyString("current-vo")
                    val hw = MPVLib.getPropertyString("hwdec-current")
                    val gamma = MPVLib.getPropertyString("video-params/gamma")
                    val width = MPVLib.getPropertyInt("video-params/w")
                    "vo=$vo decoder=$hw gamma=$gamma width=$width"
                } else "vo=ExoPlayer"
                Log.i("HdrHandoffQA", "$stage $output start=$firstPosition end=$position elapsedMs=${SystemClock.elapsedRealtime() - start}")
                true
            }
            return position
        }

        if (startWithMpv) {
            assertAdvancing("MPV resume", true, resumeMs)
            return
        }
        val exoStart = assertAdvancing("Exo resume", false, resumeMs)
        selectEngineInSettings(scenario, toExo = false)
        assertAdvancing("MPV switch", true, exoStart)
        scenario.onActivity { field<MpvPlayer>(it, "player").seekTo(11_200) }
        assertAdvancing("MPV forward seek", true, 11_200)
        scenario.onActivity { field<MpvPlayer>(it, "player").seekTo(2_200) }
        val beforeReturn = assertAdvancing("MPV backward seek", true, 2_200)
        assertTrue("Backward seek remained at the previous position", beforeReturn < 10_000)
        selectEngineInSettings(scenario, toExo = true)
        assertAdvancing("Exo return", false, beforeReturn)
    }

    private fun verifyTvEngineRoundTrip(scenario: ActivityScenario<NativePlayerActivity>, cue: String, audioMime: String) {
        var position = 0L
        fun japaneseAudio(player: Player) = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            .firstNotNullOfOrNull { group -> (0 until group.length)
                .firstOrNull { group.getTrackFormat(it).language in setOf("ja", "jpn") }?.let { group to it } }
        await(scenario, "MPV opens the synthetic movie with the original SubRip and two audio tracks") { activity ->
            val active = field<Player?>(activity, "player") as? MpvPlayer ?: return@await false
            if (active.playbackState != Player.STATE_READY || active.currentPosition < 750 ||
                field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText != cue) return@await false
            val (group, index) = japaneseAudio(active) ?: return@await false
            active.pause()
            position = active.currentPosition
            active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).build()
            true
        }
        fun assertPausedHandoff(exo: Boolean) {
            val name = if (exo) "ExoPlayer" else "MPV"
            await(scenario, "$name keeps the chosen audio, caption and paused position without a playback error") { activity ->
                val active = field<Player?>(activity, "player") ?: return@await false
                if (if (exo) active !is ExoPlayer else active !is MpvPlayer) return@await false
                val (group, index) = japaneseAudio(active) ?: return@await false
                active.playbackState == Player.STATE_READY && active.playerError == null && !active.playWhenReady &&
                    field<Boolean>(activity, "playbackFirstFrameReported") && !field<View>(activity, "errorPanel").isShown &&
                    (!exo || field<Boolean>(activity, "exoValidated")) && group.isTrackSelected(index) &&
                    kotlin.math.abs(active.currentPosition - position) < 650 &&
                    field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText == cue
            }
        }
        assertPausedHandoff(false)
        selectEngineInSettings(scenario, toExo = true)
        assertPausedHandoff(true)
        var initialBuffers = 0
        scenario.onActivity { activity ->
            val active = field<ExoPlayer>(activity, "player")
            initialBuffers = active.audioDecoderCounters?.renderedOutputBufferCount ?: 0
            active.volume = 0f
            active.play()
        }
        await(scenario, "Exo decodes the selected $audioMime audio to output buffers during playback") { activity ->
            val active = field<Player?>(activity, "player") as? ExoPlayer ?: return@await false
            val counters = active.audioDecoderCounters ?: return@await false
            counters.ensureUpdated()
            if (active.audioFormat?.sampleMimeType != audioMime || counters.renderedOutputBufferCount <= initialBuffers ||
                active.currentPosition < position + 300) return@await false
            active.pause()
            position = active.currentPosition
            true
        }
        selectEngineInSettings(scenario, toExo = false)
        assertPausedHandoff(false)
    }

    private fun selectEngineInSettings(scenario: ActivityScenario<NativePlayerActivity>, toExo: Boolean) {
        if (!instrumentation.targetContext.isTelevision()) {
            instrumentation.setInTouchMode(true)
            scenario.onActivity { it.findViewById<View>(R.id.player_settings).performClick() }
            val row = onView(androidx.test.espresso.matcher.ViewMatchers.withContentDescription(org.hamcrest.Matchers.startsWith("재생 엔진,")))
                .inRoot(isDialog())
            row.perform(scrollTo())
            // The bottom dialog and its scroller can still be moving after Espresso becomes idle.
            var previous = android.graphics.Rect()
            var stableSince = SystemClock.elapsedRealtime()
            val deadline = stableSince + 3_000
            while (SystemClock.elapsedRealtime() < deadline) {
                val bounds = android.graphics.Rect()
                row.check { view, missing ->
                    if (missing != null) throw missing
                    view.getGlobalVisibleRect(bounds)
                }
                if (bounds.isEmpty || bounds != previous) stableSince = SystemClock.elapsedRealtime()
                if (SystemClock.elapsedRealtime() - stableSince >= 250) break
                previous = bounds
                SystemClock.sleep(40)
            }
            row.perform(click())
            onView(withText(if (toExo) "ExoPlayer" else "MPV")).inRoot(isDialog()).perform(click())
            return
        }
        fun waitForFocus(label: String) {
            val deadline = SystemClock.elapsedRealtime() + 4_000
            var last = ""
            while (SystemClock.elapsedRealtime() < deadline) {
                val root = instrumentation.uiAutomation.rootInActiveWindow
                val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                last = focused?.contentDescription?.toString() ?: focused?.text?.toString().orEmpty()
                focused?.recycle()
                root?.recycle()
                if (last.startsWith(label)) return
                SystemClock.sleep(40)
            }
            fail("Remote focus did not reach $label (last focus: $last)")
        }
        instrumentation.setInTouchMode(false)
        scenario.onActivity { it.findViewById<View>(R.id.player_settings).performClick() }
        waitForFocus("영상 보정")
        listOf("색감 균일화", "어학 학습", "배속", "재생 엔진").forEach { row ->
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            waitForFocus(row)
        }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        // Android's single-choice dialog places list selection on its checked row.
        instrumentation.waitForIdleSync()
        instrumentation.sendKeyDownUpSync(if (toExo) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
    }

    private fun verifyNativeSubripSkips(scenario: ActivityScenario<NativePlayerActivity>) {
        lateinit var exo: ExoPlayer
        lateinit var selectedId: String
        fun selectedTextId(): String? = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { group -> (0 until group.length).filter(group::isTrackSelected).map { group.getTrackFormat(it).id } }
            .singleOrNull()
        scenario.onActivity {
            exo = field(it, "player")
            selectedId = requireNotNull(selectedTextId())
        }
        fun skip(targetMs: Long, playing: Boolean, expectedCue: String) {
            scenario.onActivity { activity ->
                assertSame(exo, field<Player>(activity, "player"))
                exo.playWhenReady = playing
                val gestures = field<Media3GestureView>(activity, "gestures")
                assertTrue("Remote skip must start", gestures.beginRemoteSeek(targetMs > exo.currentPosition))
                gestures.previewRemoteSeek(targetMs)
                gestures.finishRemoteSeek()
            }
            await(scenario, "Remote skip to ${targetMs}ms retains the selected Exo subtitle") { activity ->
                val active = field<Player?>(activity, "player")
                active === exo && exo.playbackState == Player.STATE_READY && exo.playWhenReady == playing &&
                    kotlin.math.abs(exo.currentPosition - targetMs) < 1_000 && selectedTextId() == selectedId &&
                    field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText == expectedCue &&
                    !field<Boolean>(activity, "playerGestureActive")
            }
        }
        // Both destinations fall several clusters after the start of a different
        // caption. The active cue at the original handoff cannot satisfy either.
        skip(95_500, playing = false, expectedCue = "Forward target on second track")
        skip(8_500, playing = true, expectedCue = "Backward target on second track")
        skip(11_600, playing = false, expectedCue = "")
    }

    private fun selectMenu(scenario: ActivityScenario<NativePlayerActivity>, partialLabel: String) {
        scenario.onActivity { activity ->
            field<PlayerView>(activity, "playerView").showController()
            NativePlayerActivity::class.java.getDeclaredMethod("showTracks", Int::class.javaPrimitiveType!!)
                .apply { isAccessible = true }.invoke(activity, C.TRACK_TYPE_TEXT)
        }
        val deadline = SystemClock.elapsedRealtime() + 4_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root != null) {
                val nodes = root.findAccessibilityNodeInfosByText(partialLabel)
                try {
                    val node = nodes.firstOrNull { it.text?.toString()?.contains(partialLabel) == true }
                    if (node != null && (node.performAction(AccessibilityNodeInfo.ACTION_CLICK) ||
                        node.parent?.let { parent -> try { parent.performAction(AccessibilityNodeInfo.ACTION_CLICK) } finally { parent.recycle() } } == true)) return
                } finally { nodes.forEach(AccessibilityNodeInfo::recycle); root.recycle() }
            }
            Thread.sleep(40)
        }
        fail("Could not select synthetic subtitle menu row: $partialLabel")
    }

    private fun await(scenario: ActivityScenario<NativePlayerActivity>, message: String,
        predicate: (NativePlayerActivity) -> Boolean) {
        Log.i("ExoSubtitleQA", "stage=$message")
        val until = SystemClock.elapsedRealtime() + 15_000
        var diagnostics = "no Activity observation"
        while (SystemClock.elapsedRealtime() < until) {
            if (scenario.state == Lifecycle.State.DESTROYED)
                fail("$message; Activity destroyed before success; $diagnostics")
            var matched = false
            scenario.onActivity { activity ->
                matched = predicate(activity)
                val active = field<Player?>(activity, "player")
                val text = field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText
                val tracks = active?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_TEXT }
                    ?.joinToString { group -> (0 until group.length).joinToString { index ->
                        val format = group.getTrackFormat(index)
                        "${format.sampleMimeType}/${format.codecs}:supported=${group.isTrackSupported(index)}:selected=${group.isTrackSelected(index)}"
                    } }.orEmpty()
                // This fixture has no user media: retain only native type/codec/index,
                // never paths, signed URLs, titles or subtitle content from MPV.
                val native = if (active is MpvPlayer) runCatching {
                    val rows = JSONArray(MPVLib.getPropertyString("track-list") ?: "[]")
                    (0 until rows.length()).mapNotNull { i -> rows.optJSONObject(i)?.let { row ->
                        "${row.optString("type")}:${row.optString("codec")}:${row.opt("ff-index")}"
                    } }.joinToString()
                }.getOrDefault("unavailable") else ""
                val cached = field<io.mirr.shynigsy.player.MatroskaSubripSeek?>(activity, "matroskaSubripSeek")
                val cachedCount = cached?.let { cache -> cache.javaClass.getDeclaredField("cues")
                    .apply { isAccessible = true }.get(cache) as Collection<*> }?.size ?: 0
                diagnostics = "cache=$cachedCount selected=${cached?.hasSelectedSubrip}, engine=${active?.javaClass?.simpleName}, state=${active?.playbackState}, " +
                    "playing=${active?.isPlaying}, position=${active?.currentPosition}, error=${active?.playerError?.errorCodeName}, " +
                    "probe=${field<Boolean>(activity, "mpvProbePending")}, exoValidated=${field<Boolean>(activity, "exoValidated")}, " +
                    "text=$text, currentCues=${active?.currentCues?.cues?.map { it.text?.toString() }}, " +
                    "externalId=${field<Int?>(activity, "externalSubtitleId")}, enabled=${field<Boolean>(activity, "subtitlesEnabled")}, " +
                    "textTracks=$tracks, nativeTracks=$native"
            }
            if (matched) { Log.i("ExoSubtitleQA", "passed=$message; $diagnostics"); return }
            Thread.sleep(40)
        }
        fail("$message; $diagnostics")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NativePlayerActivity, name: String): T =
        NativePlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private class Fixture(private val clip: ByteArray, private val format: String,
        private val unlisted: Boolean, private val unsafeInventory: String? = null) : AutoCloseable {
        private val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
        private val workers = Executors.newCachedThreadPool { task -> Thread(task, "exo-caption-http").apply { isDaemon = true } }
        private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
        private val failure = AtomicReference<Throwable?>()
        val serverVttRequests = AtomicInteger()
        val origin get() = "http://127.0.0.1:${listener.localPort}"
        private val thread = thread(name = "exo-caption-accept", isDaemon = true) {
            while (!listener.isClosed) try {
                val socket = listener.accept(); sockets += socket; workers.execute { respond(socket) }
            } catch (_: SocketTimeoutException) { } catch (error: SocketException) {
                if (!listener.isClosed) failure.compareAndSet(null, error)
            }
        }

        fun assertHealthy() { failure.get()?.let { throw AssertionError("Synthetic caption fixture failed", it) } }

        private fun respond(socket: Socket) {
            var media = false
            try { socket.use { connection ->
                connection.soTimeout = 3_000
                val input = BufferedInputStream(connection.getInputStream())
                val request = line(input)?.split(' ') ?: return
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val row = line(input) ?: error("Incomplete request")
                    if (row.isEmpty()) break
                    val split = row.indexOf(':'); check(split > 0 && headers.size < 64)
                    headers[row.substring(0, split).lowercase()] = row.substring(split + 1).trim()
                }
                val length = headers["content-length"]?.toInt() ?: 0
                check(length in 0..65_536); repeat(length) { check(input.read() >= 0) }
                when (Uri.parse(request[1]).path) {
                    "/stream/$PART" -> { media = true; video(connection, request[0], headers["range"]) }
                    "/subtitles/$PART" -> json(connection, subtitleInventory())
                    "/subtitles/raw/$EXTERNAL" -> reply(connection, "application/x-subrip",
                        "1\n00:00:00,000 --> 00:00:20,000\n$EXTERNAL_CUE\n".toByteArray())
                    "/playback/progress" -> json(connection, JSONObject().put("ok", true))
                    else -> {
                        if (Uri.parse(request[1]).path?.startsWith("/subtitles/track/") == true) serverVttRequests.incrementAndGet()
                        reply(connection, "application/json", "{}".toByteArray(), "404 Not Found")
                    }
                }
            } } catch (error: SocketException) {
                if (!media && !listener.isClosed) failure.compareAndSet(null, error)
            } catch (error: Throwable) { if (!listener.isClosed) failure.compareAndSet(null, error) }
            finally { sockets -= socket }
        }

        private fun subtitleInventory(): JSONArray {
            if (unlisted) return JSONArray()
            if (unsafeInventory == "missing") {
                // The server omits the real SubRip and reports an unsupported row.
                // Raw inspection is unsafe; only native original track identity can authorize Exo.
                return JSONArray().put(JSONObject().put("id", 99).put("source", "embedded")
                    .put("format", "pgs").put("stream_index", 9))
            }
            val rows = JSONArray().put(JSONObject().put("id", EMBEDDED).put("source", "embedded").put("format", format)
                .put("stream_index", 2).put("lang_code", "eng").put("label", "Synthetic embedded"))
            if (unsafeInventory == "multiple") rows.put(JSONObject().put("id", SECOND_EMBEDDED)
                .put("source", "embedded").put("format", "subrip").put("stream_index", 3)
                .put("lang_code", "eng").put("label", "Synthetic second embedded"))
            return rows.put(JSONObject().put("id", EXTERNAL).put("source", "external").put("format", "srt")
                .put("lang_code", "eng").put("label", "Synthetic external"))
        }

        private fun video(socket: Socket, method: String, rangeHeader: String?) {
            val range = rangeHeader?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) ?: error("Bad range") }
            val start = range?.groupValues?.get(1)?.toInt() ?: 0
            val end = range?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(clip.lastIndex) ?: clip.lastIndex
            val output = socket.getOutputStream()
            if (start !in clip.indices || end < start) {
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${clip.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); output.flush(); return
            }
            val contentRange = if (range == null) "" else "Content-Range: bytes $start-$end/${clip.size}\r\n"
            output.write("HTTP/1.1 ${if (range == null) "200 OK" else "206 Partial Content"}\r\nContent-Type: video/x-matroska\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n${contentRange}Connection: close\r\n\r\n".toByteArray())
            if (method != "HEAD") output.write(clip, start, end - start + 1)
            output.flush()
        }

        private fun json(socket: Socket, data: Any) = reply(socket, "application/json", data.toString().toByteArray())
        private fun reply(socket: Socket, type: String, data: ByteArray, status: String = "200 OK") {
            socket.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(data); flush()
            }
        }
        private fun line(input: BufferedInputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (bytes.size() < 8_192) {
                val value = input.read()
                if (value < 0) return if (bytes.size() == 0) null else error("Incomplete request")
                if (value == 10) return bytes.toString("US-ASCII").trimEnd('\r')
                bytes.write(value)
            }
            error("Oversized request")
        }
        override fun close() {
            listener.close(); synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
            thread.join(1_000); workers.shutdownNow(); workers.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    private companion object {
        const val ITEM = 11; const val VIEW = 5; const val VIEW_ITEM = 17; const val PART = 77
        const val EMBEDDED = 7; const val EXTERNAL = 8; const val SECOND_EMBEDDED = 9
        const val EXTERNAL_CUE = "External subtitle cue"
    }
}
