package io.mirr.shynigsy.player

import android.app.KeyguardManager
import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.WindowManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.player.mpv.MpvPlayer
import io.mirr.shynigsy.player.mpv.ShaderFrameSize
import io.mirr.shynigsy.player.mpv.plezyComputeGles
import io.mirr.shynigsy.player.mpv.plezyArtcnnGles
import io.mirr.shynigsy.player.mpv.plezyNvScalerGles
import io.mirr.shynigsy.player.mpv.realtimeShaderSource
import `is`.xyz.mpv.MPVLib
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Synthetic MPV measurement only. No sessions, server, progress reporting or production preferences.
 * Reuses the shipped QA application's MpvPlayer; no production benchmark hook is required.
 * shaderCase=all, 1080, low, or a full case ID; benchmarkLabel=baseline|candidate.
 * artcnn-{1080,low,hdr}-{original,realtime} compares fixed-frame luminance against the unfiltered reference.
 * artcnnProfile optionally selects one model (e.g. c4f32_dn); artcnnHotChange=true selects it during playback.
 * Each case records 0-3s separately from 3-9s, starting at prepare(). Low-resolution media loops.
 * Performance has NO pass threshold. Missing frames, stalls and shader failures remain in reports.
 * First-frame time includes decoder/startup/driver compilation; it is NOT pure shader compile time.
 */
@RunWith(AndroidJUnit4::class)
class MpvShaderPerformanceBenchmarkTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun measureRepresentativeOriginalAndRealtimePaths() {
        val context = instrumentation.targetContext
        assertTrue("Synthetic benchmark must use an isolated QA app", context.packageName.endsWith(".spoilerqa"))
        assertFalse("Unlock the device first", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
        val arguments = InstrumentationRegistry.getArguments()
        val label = arguments.getString("benchmarkLabel").orEmpty()
            .takeIf { Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,31}").matches(it) } ?: "baseline"
        val requested = arguments.getString("shaderCase") ?: "all"
        val sources = listOf(Source("1080", "picture-perf-1080-h264.mp4", 12_000), Source("low", "gesture-av.mp4", 6_000))
        val families = listOf("nis" to "plezy/nvscaler", "artcnn" to "plezy/artcnn_c4f16_neutral")
        val artcnnCases = if (requested.startsWith("artcnn-")) {
            val source = when (requested.substringAfter("artcnn-").substringBefore("-")) {
                "1080" -> sources.first()
                "low" -> sources.last()
                "hdr" -> Source("hdr", "hdr-reference-wide-640x268.mkv", 10_000)
                else -> error("Unknown ArtCNN fixture")
            }
            val mode = requested.substringAfterLast("-")
            require(mode in setOf("original", "realtime")) { "Unknown ArtCNN mode" }
            val profile = arguments.getString("artcnnProfile")
            listOf(Case(source, "neutral", null, false)) +
                listOf("c4f16", "c4f32").flatMap { model ->
                    listOf("neutral", "dn", "ds").mapNotNull { variant ->
                        val name = "${model}_$variant"
                        if (profile != null && profile != name) null else
                            Case(source, name, "plezy/artcnn_$name", mode == "realtime")
                    }
                }
        } else emptyList()
        val cases = artcnnCases.ifEmpty { sources.flatMap { source ->
            listOf(Case(source, "neutral", null, false),
                Case(source, "quality", if (source.id == "low") "plezy/quality_upscale" else "plezy/quality_detail", false)) +
                families.flatMap { (name, id) -> listOf(Case(source, "$name-original", id, false), Case(source, "$name-realtime", id, true)) }
        }.filter { requested == "all" || requested == it.source.id || requested == it.id ||
            (requested in setOf("tv-original", "phone-original") && it.source.id == "1080" &&
                it.name in setOf("neutral", "nis-original", "artcnn-original")) } }
        assertTrue("Unknown shaderCase", cases.isNotEmpty())
        val output = File(context.cacheDir, "mpv-shader-performance").apply { mkdirs() }
        val reports = JSONArray()
        try {
            var referenceLuma: Double? = null
            for (case in cases) {
                val bytes = instrumentation.context.assets.open("media3/${case.source.asset}").use { it.readBytes() }
                val clip = File(output, "synthetic-${case.source.asset}").apply { writeBytes(bytes) }
                val report = try { measure(context, case, clip) } finally { clip.delete() }
                report.put("label", label).put("case", case.id).put("assetSha256", sha256(bytes))
                    .put("selectedShaderId", case.shader ?: JSONObject.NULL).put("requestedRealtime", case.realtime)
                    .put("fixture", case.source.asset).put("sdk", Build.VERSION.SDK_INT)
                    .put("applicationVersion", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
                    .put("scope", "Local synthetic SDR; production MpvPlayer in a QA-only PlayerView; no accounts/network/history")
                    .put("gpuTiming", "Unavailable: shipped JNI has no MPV_FORMAT_NODE getter; no gfxinfo proxy used")
                File(output, "$label-${case.id}.json").writeText(report.toString(2))
                if (artcnnCases.isNotEmpty()) {
                    val output = report.getJSONObject("pixels")
                    val mean = output.optDouble("meanLuma")
                    if (case.shader == null) referenceLuma = mean
                    val ratio = mean / requireNotNull(referenceLuma)
                    if (ratio.isFinite()) output.put("fractionOfReference", ratio)
                }
                reports.put(report)
                File(output, "$label-summary.json").writeText(JSONObject().put("cases", reports).toString(2))
                Log.i("MpvShaderBenchmark", JSONObject().put("case", case.id).put("path", report.optString("path"))
                    .put("firstFrameMs", report.opt("firstFrameMs")).put("initial", report.getJSONObject("initial"))
                    .put("steady", report.getJSONObject("steady")).put("issues", report.getJSONArray("issues")).toString())
            }
        } finally {
            File(output, "$label-summary.json").writeText(JSONObject().put("cases", reports).toString(2))
        }
        if (artcnnCases.isNotEmpty()) {
            assertTrue("ArtCNN profile must select a shader", reports.length() > 1)
            for (index in 0 until reports.length()) {
                val report = reports.getJSONObject(index)
                val pixel = report.getJSONObject("pixels")
                val id = report.getString("case")
                assertEquals("$id PixelCopy failed", PixelCopy.SUCCESS, pixel.optInt("status"))
                if (!report.isNull("selectedShaderId")) {
                    assertTrue("$id did not activate the requested path", report.getString("path") in
                        setOf("original_compute", "original_fragment", "realtime", "hdr_bypass"))
                    arguments.getString("artcnnExpectedPath")?.let { expected ->
                        assertEquals("$id verified shader file", expected, report.getString("path"))
                    }
                    if (arguments.getString("artcnnHotChange") == "true") {
                        assertTrue("$id did not apply during playback", report.getBoolean("hotChangeApplied"))
                    }
                }
                assertTrue("$id did not reach the reference frame", pixel.optBoolean("matchedFrame"))
                val steady = report.getJSONObject("steady")
                assertTrue("$id stalled during playback", steady.optDouble("clockProgressMs") > 1000)
                assertTrue("$id lost the reference pattern", pixel.optDouble("meanLuma") > 6 &&
                    pixel.optDouble("fractionOfReference") in 0.7..1.3)
            }
        }
        assertEquals("All selected cases must produce measurement reports", cases.size, reports.length())
        if (requested in setOf("tv-original", "phone-original")) {
            cases.forEachIndexed { index, case ->
                val report = reports.getJSONObject(index)
                val path = report.getString("path")
                assertTrue("${case.id} must render the requested path: $path",
                    if (case.shader == null) path == "neutral" else path in setOf("original_compute", "original_fragment"))
                assertTrue("${case.id} must present video during sampling", report.optLong("firstFrameMs", -1) >= 0)
            }
        }
    }

    private fun measure(context: Context, case: Case, clip: File): JSONObject {
        val issues = linkedSetOf<String>()
        val samples = mutableListOf<Sample>()
        val firstFrame = AtomicLong(-1)
        val gpuErrors = AtomicInteger()
        val shaderUnavailable = AtomicInteger()
        var prepareAt = 0L
        var shaderReady = -1L
        var activePath = "pending"
        var expectedHashes = emptyList<String>()
        var actualHashes = emptyList<String>()
        var verifiedAssetPaths = emptyList<String>()
        val assets = case.shader?.let { BundledShaderCatalog.from(context).find(it)?.assetPaths }.orEmpty()
        val variants = expectedChains(context, case, assets)
        var actualRealtime = false
        var dimensions = JSONObject()
        var pixelResult = JSONObject()
        val hotChange = InstrumentationRegistry.getArguments().getString("artcnnHotChange") == "true" && case.shader != null
        val startingShader = when {
            !hotChange -> case.shader
            case.shader?.contains("_c4f32_") == true -> "plezy/artcnn_c4f16_neutral"
            else -> null
        }
        val observeMs = if (InstrumentationRegistry.getArguments().getString("artcnnColdStart") == "true" && case.shader != null) 35_000L else 9_000L
        var appliedMidPlayback = false
        var initialVo: String? = null
        var initialDecoder: String? = null
        var lastVo: String? = null
        var lastDecoder: String? = null
        var active: MpvPlayer? = null
        var view: PlayerView? = null
        val thermalStart = thermal(context)
        val errors = object : MPVLib.LogObserver {
            override fun logMessage(prefix: String, level: Int, text: String) {
                // Count only; never persist arbitrary native strings, media paths or shader dumps.
                if (prefix.startsWith("vo/gpu") && level in 1..MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR) gpuErrors.incrementAndGet()
            }
        }
        val launch = context.packageManager.getLeanbackLaunchIntentForPackage(context.packageName)
            ?: requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        ActivityScenario.launch<Activity>(launch).use { scenario ->
            scenario.onActivity { activity ->
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            val layoutDeadline = SystemClock.elapsedRealtime() + 4_000
            while (SystemClock.elapsedRealtime() < layoutDeadline) {
                var landscape = false
                scenario.onActivity { landscape = it.resources.configuration.screenWidthDp > it.resources.configuration.screenHeightDp }
                if (landscape) break
                Thread.sleep(50)
            }
            try {
                scenario.onActivity { activity ->
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    view = PlayerView(activity).apply { useController = false; keepScreenOn = true }
                    if (InstrumentationRegistry.getArguments().getString("shaderCase") == "tv-original") {
                        // A 1080p UI surface otherwise skips upscaling on a 4K-capable TV.
                        (view!!.videoSurfaceView as SurfaceView).holder.setFixedSize(3840, 2160)
                    }
                    activity.setContentView(view)
                    val player = MpvPlayer(context, headers = emptyMap()).apply {
                        volume = 0f
                        setAudioAttributes(AudioAttributes.DEFAULT, false)
                        onLibraryShaderUnavailable = { shaderUnavailable.incrementAndGet() }
                        setPictureSettings(PictureSettings(libraryShaderId = startingShader, shaderRealtime = case.realtime))
                        addListener(object : Player.Listener {
                            override fun onRenderedFirstFrame() { firstFrame.compareAndSet(-1, SystemClock.elapsedRealtime() - prepareAt) }
                        })
                    }
                    active = player
                    view!!.player = player
                    MPVLib.addLogObserver(errors)
                    player.setMediaItem(MediaItem.fromUri(Uri.fromFile(clip)))
                    prepareAt = SystemClock.elapsedRealtime()
                    player.prepare()
                    // Keep the same local decode workload running for all nine-second windows.
                    MPVLib.setPropertyString("loop-file", "inf")
                    player.play()
                }
                while (SystemClock.elapsedRealtime() - prepareAt < observeMs) {
                    scenario.onActivity {
                        val player = requireNotNull(active)
                        val elapsed = SystemClock.elapsedRealtime() - prepareAt
                        lastVo = MPVLib.getPropertyString("current-vo")
                        lastDecoder = MPVLib.getPropertyString("hwdec-current")
                        if (firstFrame.get() >= 0 && initialVo == null && lastVo != null) {
                            initialVo = lastVo
                            initialDecoder = lastDecoder
                        }
                        if (hotChange && !appliedMidPlayback && elapsed > 2000 && firstFrame.get() >= 0) {
                            player.setPictureSettings(PictureSettings(libraryShaderId = case.shader, shaderRealtime = case.realtime))
                            appliedMidPlayback = true
                        }
                        player.playerError?.let { issues += "player_error_${it.errorCode}" }
                        val surface = view!!.videoSurfaceView as? SurfaceView
                        val width = MPVLib.getPropertyInt("video-params/w") ?: 0
                        val height = MPVLib.getPropertyInt("video-params/h") ?: 0
                        val outputWidth = surface?.holder?.surfaceFrame?.width() ?: 0
                        val outputHeight = surface?.holder?.surfaceFrame?.height() ?: 0
                        actualRealtime = player.usesRealtimeShader
                        val size = ShaderFrameSize(width, height, outputWidth, outputHeight)
                        if (width > 0 && height > 0 && outputWidth > 0 && outputHeight > 0) {
                            dimensions = JSONObject().put("inputWidth", width).put("inputHeight", height)
                                .put("outputWidth", outputWidth).put("outputHeight", outputHeight)
                                .put("osdWidth", number("osd-dimensions/w") ?: JSONObject.NULL)
                                .put("osdHeight", number("osd-dimensions/h") ?: JSONObject.NULL)
                                .put("containerFps", number("container-fps") ?: JSONObject.NULL)
                                .put("displayFps", number("display-fps") ?: JSONObject.NULL)
                            if (player.playbackState == Player.STATE_READY) {
                                val paths = MPVLib.getPropertyString("glsl-shaders").orEmpty().split(':').filter { it.isNotBlank() }.map(::File)
                                val hashes = paths.map { it.nameWithoutExtension }
                                val hdrBypass = case.source.id == "hdr" &&
                                    MPVLib.getPropertyString("video-params/gamma") in setOf("pq", "hlg")
                                val inactive = hdrBypass || case.shader == null || size.allPassesInactive(case.shader, false)
                                val path = when {
                                    hashes.isEmpty() && case.shader == null -> "neutral"
                                    hashes.isEmpty() && hdrBypass -> "hdr_bypass"
                                    hashes.isEmpty() && inactive -> "inactive_no_upscale"
                                    inactive || actualRealtime != case.realtime -> "pending"
                                    else -> variants[hashes] ?: "pending"
                                }
                                // A driver may reject a compiled pass after mpv accepts the list.
                                // Keep reporting the final verified chain if it falls back mid-run.
                                if (path != activePath || hashes != actualHashes) {
                                    actualHashes = hashes
                                    activePath = path
                                    if (path != "pending") {
                                        if (paths.any { !it.isFile } || paths.map { sha256(it.readBytes()) } != hashes)
                                            issues += "shader_file_hash_mismatch"
                                        if (shaderReady < 0) shaderReady = elapsed
                                        expectedHashes = hashes
                                        verifiedAssetPaths = if (inactive) emptyList() else assets
                                    }
                                }
                            }
                        }
                        samples += Sample(elapsed, number("time-pos")?.times(1_000), number("video-pts")?.times(1_000),
                            number("frame-drop-count"), number("decoder-frame-drop-count"), number("vo-delayed-frame-count"),
                            number("mistimed-frame-count"), number("avsync"), player.playbackState,
                            number("demuxer-cache-duration"), MPVLib.getPropertyBoolean("paused-for-cache") == true)
                    }
                    Thread.sleep(100)
                }
                val compareFrame = InstrumentationRegistry.getArguments().getString("shaderCase").orEmpty().startsWith("artcnn-")
                var matchedFrame = false
                if (compareFrame) {
                    scenario.onActivity { active!!.pause(); MPVLib.command(arrayOf("seek", "1.0", "absolute+exact")) }
                    val timeout = SystemClock.elapsedRealtime() + 4000
                    while (!matchedFrame && SystemClock.elapsedRealtime() < timeout) {
                        scenario.onActivity {
                            val position = number("video-pts") ?: number("time-pos")
                            matchedFrame = position?.let { abs(it - 1.0) < 0.06 } == true
                        }
                        Thread.sleep(50)
                    }
                    Thread.sleep(160)
                }
                pixelResult = pixels(view!!.videoSurfaceView as? SurfaceView)
                if (compareFrame) pixelResult.put("matchedFrame", matchedFrame)
                if (firstFrame.get() < 0) issues += "no_first_frame_in_measurement"
                if (shaderReady < 0) issues += "requested_chain_not_observed"
                if (shaderUnavailable.get() > 0) issues += "shader_unavailable"
                if (gpuErrors.get() > 0) issues += "gpu_error_log"
            } finally {
                scenario.onActivity { view?.player = null; active?.release() }
                MPVLib.removeLogObserver(errors)
            }
        }
        return JSONObject().put("path", activePath).put("actualRealtime", actualRealtime)
            .put("verifiedAssetPaths", JSONArray(verifiedAssetPaths)).put("expectedShaderHashes", JSONArray(expectedHashes))
            .put("installedShaderHashes", JSONArray(actualHashes)).put("dimensions", dimensions)
            .put("firstFrameMs", firstFrame.get().takeIf { it >= 0 } ?: JSONObject.NULL)
            .put("shaderFilesObservedMs", shaderReady.takeIf { it >= 0 } ?: JSONObject.NULL)
            .put("gpuErrorCount", gpuErrors.get()).put("shaderUnavailableCount", shaderUnavailable.get())
            .put("initialVo", initialVo).put("initialDecoder", initialDecoder).put("finalVo", lastVo)
            .put("finalDecoder", lastDecoder).put("hotChangeApplied", appliedMidPlayback).put("pixels", pixelResult).put("thermalStart", thermalStart).put("thermalEnd", thermal(context))
            .put("initial", window(samples, 0, 3_000, case.source.durationMs))
            .put("steady", window(samples, 3_000, observeMs, case.source.durationMs))
            .put("samples", JSONArray(samples.map { it.json() })).put("issues", JSONArray(issues.toList()))
    }

    private fun expectedChains(context: Context, case: Case, assets: List<String>): Map<List<String>, String> {
        val shader = case.shader ?: return emptyMap()
        if (case.realtime) return mapOf(listOf(sha256(realtimeShaderSource(shader).toByteArray())) to "realtime")
        if (assets.isEmpty()) return emptyMap()
        fun load(path: String) = context.assets.open(path).use { it.readBytes() }
        val fragment = assets.map { path -> sha256(expectedFragment(path, load(path))) }
        val usesCompute = assets.any { it.startsWith("shaders/plezy/artcnn/") || it == "shaders/plezy/nvscaler/NVScaler.glsl" }
        if (!usesCompute) return mapOf(fragment to "original")
        val compute = assets.map { path -> sha256(plezyComputeGles(path, load(path).toString(Charsets.UTF_8), ::load)) }
        return mapOf(fragment to "original_fragment", compute to "original_compute")
    }

    private fun expectedFragment(path: String, original: ByteArray): ByteArray {
        val raw = original.toString(Charsets.UTF_8)
        val adapted = when {
            path.startsWith("shaders/plezy/artcnn/") -> plezyArtcnnGles(path, raw)
            path == "shaders/plezy/nvscaler/NVScaler.glsl" -> plezyNvScalerGles(raw)
            else -> raw
        }
        return if (adapted === raw) original else
            ("// Android OpenGL ES adaptation, 2026-11-24. Original notices follow.\n" + adapted).toByteArray()
    }

    private fun window(all: List<Sample>, start: Long, end: Long, duration: Long): JSONObject {
        val samples = all.filter { it.ms in start until end }
        fun counter(get: (Sample) -> Double?): Any {
            val values = samples.mapNotNull(get)
            return if (values.size < 2) JSONObject.NULL else values.zipWithNext().sumOf { (a, b) -> (b - a).coerceAtLeast(0.0) }
        }
        fun progress(get: (Sample) -> Double?): Any {
            val values = samples.mapNotNull(get)
            return if (values.size < 2) JSONObject.NULL else values.zipWithNext().sumOf { (a, b) ->
                if (b >= a) b - a else if (a > duration * .5 && b < duration * .5) duration - a + b else 0.0
            }
        }
        return JSONObject().put("sampleCount", samples.size)
            .put("observedWallMs", if (samples.size > 1) samples.last().ms - samples.first().ms else JSONObject.NULL)
            .put("clockProgressMs", progress { it.clock }).put("videoPtsProgressMs", progress { it.videoPts })
            .put("voDropDelta", counter { it.voDrops }).put("decoderDropDelta", counter { it.decoderDrops })
            .put("voDelayedDelta", counter { it.delayed }).put("mistimedDelta", counter { it.mistimed })
            .put("maxAbsAvsyncSeconds", samples.mapNotNull { it.avsync?.let(::abs) }.maxOrNull() ?: JSONObject.NULL)
            .put("bufferingSamples", samples.count { it.state == Player.STATE_BUFFERING })
            .put("cachePausedSamples", samples.count { it.cachePaused })
    }

    private fun pixels(surface: SurfaceView?): JSONObject {
        if (surface == null || !surface.holder.surface.isValid) return JSONObject().put("status", "no_surface")
        val bitmap = Bitmap.createBitmap(48, 27, Bitmap.Config.ARGB_8888)
        val ready = CountDownLatch(1)
        var status = PixelCopy.ERROR_UNKNOWN
        PixelCopy.request(surface, bitmap, { status = it; ready.countDown() }, Handler(Looper.getMainLooper()))
        val completed = ready.await(2, TimeUnit.SECONDS)
        val values = IntArray(48 * 27)
        if (completed && status == PixelCopy.SUCCESS) bitmap.getPixels(values, 0, 48, 0, 0, 48, 27)
        if (completed) bitmap.recycle()
        val luma = values.map { argb ->
            ((argb ushr 16 and 255) * 54 + (argb ushr 8 and 255) * 183 + (argb and 255) * 19) / 256
        }
        return JSONObject().put("status", if (completed) status else "timeout").put("distinctColors", values.toSet().size)
            .put("meanLuma", luma.average()).put("litFraction", luma.count { it > 16 }.toDouble() / luma.size)
    }

    private fun thermal(context: Context): Int = if (Build.VERSION.SDK_INT >= 29)
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus else -1
    private fun number(name: String): Double? = MPVLib.getPropertyDouble(name)?.takeIf { it.isFinite() }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private data class Source(val id: String, val asset: String, val durationMs: Long)
    private data class Case(val source: Source, val name: String, val shader: String?, val realtime: Boolean) { val id get() = "${source.id}-$name" }
    private data class Sample(val ms: Long, val clock: Double?, val videoPts: Double?, val voDrops: Double?, val decoderDrops: Double?,
        val delayed: Double?, val mistimed: Double?, val avsync: Double?, val state: Int, val cache: Double?, val cachePaused: Boolean) {
        fun json() = JSONObject().put("ms", ms).put("clockMs", clock ?: JSONObject.NULL).put("videoPtsMs", videoPts ?: JSONObject.NULL)
            .put("voDrops", voDrops ?: JSONObject.NULL).put("decoderDrops", decoderDrops ?: JSONObject.NULL)
            .put("voDelayed", delayed ?: JSONObject.NULL).put("mistimed", mistimed ?: JSONObject.NULL)
            .put("avsyncSeconds", avsync ?: JSONObject.NULL).put("state", state).put("cacheSeconds", cache ?: JSONObject.NULL).put("cachePaused", cachePaused)
    }
}
