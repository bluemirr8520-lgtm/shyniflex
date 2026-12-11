package io.mirr.shynigsy.player

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.ListView
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.data.SubtitleTrack
import io.mirr.shynigsy.player.mpv.MpvPlayer
import io.mirr.shynigsy.player.subtitles.PlexSubtitleOverlayView
import `is`.xyz.mpv.MPVLib
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sqrt

/** Decodes synthetic video through the real player Activity; never opens an account or remote server. */
@RunWith(AndroidJUnit4::class)
class PicturePlaybackRegressionTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun darkNoiseDisableReturnsToDirectExoAndPreservesPausedPlayback() =
        withFixture(PictureSettings(darkNoise = 1)) { fixture, settings ->
            launch(fixture, withCaption = true).use { scenario ->
                awaitVisibleAndPause(scenario, useExo = true)
                awaitSyntheticCaption(scenario)
                val before = pictureState(scenario)
                pictureActions(scenario, "picture-dark-noise", "picture-dark-noise-0")
                awaitPictureTransition(scenario, before, PictureSettings(), replaced = true, settings)
                assertRenderedColor(scenario)
            }
        }

    @Test fun firstBrightPresetEnablesVisibleExoEffectsAndPreservesPausedPlayback() = withFixture { fixture, settings ->
        launch(fixture).use { scenario ->
            awaitVisibleAndPause(scenario, useExo = true)
            assertRenderedColor(scenario)
            val originalFrame = awaitFrame(scenario, "The original Exo frame must be visible") { it.coloredSamples > 15 }
            var oldPosition = 0L
            lateinit var oldPlayer: Player
            scenario.onActivity { activity ->
                oldPlayer = field(activity, "player")
                oldPosition = oldPlayer.currentPosition
                assertFalse(oldPlayer.playWhenReady)
                assertEquals(SPEED, oldPlayer.playbackParameters.speed, 0.001f)
                NativePlayerActivity::class.java.getDeclaredMethod("showPictureSettings")
                    .apply { isAccessible = true }.invoke(activity)
                val dialog = field<PictureSettingsDialog>(activity, "pictureDialog").dialog
                assertTrue(dialog.window!!.decorView.findViewWithTag<View>("picture-presets").performClick())
                assertTrue(dialog.window!!.decorView.findViewWithTag<View>("picture-lg-lg_bright_room").performClick())
                assertTrue(dialog.window!!.decorView.findViewWithTag<View>("picture-close").performClick())
            }
            waitFor(scenario, "The first preset must prepare a corrected Exo renderer with visible video") { activity ->
                val active = field<Player?>(activity, "player")
                active is ExoPlayer && active !== oldPlayer && active.playbackState == Player.STATE_READY &&
                    field<Boolean>(activity, "playbackFirstFrameReported") && field<Boolean>(activity, "exoValidated")
            }
            scenario.onActivity { activity ->
                val active = field<Player>(activity, "player")
                assertNotSame(oldPlayer, active)
                assertFalse("Changing the picture must not resume a paused film", active.playWhenReady)
                assertTrue("The source position must survive engine replacement", abs(active.currentPosition - oldPosition) < 800)
                assertEquals(SPEED, active.playbackParameters.speed, 0.001f)
                assertEquals("exo", settings.getString("playback_engine", null))
                assertEquals(BRIGHT, PicturePresetStore(settings).readCurrent())
                assertEquals(PART, field<PlaybackSpec>(activity, "spec").partId)
                assertEquals(BRIGHT, field<PictureSettings>(activity, "pictureSettings"))
            }
            awaitFrame(scenario, "Brightness must change the paused video pixels, not only the saved setting") {
                it.coloredSamples > 15 && it.meanLuma > originalFrame.meanLuma + 3
            }
            scenario.onActivity { field<Player>(it, "player").play() }
            waitFor(scenario, "Playback must continue from the preserved position after applying the preset") {
                val active = field<Player>(it, "player")
                active is ExoPlayer && active.isPlaying && active.currentPosition >= oldPosition + 150
            }
            scenario.onActivity { field<Player>(it, "player").pause() }
        }
    }

    @Test fun savedCorrectionStartsInVisibleExoAndSurvivesRecreation() = withFixture(BRIGHT) { fixture, settings ->
        launch(fixture).use { scenario ->
            assertTrue("The requested renderer must request the fixture", fixture.streamRequested.await(10, TimeUnit.SECONDS))
            awaitVisibleAndPause(scenario, useExo = true)
            var position = 0L
            scenario.onActivity { activity ->
                position = field<Player>(activity, "player").currentPosition
                assertEquals("exo", settings.getString("playback_engine", null))
                assertEquals(BRIGHT, field<PictureSettings>(activity, "pictureSettings"))
            }
            assertRenderedColor(scenario)
            scenario.recreate()
            awaitVisibleAndPause(scenario, useExo = true, pauseWhenReady = false)
            scenario.onActivity { activity ->
                val active = field<Player>(activity, "player")
                assertFalse(active.playWhenReady)
                assertTrue(abs(active.currentPosition - position) < 800)
                assertEquals(SPEED, active.playbackParameters.speed, .001f)
                assertEquals(BRIGHT, field<PictureSettings>(activity, "pictureSettings"))
                assertEquals(BRIGHT, PicturePresetStore(settings).readCurrent())
            }
            assertRenderedColor(scenario)
        }
        // A newly opened neutral source must use the unchanged saved engine preference.
        PicturePresetStore(settings).writeCurrent(PictureSettings())
        launch(fixture).use { scenario ->
            awaitVisibleAndPause(scenario, useExo = true)
            scenario.onActivity { activity ->
                assertEquals(PictureSettings(), field<PictureSettings>(activity, "pictureSettings"))
                assertEquals("exo", settings.getString("playback_engine", null))
                assertNull(field<Player>(activity, "player").playerError)
            }
            assertRenderedColor(scenario)
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun engineMenuImmediatelySwitchesBothWaysAndKeepsPositionPauseSpeedAndSavedPresets() = withFixture(BRIGHT) { fixture, settings ->
        val preset = PicturePresetStore(settings).save("엔진 전환 검사", BRIGHT)
        settings.edit().putString("playback_engine", "mpv").commit()
        launch(fixture).use { scenario ->
            awaitVisibleAndPause(scenario, useExo = false)
            var pausedPosition = 0L
            var previous: Player? = null
            scenario.onActivity { activity ->
                previous = field(activity, "player")
                pausedPosition = previous!!.currentPosition
                assertEquals(SPEED, previous!!.playbackParameters.speed, 0.001f)
                assertPictureProperties(BRIGHT)
            }
            selectEngine(scenario, PlaybackEnginePreference.EXO)
            awaitVisibleAndPause(scenario, useExo = true, pauseWhenReady = false)
            scenario.onActivity { activity ->
                val active = field<Player>(activity, "player")
                assertNotSame("Engine selection must replace the playing renderer immediately", previous, active)
                assertFalse("Changing engines must preserve pause", active.playWhenReady)
                assertTrue("Switching to Exo must retain the source position", abs(active.currentPosition - pausedPosition) < 800)
                assertEquals(SPEED, active.playbackParameters.speed, 0.001f)
                assertEquals("exo", settings.getString("playback_engine", null))
                assertEquals(PlaybackEnginePreference.EXO, field<PlaybackEnginePreference>(activity, "enginePreferenceForContent"))
                assertEquals(BRIGHT, field<PictureSettings>(activity, "pictureSettings"))
                assertEquals(BRIGHT, PicturePresetStore(settings).readCurrent())
                assertEquals("An explicit Exo selection must retain named custom presets", listOf(preset), PicturePresetStore(settings).list())
                pausedPosition = active.currentPosition
                previous = active
            }
            assertRenderedColor(scenario)
            selectEngine(scenario, PlaybackEnginePreference.MPV)
            awaitVisibleAndPause(scenario, useExo = false, pauseWhenReady = false)
            scenario.onActivity { activity ->
                val active = field<Player>(activity, "player")
                assertNotSame("Returning to MPV must apply inside the same playback Activity", previous, active)
                assertFalse(active.playWhenReady)
                assertTrue("Switching back to MPV must retain the source position", abs(active.currentPosition - pausedPosition) < 800)
                assertEquals(SPEED, active.playbackParameters.speed, 0.001f)
                assertEquals("mpv", settings.getString("playback_engine", null))
                assertEquals(PlaybackEnginePreference.MPV, field<PlaybackEnginePreference>(activity, "enginePreferenceForContent"))
                assertEquals(listOf(preset), PicturePresetStore(settings).list())
                assertEquals(BRIGHT, field<PictureSettings>(activity, "pictureSettings"))
                assertEquals(BRIGHT, PicturePresetStore(settings).readCurrent())
                assertPictureProperties(BRIGHT)
            }
            assertRenderedColor(scenario)
        }
    }

    @Test fun livePlezyPresetLoadsItsOrderedHooksAndClearsWithoutRestartingPlayback() = withFixture(BRIGHT) { fixture, settings ->
        settings.edit().putString("playback_engine", "mpv").commit()
        launch(fixture).use { scenario ->
            awaitVisibleAndPause(scenario, useExo = false)
            // Original mode can use the native compute hooks or their GLES fragment adaptation.
            val selected = BRIGHT.copy(libraryShaderId = "plezy/nvscaler", shaderRealtime = false)
            lateinit var original: MpvPlayer
            scenario.onActivity { activity ->
                original = field<MpvPlayer>(activity, "player")
                original.setPictureSettings(selected)
            }
            waitFor(scenario, "The renderer must load the complete Plezy preset in order") { activity ->
                val assets = requireNotNull(BundledShaderCatalog.from(activity).find(selected.libraryShaderId)).assetPaths
                val paths = MPVLib.getPropertyString("glsl-shaders").orEmpty().split(':')
                if (paths.size != assets.size || paths.any { it.isBlank() }) return@waitFor false
                for ((asset, file) in assets.zip(paths)) {
                    val source = activity.assets.open(asset).bufferedReader().use { it.readText() }
                    val fragment = io.mirr.shynigsy.player.mpv.plezyNvScalerGles(source)
                    val expectedFragment = "// Android OpenGL ES adaptation, 2026-11-24. Original notices follow.\n" + fragment
                    assertTrue(java.io.File(file).readText() in setOf(source, expectedFragment))
                }
                true
            }
            scenario.onActivity { original.setPictureSettings(BRIGHT) }
            waitFor(scenario, "Disabling the preset must keep color correction on the same paused player") { activity ->
                if (!MPVLib.getPropertyString("glsl-shaders").isNullOrEmpty()) return@waitFor false
                assertSame(original, field<Player>(activity, "player"))
                assertFalse(original.playWhenReady)
                assertNull(original.playerError)
                assertPictureProperties(BRIGHT)
                true
            }
            assertRenderedColor(scenario)
            var position = 0L
            scenario.onActivity {
                position = original.currentPosition
                original.play()
                original.setPictureSettings(BRIGHT)
            }
            waitFor(scenario, "Reselecting an inactive shader must preserve continuous MPV playback") { activity ->
                field<Player?>(activity, "player") === original && original.isPlaying && original.playerError == null &&
                    original.currentPosition >= position + 200 && MPVLib.getPropertyString("glsl-shaders").isNullOrEmpty()
            }
        }
    }

    @Test fun pausedExoColorUpdatesKeepRendererAndNeutralRestoresDirectOutput() =
        withFixture(assetName = "picture-static-h264.mp4") { fixture, settings ->
        val store = PicturePresetStore(settings)
        val neutral = store.save("원본 픽셀 검사", PictureSettings())
        val brightness = store.save("밝기 픽셀 검사", PictureSettings(brightness = 30))
        val contrast = store.save("대비 픽셀 검사", PictureSettings(contrast = -35))
        val saturation = store.save("채도 픽셀 검사", PictureSettings(saturation = -100))
        launch(fixture, withCaption = true).use { scenario ->
            awaitVisibleAndPause(scenario, useExo = true)
            awaitSyntheticCaption(scenario)
            // A static source isolates color restoration from a decoder seek presenting
            // the adjacent frame of the otherwise animated testsrc2 fixture.
            val original = awaitFrame(scenario, "Original paused frame must be visible") { it.coloredSamples > 15 }
            val originalPosition = pictureState(scenario).position
            assertTrue(original.meanChroma > 20)
            assertTrue(original.lumaDeviation > 20)
            fun applyPreset(preset: PicturePreset, replaced: Boolean) {
                val before = pictureState(scenario)
                selectPicturePreset(scenario, preset)
                awaitPictureTransition(scenario, before, preset.settings, replaced, settings)
            }
            applyPreset(brightness, replaced = true)
            awaitFrame(scenario, "Brightness must visibly increase paused luminance") {
                it.coloredSamples > 15 && it.meanLuma > original.meanLuma + 8
            }
            applyPreset(contrast, replaced = false)
            awaitFrame(scenario, "Contrast must update the same paused renderer") {
                it.coloredSamples > 15 && it.lumaDeviation < original.lumaDeviation * .85
            }
            applyPreset(saturation, replaced = false)
            awaitFrame(scenario, "Saturation must update the same paused renderer") {
                it.coloredSamples > 15 && it.meanChroma < 6
            }
            applyPreset(neutral, replaced = true)
            var lastDifference = Double.NaN
            try {
                awaitFrame(scenario, "Direct output must restore the same original paused pixels") {
                    lastDifference = it.meanDifference(original)
                    it.coloredSamples > 15 && lastDifference < 6
                }
            } catch (error: AssertionError) {
                throw AssertionError("Static reference=$original; originalPosition=$originalPosition; " +
                    "restoredPosition=${pictureState(scenario).position}; meanDifference=$lastDifference; ${error.message}", error)
            }
            // Repeat the boundary: a previously removed graph must be re-creatable.
            applyPreset(brightness, replaced = true)
            applyPreset(neutral, replaced = true)
            assertRenderedColor(scenario)
        }
    }

    @Test fun liveColorAndSpatialControlsKeepPlayerWhileNeutralBoundaryKeepsEngineAndCaption() = withFixture(BRIGHT) { fixture, settings ->
        launch(fixture, withCaption = true).use { scenario ->
            awaitVisibleAndPause(scenario, useExo = true)
            awaitSyntheticCaption(scenario)
            var before = pictureState(scenario)
            var matrix: Any? = null
            scenario.onActivity { matrix = field<Any?>(it, "exoPictureEffect") }
            pictureActions(scenario, "picture-brightness-plus")
            val color = BRIGHT.copy(brightness = BRIGHT.brightness + 1)
            awaitPictureTransition(scenario, before, color, replaced = false, settings)
            scenario.onActivity { assertSame("Color-only slider updates retain their matrix", matrix, field<Any?>(it, "exoPictureEffect")) }

            before = pictureState(scenario)
            pictureActions(scenario, "picture-dark-noise", "picture-dark-noise-2")
            awaitPictureTransition(scenario, before, color.copy(darkNoise = 2), replaced = false, settings)
            before = pictureState(scenario)
            pictureActions(scenario, "picture-dark-noise", "picture-dark-noise-0")
            awaitPictureTransition(scenario, before, color, replaced = false, settings)

            // Returning to COLOR before the debounce deadline cancels the obsolete NONE rebuild.
            before = pictureState(scenario)
            pictureActions(scenario, "picture-optimized-default", "picture-brightness-plus")
            awaitPictureTransition(scenario, before, PictureSettings(brightness = 1), replaced = false, settings)

            scenario.onActivity { field<Player>(it, "player").play() }
            waitFor(scenario, "Video must be running before leaving the graph") { field<Player>(it, "player").isPlaying }
            before = pictureState(scenario)
            pictureActions(scenario, "picture-optimized-default")
            awaitPictureTransition(scenario, before, PictureSettings(), replaced = true, settings)
            scenario.onActivity { field<Player>(it, "player").pause() }
            assertRenderedColor(scenario)
        }
    }

    @Test fun correctedExoResizesSameSurfaceWithoutFreezingVideo() = withFixture(BRIGHT) { fixture, settings ->
        launch(fixture).use { scenario ->
            awaitVisibleAndPause(scenario, useExo = true)
            assertRenderedColor(scenario)
            lateinit var originalPlayer: ExoPlayer
            lateinit var originalSurface: android.view.Surface
            var originalLayoutWidth = 0
            var originalLayoutHeight = 0
            var originalViewWidth = 0
            var originalViewHeight = 0
            scenario.onActivity { activity ->
                originalPlayer = field(activity, "player")
                val view = field<PlayerView>(activity, "playerView")
                originalSurface = (view.videoSurfaceView as SurfaceView).holder.surface
                originalLayoutWidth = view.layoutParams.width
                originalLayoutHeight = view.layoutParams.height
                originalViewWidth = view.width
                originalViewHeight = view.height
                assertTrue(originalViewWidth > 0 && originalViewHeight > 0)
            }

            fun resizeAndVerify(width: Int, height: Int) {
                var previousSurfaceSize = 0 to 0
                scenario.onActivity { activity ->
                    assertSame(originalPlayer, field<Player>(activity, "player"))
                    assertFalse(originalPlayer.playWhenReady)
                    val view = field<PlayerView>(activity, "playerView")
                    val surface = view.videoSurfaceView as SurfaceView
                    previousSurfaceSize = surface.width to surface.height
                    view.layoutParams = view.layoutParams.apply {
                        this.width = width
                        this.height = height
                    }
                }
                waitFor(scenario, "The same output Surface must receive new dimensions") { activity ->
                    val surface = field<PlayerView>(activity, "playerView").videoSurfaceView as SurfaceView
                    surface.width > 0 && surface.height > 0 &&
                        (surface.width to surface.height) != previousSurfaceSize &&
                        surface.holder.surfaceFrame.width() == surface.width &&
                        surface.holder.surfaceFrame.height() == surface.height
                }
                val resized = awaitFrame(scenario, "Corrected video must remain visible after a Surface resize") {
                    it.coloredSamples > 15
                }
                var pausedPosition = 0L
                scenario.onActivity { activity ->
                    val surface = field<PlayerView>(activity, "playerView").videoSurfaceView as SurfaceView
                    assertSame("Resizing must not replace the player", originalPlayer, field<Player>(activity, "player"))
                    assertSame("The test must exercise the existing output Surface", originalSurface, surface.holder.surface)
                    assertFalse("Resizing must preserve pause", originalPlayer.playWhenReady)
                    pausedPosition = originalPlayer.currentPosition
                    originalPlayer.play()
                }
                waitFor(scenario, "Playback must continue after resizing the effect output") { activity ->
                    val active = field<Player>(activity, "player")
                    active === originalPlayer && active.isPlaying && active.currentPosition >= pausedPosition + 500
                }
                scenario.onActivity { originalPlayer.pause() }
                // testsrc2 animates: a reported first frame and advancing audio clock alone
                // cannot pass if the old-sized EGL buffer leaves a frozen video Surface.
                awaitFrame(scenario, "New video frames must reach the resized Surface, not only advance the clock") {
                    it.coloredSamples > 15 && it.meanDifference(resized) > 1.0
                }
                scenario.onActivity { activity ->
                    assertSame(originalPlayer, field<Player>(activity, "player"))
                    assertNull(originalPlayer.playerError)
                    assertEquals(SPEED, originalPlayer.playbackParameters.speed, .001f)
                    assertEquals(BRIGHT, field<PictureSettings>(activity, "pictureSettings"))
                    assertEquals(BRIGHT, PicturePresetStore(settings).readCurrent())
                }
            }

            // This reproduces the tablet's full-window -> video-aspect resize without
            // changing the Surface object; restoring also covers rotation/window growth.
            resizeAndVerify(originalViewWidth * 2 / 3, originalViewHeight * 2 / 3)
            resizeAndVerify(originalLayoutWidth, originalLayoutHeight)
        }
    }

    private data class PictureState(val player: ExoPlayer, val position: Long, val playing: Boolean, val speed: Float,
        val subtitlesEnabled: Boolean, val external: Int?, val local: String?, val caption: String)

    private fun pictureState(scenario: ActivityScenario<NativePlayerActivity>): PictureState {
        lateinit var result: PictureState
        scenario.onActivity { activity ->
            val active = field<ExoPlayer>(activity, "player")
            result = PictureState(active, active.currentPosition, active.playWhenReady, active.playbackParameters.speed,
                field(activity, "subtitlesEnabled"), field(activity, "externalSubtitleId"), field(activity, "localSubtitleActiveId"),
                field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText)
        }
        return result
    }

    private fun awaitSyntheticCaption(scenario: ActivityScenario<NativePlayerActivity>) =
        waitFor(scenario, "The selected real synthetic caption must be visible") { activity ->
            field<Boolean>(activity, "subtitlesEnabled") && field<Int?>(activity, "externalSubtitleId") == CAPTION_ID &&
                field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText == CAPTION_TEXT
        }

    private fun awaitPictureTransition(scenario: ActivityScenario<NativePlayerActivity>, before: PictureState,
        expected: PictureSettings, replaced: Boolean, settings: SharedPreferences) {
        waitFor(scenario, "The requested Exo graph transition must finish and render its first frame; " +
            "expectedPlan=${exoPictureGraphPlan(expected)}, expected=$expected, replaced=$replaced, " +
            "beforePosition=${before.position}, beforePlaying=${before.playing}") { activity ->
            val active = field<Player?>(activity, "player")
            active is ExoPlayer && (if (replaced) active !== before.player else active === before.player) &&
                active.playbackState == Player.STATE_READY && field<Boolean>(activity, "playbackFirstFrameReported") &&
                field<Boolean>(activity, "exoValidated") && field<Any?>(activity, "exoPictureRestartPending") == null &&
                field<Any?>(activity, "exoPictureRestart") == null && field<PictureSettings>(activity, "pictureSettings") == expected
        }
        if (before.caption.isNotEmpty()) waitFor(scenario, "Graph transition must retain the selected caption and its visible text") {
            field<PlexSubtitleOverlayView>(it, "subtitleOverlay").subtitleText == before.caption
        }
        val after = pictureState(scenario)
        // Go beyond both the 150ms decoder debounce and 80ms paused redraw. An
        // immediate assertSame would otherwise miss a delayed accidental restart.
        val stableUntil = SystemClock.elapsedRealtime() + 350
        do {
            scenario.onActivity { activity ->
                val active = field<Player>(activity, "player")
                assertSame("No delayed second renderer replacement is allowed", after.player, active)
                if (replaced) assertNotSame(before.player, active) else assertSame(before.player, active)
                assertTrue(active is ExoPlayer)
                assertEquals("The explicit engine remains Exo", "exo", settings.getString("playback_engine", null))
                assertEquals(before.playing, active.playWhenReady)
                assertEquals(before.speed, active.playbackParameters.speed, .001f)
                if (!before.playing) assertTrue("Paused position must survive graph changes", abs(active.currentPosition - before.position) < if (replaced) 800 else 150)
                else assertTrue("Playing position must not reset", active.currentPosition >= before.position - 250)
                assertEquals(expected, field<PictureSettings>(activity, "pictureSettings"))
                assertEquals(expected, PicturePresetStore(settings).readCurrent())
                assertEquals(before.subtitlesEnabled, field<Boolean>(activity, "subtitlesEnabled"))
                assertEquals(before.external, field<Int?>(activity, "externalSubtitleId"))
                assertEquals(before.local, field<String?>(activity, "localSubtitleActiveId"))
                if (before.caption.isNotEmpty()) assertEquals(before.caption, field<PlexSubtitleOverlayView>(activity, "subtitleOverlay").subtitleText)
                assertNull(active.playerError)
                val plan = exoPictureGraphPlan(expected)
                assertEquals(plan, field<ExoPictureGraphPlan>(activity, "exoPicturePlan"))
                if (plan == ExoPictureGraphPlan.NONE) {
                    assertNull("Direct output must release its color graph", field<Any?>(activity, "exoPictureEffect"))
                    assertNull("Direct output must release its spatial graph", field<Any?>(activity, "exoNoiseEffect"))
                    assertNull(field<Any?>(activity, "exoPictureOwner"))
                } else {
                    assertNotNull(field<Any?>(activity, "exoPictureEffect"))
                    if (plan == ExoPictureGraphPlan.COLOR) assertNull(field<Any?>(activity, "exoNoiseEffect"))
                    else assertNotNull(field<Any?>(activity, "exoNoiseEffect"))
                }
            }
            Thread.sleep(40)
        } while (SystemClock.elapsedRealtime() < stableUntil)
    }

    private fun pictureActions(scenario: ActivityScenario<NativePlayerActivity>, vararg tags: String) {
        scenario.onActivity { activity ->
            NativePlayerActivity::class.java.getDeclaredMethod("showPictureSettings").apply { isAccessible = true }.invoke(activity)
            val dialog = field<PictureSettingsDialog>(activity, "pictureDialog").dialog
            for (tag in tags.toList() + "picture-close") {
                val view = requireNotNull(dialog.window!!.decorView.findViewWithTag<View>(tag)) { "Missing picture action: $tag" }
                assertTrue("Picture action must be enabled: $tag", view.performClick())
            }
        }
    }

    private fun selectPicturePreset(scenario: ActivityScenario<NativePlayerActivity>, preset: PicturePreset) {
        scenario.onActivity { activity ->
            NativePlayerActivity::class.java.getDeclaredMethod("showPictureSettings")
                .apply { isAccessible = true }.invoke(activity)
            val dialog = field<PictureSettingsDialog>(activity, "pictureDialog").dialog
            fun click(tag: String) {
                val view = requireNotNull(dialog.window!!.decorView.findViewWithTag<View>(tag)) { "Missing picture action: $tag" }
                assertTrue("Picture action must be enabled: $tag", view.performClick())
            }
            click("picture-presets")
            click("picture-custom-${preset.id}")
            click("picture-apply")
            click("picture-close")
        }
    }

    private fun selectEngine(scenario: ActivityScenario<NativePlayerActivity>, preference: PlaybackEnginePreference) {
        scenario.onActivity { activity ->
            NativePlayerActivity::class.java.getDeclaredMethod("showPlaybackEnginePreference")
                .apply { isAccessible = true }.invoke(activity)
        }
        instrumentation.waitForIdleSync()
        scenario.onActivity {
            val root = requireNotNull(WindowInspector.getGlobalWindowViews().firstOrNull {
                it.tag == "playback-engine-choice" && it.isShown
            }) { "The production engine selection dialog must be visible" }
            fun findList(view: View): ListView? {
                if (view is ListView) return view
                if (view is ViewGroup) for (index in 0 until view.childCount) {
                    findList(view.getChildAt(index))?.let { return it }
                }
                return null
            }
            val list = requireNotNull(findList(root))
            val index = PlaybackEnginePreference.entries.indexOf(preference)
            if (preference == PlaybackEnginePreference.EXO) assertFalse("Selecting Exo must retain image correction",
                list.adapter.getItem(index).toString().contains("보정 해제"))
            assertTrue(list.performItemClick(requireNotNull(list.getChildAt(index - list.firstVisiblePosition)), index, list.adapter.getItemId(index)))
        }
    }

    private fun launch(fixture: VideoFixture, withCaption: Boolean = false): ActivityScenario<NativePlayerActivity> {
        val item = MediaItem(ITEM, LIBRARY, "합성 영상 보정 검사", "movie", durationMs = 6_000,
            viewItemId = VIEW_ITEM, playbackPartId = PART)
        val spec = PlaybackSpec(item.title, "${fixture.origin}/stream/$PART?ticket=picture-synthetic-ticket",
            itemId = ITEM, libraryId = LIBRARY, partId = PART, viewItemId = VIEW_ITEM,
            resumeMs = 1_000, durationMs = 6_000, sessionId = "picture-synthetic-session",
            progressToken = "picture-synthetic-context", sourceItem = item, subtitlesPending = !withCaption,
            subtitles = if (withCaption) listOf(SubtitleTrack(CAPTION_ID, "Synthetic picture caption", "${fixture.origin}/synthetic-caption.srt",
                mimeType = "application/x-subrip", source = "external", language = "eng", format = "srt")) else emptyList(),
            selectedSubtitleId = CAPTION_ID.takeIf { withCaption })
        return ActivityScenario.launch<NativePlayerActivity>(Intent(instrumentation.targetContext, NativePlayerActivity::class.java)
            .putExtra("server", fixture.origin).putExtra("spec", spec.toJson())).also { scenario ->
            scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
    }

    private fun awaitVisibleAndPause(scenario: ActivityScenario<NativePlayerActivity>, useExo: Boolean,
        pauseWhenReady: Boolean = true) {
        waitFor(scenario, "The ${if (useExo) "Exo" else "MPV"} renderer must decode an actual video frame") { activity ->
            val active = field<Player?>(activity, "player")
            if (active != null) active.volume = 0f
            val correctEngine = if (useExo) active is ExoPlayer else active is MpvPlayer
            val ready = correctEngine && active != null && active.playbackState == Player.STATE_READY &&
                field<Boolean>(activity, "playbackFirstFrameReported") &&
                (!useExo || field<Boolean>(activity, "exoValidated")) && hasVideoDimensions(active)
            if (ready && pauseWhenReady) active!!.pause()
            ready
        }
    }

    private fun hasVideoDimensions(active: Player): Boolean {
        if (active.videoSize.width > 0 && active.videoSize.height > 0) return true
        if (active !is ExoPlayer) return false
        // Media3 1.10.1's effect video sink omits onVideoSizeChanged. The decoded format is
        // the dimensions fallback, while first-frame/validation and Surface PixelCopy remain required.
        if (active.videoFormat?.let { it.width > 0 && it.height > 0 } == true) return true
        return active.currentTracks.groups.any { group ->
            group.type == C.TRACK_TYPE_VIDEO && (0 until group.length).any { index ->
                group.isTrackSelected(index) && group.getTrackFormat(index).let { it.width > 0 && it.height > 0 }
            }
        }
    }

    /** Surface pixels exclude controls, text, and the Activity background, so audio-only playback cannot pass. */
    private fun assertRenderedColor(scenario: ActivityScenario<NativePlayerActivity>) {
        awaitFrame(scenario, "Video is black despite a reported first frame") { it.coloredSamples > 15 }
    }

    private fun awaitFrame(scenario: ActivityScenario<NativePlayerActivity>, message: String,
        predicate: (FrameSamples) -> Boolean): FrameSamples {
        waitFor(scenario, "Exo must preserve the synthetic video's 16:9 aspect ratio") { activity ->
            if (field<Player?>(activity, "player") !is ExoPlayer) true else {
                val content = field<PlayerView>(activity, "playerView")
                    .findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
                content != null && content.width > 0 && content.height > 0 &&
                    abs(content.width.toFloat() / content.height - 16f / 9f) < .025f
            }
        }
        val bitmap = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
        var status = -1
        var lastFrame: FrameSamples? = null
        var diagnostics = "not sampled"
        try {
            val deadline = SystemClock.elapsedRealtime() + 5_000
            do {
                val copied = CountDownLatch(1)
                val result = AtomicInteger(-1)
                scenario.onActivity { activity ->
                    diagnostics = playerDiagnostics(activity)
                    val surface = field<PlayerView>(activity, "playerView").videoSurfaceView as SurfaceView
                    assertTrue("The playback surface must remain valid", surface.holder.surface.isValid)
                    PixelCopy.request(surface, bitmap, { value -> result.set(value); copied.countDown() }, Handler(Looper.getMainLooper()))
                }
                assertTrue("Video surface capture did not finish", copied.await(3, TimeUnit.SECONDS))
                status = result.get()
                if (status == PixelCopy.SUCCESS) {
                    lastFrame = FrameSamples.from(bitmap)
                    if (predicate(lastFrame)) return lastFrame
                }
                Thread.sleep(50)
            } while (SystemClock.elapsedRealtime() < deadline)
            assertEquals("PixelCopy must capture the decoded video surface", PixelCopy.SUCCESS, status)
            throw AssertionError("$message; frame=$lastFrame; player=$diagnostics")
        } finally { bitmap.recycle() }
    }

    private class FrameSamples(private val pixels: IntArray) {
        private val luma = pixels.map { Color.red(it) * .2126 + Color.green(it) * .7152 + Color.blue(it) * .0722 }
        val meanLuma = luma.average()
        val lumaDeviation = sqrt(luma.sumOf { (it - meanLuma) * (it - meanLuma) } / luma.size)
        val meanChroma = pixels.map { maxOf(Color.red(it), Color.green(it), Color.blue(it)) -
            minOf(Color.red(it), Color.green(it), Color.blue(it)) }.average()
        val coloredSamples = pixels.count { Color.red(it) > 24 || Color.green(it) > 24 || Color.blue(it) > 24 }

        fun meanDifference(other: FrameSamples): Double {
            require(pixels.size == other.pixels.size)
            return pixels.indices.sumOf { index ->
                val left = pixels[index]; val right = other.pixels[index]
                abs(Color.red(left) - Color.red(right)) + abs(Color.green(left) - Color.green(right)) +
                    abs(Color.blue(left) - Color.blue(right))
            }.toDouble() / (pixels.size * 3)
        }

        override fun toString() = "luma=$meanLuma, spread=$lumaDeviation, chroma=$meanChroma, visible=$coloredSamples"

        companion object {
            fun from(bitmap: Bitmap): FrameSamples {
                val samples = ArrayList<Int>()
                // Avoid the surface edges; identical sample positions make neutral restoration measurable.
                for (y in bitmap.height / 10 until bitmap.height * 9 / 10 step 6) {
                    for (x in bitmap.width / 10 until bitmap.width * 9 / 10 step 8) samples += bitmap.getPixel(x, y)
                }
                return FrameSamples(samples.toIntArray())
            }
        }
    }

    private fun assertPictureProperties(settings: PictureSettings) {
        fun property(name: String) = MPVLib.getPropertyDouble(name)
            ?: MPVLib.getPropertyString(name)?.toDoubleOrNull() ?: error("Missing native picture property $name")
        assertEquals(settings.brightness.toDouble(), property("brightness"), 0.01)
        assertEquals(settings.contrast.toDouble(), property("contrast"), 0.01)
        assertEquals(settings.saturation.toDouble(), property("saturation"), 0.01)
    }

    private fun withFixture(initial: PictureSettings = PictureSettings(), assetName: String = "gesture-av.mp4",
        action: (VideoFixture, SharedPreferences) -> Unit) {
        val context = instrumentation.targetContext
        assertTrue("Synthetic playback must never run in the real account application", context.packageName in setOf(
            "io.mirr.shyniflex.spoilerqa", "io.mirr.shyniflex.renewed.spoilerqa",
            "io.mirr.shyniflex.plex.spoilerqa", "io.mirr.shyniflex.plex.renewed.spoilerqa"))
        assertFalse("Unlock the device before checking video output", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val settings = context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
        val keys = setOf("playback_engine", "playback_speed", "resize_mode", "resize_scale", "subtitle_vertical",
            "picture_settings_v1", "picture_presets_v1", "picture_selected_preset_v1", "picture_smooth_playback_migrated_v1")
        val previous = keys.associateWith { settings.all[it] }
        val encrypted = context.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)
        val previousServer = encrypted.getString("last_server", null)
        val sessions = SessionStore(context)
        VideoFixture(instrumentation.context.assets.open("media3/$assetName").use { it.readBytes() }).use { fixture ->
            try {
                settings.edit().putString("playback_engine", "exo").putFloat("playback_speed", SPEED)
                    .putInt("resize_mode", 0).putFloat("resize_scale", 1f).putBoolean("subtitle_vertical", false)
                    .putString("picture_settings_v1", encodePictureSettings(initial)).remove("picture_presets_v1")
                    .remove("picture_selected_preset_v1").putBoolean("picture_smooth_playback_migrated_v1", true).commit()
                sessions.save(fixture.origin, "picture-synthetic-token", "합성 보정 검사")
                action(fixture, settings)
                fixture.assertHealthy()
            } finally {
                sessions.clear(fixture.origin)
                encrypted.edit().apply {
                    if (previousServer == null) remove("last_server") else putString("last_server", previousServer)
                }.commit()
                settings.edit().apply {
                    for ((key, value) in previous) when (value) {
                        null -> remove(key)
                        is Boolean -> putBoolean(key, value)
                        is Int -> putInt(key, value)
                        is Float -> putFloat(key, value)
                        is String -> putString(key, value)
                    }
                }.commit()
            }
        }
    }

    private fun waitFor(scenario: ActivityScenario<NativePlayerActivity>, message: String, predicate: (NativePlayerActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        var diagnostics = "not sampled"
        while (SystemClock.elapsedRealtime() < deadline) {
            var matched = false
            try {
                scenario.onActivity { activity ->
                    diagnostics = playerDiagnostics(activity)
                    field<Player?>(activity, "player")?.playerError?.let {
                        throw AssertionError("$message; player=$diagnostics")
                    }
                    matched = predicate(activity)
                }
            } catch (error: RuntimeException) {
                throw AssertionError("$message; Activity unavailable or callback failed; last player=$diagnostics", error)
            }
            if (matched) return
            Thread.sleep(25)
        }
        fail("$message; player=$diagnostics")
    }

    /** Dimensions and state only: never include source URLs, account information or renderer exception text. */
    private fun playerDiagnostics(activity: NativePlayerActivity): String {
        val active = field<Player?>(activity, "player") ?: return "engine=none"
        val format = (active as? ExoPlayer)?.videoFormat
        val content = field<PlayerView>(activity, "playerView")
            .findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
        val selected = active.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { group ->
            (0 until group.length).filter(group::isTrackSelected).map { index ->
                group.getTrackFormat(index).let { "${it.width}x${it.height}" }
            }
        }
        return "engine=${active.javaClass.simpleName}, state=${active.playbackState}, " +
            "size=${active.videoSize.width}x${active.videoSize.height}, " +
            "format=${format?.width}x${format?.height}, selected=${selected.take(4)}, " +
            "content=${content?.width}x${content?.height}, " +
            "prepared=${field<Boolean>(activity, "prepared")}, validated=${field<Boolean>(activity, "exoValidated")}, " +
            "frame=${field<Boolean>(activity, "playbackFirstFrameReported")}, ready=${active.playWhenReady}, " +
            "playing=${active.isPlaying}, position=${active.currentPosition}, error=${active.playerError?.errorCode}, " +
            "causes=${errorDiagnostics(active.playerError)}"
    }

    /** Synthetic loopback fixture only; strip URLs and bound exception diagnostics. */
    private fun errorDiagnostics(error: Throwable?): String = generateSequence(error) { it.cause }.take(6).joinToString(" -> ") {
        val diagnostic = runCatching { it.javaClass.getField("diagnosticInfo").get(it)?.toString() }.getOrNull()
        val code = when (it) {
            is androidx.media3.common.PlaybackException -> it.errorCode.toString()
            is android.media.MediaCodec.CodecException -> it.errorCode.toString()
            else -> diagnostic.orEmpty()
        }
        val message = it.message.orEmpty().replace(Regex("https?://\\S+"), "[url]").replace(Regex("[\\r\\n\\t]"), " ").take(300)
        "${it.javaClass.simpleName.take(80)}(code=${code.take(120)}, message=$message)"
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NativePlayerActivity, name: String): T =
        NativePlayerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private class VideoFixture(private val clip: ByteArray) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
        private val workers = Executors.newFixedThreadPool(6) { task -> Thread(task, "picture-qa-http").apply { isDaemon = true } }
        private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
        private val failure = AtomicReference<Throwable?>()
        val streamRequested = CountDownLatch(1)
        val origin get() = "http://127.0.0.1:${server.localPort}"
        private val listener = thread(name = "picture-qa-loopback", isDaemon = true) {
            while (!server.isClosed) {
                try {
                    val socket = server.accept(); sockets += socket
                    workers.execute { respond(socket) }
                } catch (_: SocketTimeoutException) { }
                catch (error: SocketException) { if (!server.isClosed) failure.compareAndSet(null, error) }
            }
        }

        fun assertHealthy() { failure.get()?.let { throw AssertionError("Synthetic picture server failed", it) } }

        private fun respond(socket: Socket) {
            var video = false
            try {
                socket.use { connection ->
                    connection.soTimeout = 3_000
                    val input = BufferedInputStream(connection.getInputStream())
                    val request = line(input)?.split(' ') ?: return
                    check(request.size == 3)
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val row = line(input) ?: error("Incomplete synthetic headers")
                        if (row.isEmpty()) break
                        check(headers.size < 64)
                        val split = row.indexOf(':'); check(split > 0)
                        headers[row.substring(0, split).lowercase()] = row.substring(split + 1).trim()
                    }
                    val length = headers["content-length"]?.toInt() ?: 0
                    check(length in 0..65_536)
                    repeat(length) { check(input.read() >= 0) }
                    when (Uri.parse(request[1]).path) {
                        "/stream/$PART" -> { video = true; streamRequested.countDown(); stream(connection, request[0], headers["range"]) }
                        "/synthetic-caption.srt" -> bytes(connection, "application/x-subrip", CAPTION_SRT.toByteArray())
                        "/subtitles/$PART" -> json(connection, JSONArray())
                        "/libraries/$LIBRARY/media_info/$PART" -> json(connection, JSONObject()
                            .put("item", JSONObject().put("id", ITEM)).put("markers", JSONArray())
                            .put("parts", JSONArray().put(JSONObject().put("id", PART).put("metadata_item_id", ITEM)
                                .put("file_path", "/synthetic/picture/fixture.mp4").put("container", "mp4")
                                .put("video_codec", "h264").put("video_bit_depth", 8).put("hdr_format", "sdr")
                                .put("width", 160).put("height", 90).put("fps", 24)
                                .put("audio_codec", "aac").put("audio_channels", 2).put("subtitles", JSONArray()))))
                        "/libraries/$LIBRARY/movies" -> json(connection, JSONArray())
                        "/playback/progress" -> json(connection, JSONObject().put("ok", true))
                        else -> bytes(connection, "application/json", "{}".toByteArray(), "404 Not Found")
                    }
                }
            } catch (error: SocketException) {
                if (!video && !server.isClosed) failure.compareAndSet(null, error)
            } catch (error: Throwable) { if (!server.isClosed) failure.compareAndSet(null, error) }
            finally { sockets -= socket }
        }

        private fun stream(socket: Socket, method: String, rangeHeader: String?) {
            val range = rangeHeader?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) ?: error("Invalid synthetic range") }
            val start = range?.groupValues?.get(1)?.toInt() ?: 0
            val end = range?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(clip.lastIndex) ?: clip.lastIndex
            val output = socket.getOutputStream()
            if (start !in clip.indices || end < start) {
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${clip.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); output.flush()
                return
            }
            val contentRange = if (range == null) "" else "Content-Range: bytes $start-$end/${clip.size}\r\n"
            output.write("HTTP/1.1 ${if (range == null) "200 OK" else "206 Partial Content"}\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n${contentRange}Connection: close\r\n\r\n".toByteArray())
            if (method != "HEAD") output.write(clip, start, end - start + 1)
            output.flush()
        }

        private fun json(socket: Socket, data: Any) = bytes(socket, "application/json", data.toString().toByteArray())
        private fun bytes(socket: Socket, type: String, data: ByteArray, status: String = "200 OK") {
            socket.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(data); flush()
            }
        }
        private fun line(input: BufferedInputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (bytes.size() < 8_192) {
                val value = input.read()
                if (value < 0) return if (bytes.size() == 0) null else error("Incomplete synthetic request")
                if (value == 10) return bytes.toString("US-ASCII").trimEnd('\r')
                bytes.write(value)
            }
            error("Oversized synthetic request")
        }
        override fun close() {
            server.close()
            synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
            listener.join(1_000); workers.shutdownNow(); workers.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    private companion object {
        const val ITEM = 11
        const val LIBRARY = 5
        const val VIEW_ITEM = 17
        const val PART = 77
        const val CAPTION_ID = 787
        const val CAPTION_TEXT = "Picture transition caption"
        const val CAPTION_SRT = "1\n00:00:00,000 --> 00:00:06,000\nPicture transition caption\n"
        const val SPEED = 1.25f
        val BRIGHT = PictureSettings(8, 2, 2)
    }
}
