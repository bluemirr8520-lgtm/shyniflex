package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.RED_TONE_RANGE
import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.BALANCED_SDR_GLSL
import io.mirr.shynigsy.player.LIGHT_SPATIAL_GLSL
import io.mirr.shynigsy.player.SpatialLoadMode
import io.mirr.shynigsy.player.HdrMidtones
import io.mirr.shynigsy.player.SHARPNESS_GLSL
import io.mirr.shynigsy.player.SHARPNESS_RANGE
import io.mirr.shynigsy.player.DeviceColorCalibration
import io.mirr.shynigsy.player.androidQualityMode
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

internal const val MPV_SHADER_CACHE_DIR = "mpv-plezy-shaders-v3"
internal const val MPV_DEVICE_COLOR_CACHE_LIMIT = 48
internal enum class MpvShaderFailure { SHADER, TEXTURE_ALLOCATION }

internal fun mpvShaderFailure(message: String): MpvShaderFailure? = when {
    message.contains("texture could not be created", true) ||
        message.contains("failed to create texture", true) ||
        message.contains("OpenGL error OUT_OF_MEMORY", true) ||
        message.contains("GL_OUT_OF_MEMORY", true) -> MpvShaderFailure.TEXTURE_ALLOCATION
    message.contains("shader source:", true) || message.contains("shader compile log (status=0)", true) ||
        message.contains("shader link log (status=0)", true) || message.contains("parsing user shader", true) ||
        message.contains("Unrecognized/unavailable FORMAT name", true) -> MpvShaderFailure.SHADER
    else -> null
}

private val sdrTransfers = setOf("bt.1886", "bt.709", "srgb", "gamma1.8", "gamma2.0", "gamma2.2", "gamma2.4", "gamma2.6", "gamma2.8", "prophoto")

/** HDR never uses the SDR controls. HDR10 has its own output-verified midtone pass. */
internal fun mpvHdrVideo(property: (String) -> String?): Boolean =
    property("video-params/gamma") in setOf("pq", "hlg") ||
        property("video-params/colormatrix") == "dolbyvision"

internal fun mpvManualSdrBlocked(loaded: Boolean, protectedContent: Boolean,
    property: (String) -> String?): Boolean = protectedContent || loaded && mpvHdrVideo(property)

internal fun effectiveMpvPictureSettings(settings: PictureSettings, eligible: Boolean,
    property: (String) -> String?): PictureSettings =
    if (eligible && !mpvHdrVideo(property)) settings else PictureSettings()

internal fun mpvBalancedSdrApplies(requested: Boolean, eligible: Boolean, property: (String) -> String?): Boolean =
    requested && eligible && sdrRedTone(1, property) > 0

/** Keep the saved selection while waiting for decoded SDR metadata. */
internal fun effectivePlezyShader(requested: String?, property: (String) -> String?): String? =
    requested?.takeIf { androidQualityMode(it) != null && sdrRedTone(1, property) > 0 }

/** Require decoded SDR colour information before changing red. Metadata may arrive after FILE_LOADED. */
internal fun sdrRedTone(requested: Int, property: (String) -> String?): Int {
    if (requested == 0) return 0
    val gamma = property("video-params/gamma") ?: return 0
    if (gamma !in sdrTransfers || mpvHdrVideo(property)) return 0
    if (property("video-params/primaries").orEmpty().contains("bt.2020") ||
        property("video-params/colormatrix").orEmpty().contains("bt.2020")) return 0
    return requested.coerceIn(RED_TONE_RANGE)
}

/** Limit dark-noise smoothing to decoded SDR; keep HDR and unknown transfers untouched. */
internal fun sdrDarkNoise(requested: Int, property: (String) -> String?): Int =
    sdrRedTone(requested.coerceIn(0, 2), property)

internal fun mpvSdrSharpness(requested: Int, eligible: Boolean, property: (String) -> String?): Int =
    if (requested > 0 && eligible && sdrRedTone(1, property) > 0) requested.coerceIn(SHARPNESS_RANGE) else 0

/** A held remote key may generate dozens of shader recompiles per second. Apply the first
 * change immediately, coalesce repeats until the fixed deadline, and never defer reset. */
internal fun deferMpvSharpness(previous: PictureSettings, next: PictureSettings, nowMs: Long, deadlineMs: Long): Boolean =
    nowMs < deadlineMs && previous.sharpness > 0 && next.sharpness > 0 &&
        next.sharpness != previous.sharpness && next == previous.copy(sharpness = next.sharpness)

/** One horizontal three-sample pass, independent of the library shader and colour hooks. */
private fun lightSpatialSource(level: Int, sharpness: Int): String {
    val noise = when (level) { 2 -> "0.7"; 1 -> "0.4"; else -> "0.0" }
    return """//!HOOK MAIN
        |//!BIND HOOKED
        |//!DESC SDR lightweight spatial filtering
        |$LIGHT_SPATIAL_GLSL
        |vec4 hook() {
        |    vec4 c = HOOKED_tex(HOOKED_pos);
        |    vec3 left = HOOKED_texOff(vec2(-1.0, 0.0)).rgb;
        |    vec3 right = HOOKED_texOff(vec2(1.0, 0.0)).rgb;
        |    vec3 filtered = lightSpatialSdr(c.rgb, left, right, $noise, $sharpness.0 / ${SHARPNESS_RANGE.last}.0);
        |    return vec4(filtered, c.a);
        |}
    """.trimMargin()
}

/** Generate a single MAIN pass. Sharing the five samples keeps sharpening independent of
 * the optional upscaler without needing another full-frame texture when denoising. */
private fun spatialShaderSource(level: Int, balanced: Boolean, sharpness: Int): String {
    val strength = if (level == 2) "0.70" else "0.40"
    val balancedFunctions = if (balanced) BALANCED_SDR_GLSL else ""
    val balancedOutput = if (balanced) "filtered = balancedSdr(filtered, left, right, up, down);" else ""
    val sharpnessFunctions = if (sharpness > 0) SHARPNESS_GLSL else ""
    val sharpnessOutput = if (sharpness > 0)
        "filtered = sharpenSdr(filtered, left, right, up, down, $sharpness.0 / ${SHARPNESS_RANGE.last}.0);" else ""
    val description = if (level > 0) "SDR dark-area spatial noise reduction" else "SDR spatial detail"
    val noiseFunctions = if (level == 0) "" else """
        |float luminance(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
        |vec4 sampleNeighbor(vec3 n, float center) {
        |    float weight = 1.0 - smoothstep(0.015, 0.09, abs(luminance(n) - center));
        |    return vec4(n * weight, weight);
        |}
    """.trimMargin()
    val noiseOutput = if (level == 0) "vec3 filtered = c.rgb;" else """
        |    float y = luminance(c.rgb);
        |    vec4 sum = vec4(c.rgb * 2.0, 2.0);
        |    sum += sampleNeighbor(left, y);
        |    sum += sampleNeighbor(right, y);
        |    sum += sampleNeighbor(up, y);
        |    sum += sampleNeighbor(down, y);
        |    float dark = 1.0 - smoothstep(0.10, 0.38, y);
        |    vec3 filtered = mix(c.rgb, sum.rgb / sum.a, dark * $strength);
    """.trimMargin()
    return """//!HOOK MAIN
        |//!BIND HOOKED
        |//!DESC $description
        |$balancedFunctions
        |$sharpnessFunctions
        |$noiseFunctions
        |vec4 hook() {
        |    vec4 c = HOOKED_tex(HOOKED_pos);
        |    vec3 left = HOOKED_texOff(vec2(-1.0, 0.0)).rgb;
        |    vec3 right = HOOKED_texOff(vec2(1.0, 0.0)).rgb;
        |    vec3 up = HOOKED_texOff(vec2(0.0, -1.0)).rgb;
        |    vec3 down = HOOKED_texOff(vec2(0.0, 1.0)).rgb;
        |    $noiseOutput
        |    $balancedOutput
        |    $sharpnessOutput
        |    return vec4(filtered, c.a);
        |}
    """.trimMargin()
}

internal fun redToneShaderSource(redTone: Int): String {
    val amount = -redTone.coerceIn(RED_TONE_RANGE)
    return """//!HOOK MAIN
        |//!BIND HOOKED
        |//!DESC SDR red balance
        |vec4 hook() {
        |    vec4 c = HOOKED_tex(HOOKED_pos);
        |    c.r = clamp(c.r + ($amount.0 / 100.0) * (dot(c.gb, vec2(0.75, 0.25)) - c.r), 0.0, 1.0);
        |    return c;
        |}
    """.trimMargin()
}

/** All selection and native-option changes run on the player's main thread. Only asset I/O runs on the worker. */
internal class MpvShaderChain(
    private val directory: File,
    private val lookup: (String) -> List<String>,
    private val openAsset: (String) -> InputStream,
    capabilities: () -> MpvShaderGpu,
    private val post: (() -> Unit) -> Unit,
    private val setPaths: (List<File>) -> Unit,
    private val unavailable: (String) -> Unit,
    private val noiseUnavailable: () -> Unit = {},
    private val deviceColorUnavailable: () -> Unit = {},
    private val worker: ExecutorService = Executors.newSingleThreadExecutor(),
    private val midtonesUnavailable: () -> Unit = {},
    private val hdrPictureUnavailable: () -> Unit = {},
) {
    @Volatile private var midtones: File? = null
    private var midtoneProfile: HdrMidtones.Profile? = null
    private var hdrPicture: MpvHdrAdjustment? = null
    private var installedHdrPicture: MpvHdrAdjustment? = null
    private var midtonePending: Future<*>? = null
    private var midtoneGeneration = 0L
    val hdrMidtonesRequested: Boolean get() = !closed && midtoneProfile != null
    val activeHdrMidtones: Boolean get() = hdrMidtonesRequested && midtones != null
    val activeHdrPicture: Boolean get() = !closed && installedHdrPicture != null && midtones != null
    private val hdrRequested get() = midtoneProfile != null || hdrPicture != null
    private var installedLibraryGeneration = 0L
    private var library: List<File> = emptyList()
    private var tone: File? = null
    private var spatial: File? = null
    private var spatialKey: String? = null
    private var spatialGeneration = 0L
    private var spatialPending: Future<*>? = null
    private var omitSpatial = false
    @Volatile private var deviceColor: File? = null
    private var installedDeviceColor: DeviceColorCalibration? = null
    private var deviceColorValue = DeviceColorCalibration()
    private var deviceColorGeneration = 0L
    private var deviceColorPending: Future<*>? = null
    private var toneValue = 0
    private var tonePending: Future<*>? = null
    private var omitTone = false
    private var applied: List<File> = emptyList()
    private var requested: String? = null
    private var generation = 0L
    private var appliedRevision = 0L
    private val renderingGeneration = AtomicLong()
    private var pending: Future<*>? = null
    private var closed = false
    // Only this instance's single worker reads this map. A new APK starts a new process.
    private val extracted = mutableMapOf<String, File>()
    private val gpu by lazy(LazyThreadSafetyMode.NONE, capabilities)

    fun discardPreviousShaderCache(filesDir: File) {
        val oldLibraries = listOf("mpv-shader-library", "mpv-plezy-shaders", "mpv-plezy-shaders-v2")
            .map { File(filesDir, it) }
        val oldFilters = listOf("playback-denoise.glsl", "playback-denoise-1.glsl", "playback-denoise-2.glsl",
            "playback-denoise-3.glsl").map { File(filesDir, it) }
        if (oldLibraries.none { it.exists() } && oldFilters.none { it.exists() }) return
        worker.execute {
            oldFilters.forEach { if (it.isFile) it.delete() }
            val generatedName = Regex("""[0-9a-f]{64}\.glsl|shader-[0-9]+\.tmp""")
            for (oldLibrary in oldLibraries) {
                if (!oldLibrary.isDirectory || Files.isSymbolicLink(oldLibrary.toPath())) continue
                oldLibrary.listFiles()?.forEach { file ->
                    if (file.isFile && generatedName.matches(file.name)) file.delete()
                }
                oldLibrary.delete() // Succeeds only if the obsolete directory is empty.
            }
        }
    }

    fun select(id: String?) {
        if (closed || requested == id) return
        requested = id
        omitTone = false
        omitSpatial = false
        val request = ++generation
        pending?.cancel(true)
        if (id == null) {
            library = emptyList()
            installedLibraryGeneration = request
            apply()
            return
        }
        // Keep the installed chain playing until its entire replacement is ready.
        pending = worker.submit {
            val files = try {
                lookup(id).also { require(it.isNotEmpty()) }.map { path ->
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    extracted.getOrPut("asset:$path") { extract(path) }
                }
            } catch (_: InterruptedException) {
                return@submit
            } catch (_: Exception) {
                emptyList()
            }
            post {
                if (!closed && generation == request) {
                    library = files
                    installedLibraryGeneration = request
                    apply()
                    if (files.isEmpty()) unavailable(id)
                }
            }
        }
    }

    fun setRedTone(value: Int) {
        if (closed || value == toneValue) return
        toneValue = value
        omitTone = false
        tonePending?.cancel(true)
        if (value == 0) {
            tone = null
            apply()
            return
        }
        tonePending = worker.submit {
            val file = try {
                extracted.getOrPut("red:$value") { store(redToneShaderSource(value).toByteArray(Charsets.UTF_8)) }
            } catch (_: IOException) { null }
            post {
                if (!closed && value == toneValue) {
                    tone = file
                    apply()
                }
            }
        }
    }

    fun setSpatialEffects(darkNoise: Int, balanced: Boolean = false, sharpness: Int = 0,
        mode: SpatialLoadMode = SpatialLoadMode.FULL) {
        val level = darkNoise.coerceIn(0, 2)
        val detail = sharpness.coerceIn(SHARPNESS_RANGE)
        val fullBalance = balanced && mode == SpatialLoadMode.FULL
        val key = if (mode == SpatialLoadMode.BYPASS || level == 0 && !fullBalance && detail == 0) null
            else "spatial:$mode:$level:$fullBalance:$detail"
        if (closed || key == spatialKey) return
        spatialKey = key
        val ticket = ++spatialGeneration
        spatialPending?.cancel(true)
        // Off/HDR must clear immediately. For a strength change, replace in one step so
        // the screen never flashes an unfiltered frame while the worker prepares the hook.
        if (key == null) {
            spatial = null
            omitSpatial = false
            apply()
            return
        }
        spatialPending = worker.submit {
            val file = try {
                extracted.getOrPut(key) {
                    val source = if (mode == SpatialLoadMode.LIGHT) lightSpatialSource(level, detail)
                        else spatialShaderSource(level, fullBalance, detail)
                    store(source.toByteArray(Charsets.UTF_8))
                }
            } catch (_: IOException) { null }
            post {
                if (!closed && ticket == spatialGeneration) {
                    spatial = file
                    omitSpatial = false
                    apply()
                    if (file == null) noiseUnavailable()
                }
            }
        }
    }

    /** Swap a completed OUTPUT hook in one step so drags never flash an uncorrected frame. */
    fun setDeviceColor(value: DeviceColorCalibration) {
        val requested = value.normalized()
        if (closed || requested == deviceColorValue) return
        deviceColorValue = requested
        val ticket = ++deviceColorGeneration
        deviceColorPending?.cancel(true)
        if (requested.isNeutral) {
            installedDeviceColor = null
            deviceColor = null
            apply()
            return
        }
        deviceColorPending = worker.submit {
            val file = try {
                cachedDeviceColor(requested)
            } catch (_: Exception) { null }
            post {
                if (!closed && ticket == deviceColorGeneration && requested == deviceColorValue) {
                    installedDeviceColor = requested.takeIf { file != null }
                    deviceColor = file
                    apply()
                    if (file == null) deviceColorUnavailable()
                }
            }
        }
    }

    /** Frame analysis waits until the exact manual transform used for inversion is installed. */
    fun deviceColorReady(value: DeviceColorCalibration): Boolean {
        val requested = value.normalized()
        return !closed && requested == deviceColorValue &&
            (requested.isNeutral || (installedDeviceColor == requested && deviceColor != null && !hdrRequested))
    }

    /** The HDR hook is exclusive. A surface or source change invalidates any late worker reply. */
    fun setHdrMidtones(profile: HdrMidtones.Profile?, controls: MpvHdrAdjustment? = null) {
        if (closed || profile == midtoneProfile && controls == hdrPicture) return
        val stageChanged = (profile == null) != (midtoneProfile == null) ||
            (controls != null && hdrPicture != null && controls.signal != hdrPicture?.signal)
        midtoneProfile = profile
        hdrPicture = controls
        val ticket = ++midtoneGeneration
        midtonePending?.cancel(true)
        if (!hdrRequested || stageChanged) {
            installedHdrPicture = null
            midtones = null
            apply()
            if (!hdrRequested) return
        }
        // Entering HDR must evict SDR effects, but moving the slider must leave
        // the previous PQ pass visible until the new one is ready, even at 0%.
        if (midtones == null) apply()
        midtonePending = worker.submit {
            val file = try {
                if (controls != null) cachedHdrPicture(controls, profile)
                else extracted.getOrPut("pq:${checkNotNull(profile).gainPercent}") {
                    store(mpvMidtoneSource(checkNotNull(profile)).toByteArray(Charsets.UTF_8))
                }
            } catch (_: IOException) { null }
            post {
                if (!closed && ticket == midtoneGeneration) {
                    midtones = file
                    installedHdrPicture = controls
                    apply()
                    if (file == null) {
                        if (controls != null) hdrPictureUnavailable() else midtonesUnavailable()
                    }
                }
            }
        }
    }

    private fun apply() {
        val paths = if (hdrRequested) listOfNotNull(midtones) else
            (if (omitSpatial) emptyList() else listOfNotNull(spatial)) + library +
            (if (omitTone) emptyList() else listOfNotNull(tone)) +
            listOfNotNull(deviceColor)
        if (applied != paths) {
            applied = paths
            appliedRevision++
            renderingGeneration.set(if (paths.isEmpty()) 0 else appliedRevision)
            setPaths(paths)
        }
    }

    fun close() {
        closed = true
        renderingGeneration.set(0)
        pending?.cancel(true)
        tonePending?.cancel(true)
        spatialPending?.cancel(true)
        deviceColorPending?.cancel(true)
        midtonePending?.cancel(true)
        worker.shutdownNow()
    }

    /** Native renderer errors arrive on the JNI event thread. A newer selection always wins. */
    fun rendererFailed(failure: MpvShaderFailure = MpvShaderFailure.SHADER) {
        val ticket = renderingGeneration.get()
        if (ticket == 0L || !renderingGeneration.compareAndSet(ticket, 0)) return
        post {
            val id = requested
            if (!closed && appliedRevision == ticket && midtones != null) {
                val failedPicture = installedHdrPicture
                installedHdrPicture = null
                midtones = null
                apply()
                if (failedPicture == hdrPicture) {
                    if (failedPicture != null) hdrPictureUnavailable() else midtonesUnavailable()
                }
            } else if (!closed && appliedRevision == ticket && generation == installedLibraryGeneration) {
                if (failure == MpvShaderFailure.TEXTURE_ALLOCATION && library.isNotEmpty() && id != null) {
                    library = emptyList()
                    apply()
                    unavailable(id)
                } else if (deviceColor != null) {
                    // An error from the old hook must not cancel a different pending profile.
                    val currentFailed = installedDeviceColor == deviceColorValue
                    installedDeviceColor = null
                    deviceColor = null
                    apply()
                    if (currentFailed) deviceColorUnavailable()
                } else if (!omitTone && tone != null) {
                    // An anonymous native error can belong to either hook. Retry the library alone
                    // before reporting a bad preset, including when only the SDR balance failed.
                    omitTone = true
                    apply()
                } else if (!omitSpatial && spatial != null) {
                    omitSpatial = true
                    omitTone = false
                    apply()
                    noiseUnavailable()
                } else if (library.isNotEmpty() && id != null) {
                    library = emptyList()
                    omitTone = false
                    omitSpatial = false
                    apply()
                    unavailable(id)
                }
            }
        }
    }

    private fun extract(path: String): File {
        require(path.startsWith("shaders/plezy/") && path.endsWith(".glsl"))
        require(path.none { it == '\\' || it == ':' || it.isISOControl() })
        require(path.split('/').all { it.isNotBlank() && it != "." && it != ".." })
        val original = openAsset(path).use { it.readBytes() }
        require(original.isNotEmpty())
        val source = original.toString(Charsets.UTF_8)
        if (source.contains("//!COMPUTE") || source.contains("//!TEXTURE") || source.contains("#extension") || source.contains("textureGather")) {
            gpu.checkRequirements(source)
        }
        return store(original)
    }

    // mpv caches each shader body by its pathname. Never overwrite a fixed slot
    // with another gain. The four live sliders have many possible combinations.
    // Bound each generated cache separately and never evict a file still in use.
    private val colorDirectory = File(directory, "device-color-v1")
    private val colorFiles = linkedMapOf<File, DeviceColorCalibration?>()
    private val hdrDirectory = File(directory, "hdr-picture-v1")
    private val hdrFiles = linkedMapOf<File, Pair<MpvHdrAdjustment, HdrMidtones.Profile?>?>()
    private val generatedName = Regex("[0-9a-f]{64}\\.glsl")

    private fun cachedDeviceColor(profile: DeviceColorCalibration): File =
        cachedProfile(colorDirectory, colorFiles, profile, { deviceColor }, "SDR device colour calibration") {
            mpvDeviceColorShaderSource(profile)
        }

    private fun cachedHdrPicture(controls: MpvHdrAdjustment, profile: HdrMidtones.Profile?): File =
        cachedProfile(hdrDirectory, hdrFiles, controls to profile, { midtones }, "HDR manual picture adjustment") {
            mpvHdrShaderSource(controls, profile)
        }

    private fun <T : Any> cachedProfile(cache: File, files: LinkedHashMap<File, T?>, profile: T,
        installed: () -> File?, description: String, source: () -> String): File {
        if (Files.isSymbolicLink(directory.toPath()) || Files.isSymbolicLink(cache.toPath()))
            throw IOException("Invalid shader directory")
        if (files.isEmpty()) {
            cache.listFiles()?.filter { generatedName.matches(it.name) }
                ?.sortedBy { it.lastModified() }?.forEach { files[it] = null }
        }
        val file = files.entries.firstOrNull { it.value == profile }?.key
            ?.takeIf { it.isFile && !Files.isSymbolicLink(it.toPath()) }
            ?: store(source().toByteArray(Charsets.UTF_8), cache)
        files.remove(file)
        files[file] = profile
        while (files.size > MPV_DEVICE_COLOR_CACHE_LIMIT) {
            val oldest = files.keys.first { it != installed() && it != file }
            files.remove(oldest)
            // Verify ownership even on a cold cache. Ignore unrelated or changed files.
            if (!Files.isSymbolicLink(oldest.toPath()) && oldest.isFile && oldest.length() in 1L..4096L) {
                val bytes = runCatching { oldest.readBytes() }.getOrNull() ?: continue
                val header = "//!BIND HOOKED\n//!DESC $description\n"
                val shader = bytes.toString(Charsets.UTF_8)
                if (oldest.nameWithoutExtension == shaderDigest(bytes) &&
                    (shader.startsWith("//!HOOK OUTPUT\n$header") ||
                        cache == hdrDirectory && shader.startsWith("//!HOOK MAIN\n$header"))) {
                    oldest.delete()
                }
            }
        }
        return file
    }

    private fun shaderDigest(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun store(bytes: ByteArray, directory: File = this.directory): File {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("Shader directory")
        val digest = shaderDigest(bytes)
        val target = File(directory, "$digest.glsl")
        if (Files.isSymbolicLink(target.toPath())) throw IOException("Invalid shader file")
        if (target.isFile && target.length() == bytes.size.toLong() && target.readBytes().contentEquals(bytes)) return target
        if ((directory == colorDirectory || directory == hdrDirectory) && target.exists())
            throw IOException("Unexpected calibration cache entry")
        val temporary = File.createTempFile("shader-", ".tmp", directory)
        try {
            temporary.writeBytes(bytes)
            try {
                Files.move(temporary.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), target.toPath(), REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
        return target
    }
}

internal data class MpvShaderGpu(
    val esMajor: Int = 0,
    val maxGroupX: Int = 0,
    val maxGroupY: Int = 0,
    val maxInvocations: Int = 0,
    val maxTextureSize: Int = 0,
    val max3dTextureSize: Int = 0,
    val extensions: Set<String> = emptySet(),
) {
    fun checkRequirements(source: String) {
        // A guarded texture gather has a normal sampling fallback.
        if ("textureGather" in source && "ifdef HOOKED_gather" !in source && "defined(HOOKED_gather)" !in source) {
            require(maxInvocations > 0 || "GL_EXT_texture_gather" in extensions)
        }
        var textureFormat = ""
        var linear = true
        fun checkFilter() {
            if (linear && textureFormat.endsWith("32f")) require("GL_OES_texture_float_linear" in extensions)
            if (linear && textureFormat.endsWith("16f")) require(esMajor >= 3 || "GL_OES_texture_half_float_linear" in extensions)
        }
        for (line in source.lineSequence().map(String::trim)) {
            when {
                line.startsWith("//!TEXTURE ") -> {
                    checkFilter()
                    textureFormat = ""
                    linear = true
                }
                line.startsWith("//!COMPUTE ") -> {
                    val dimensions = line.substringAfter(' ').trim().split(whitespace).map(String::toInt)
                    require(dimensions.size == 2 || dimensions.size == 4)
                    val (x, y) = dimensions.takeLast(2)
                    require(x in 1..maxGroupX && y in 1..maxGroupY && x.toLong() * y <= maxInvocations)
                }
                line.startsWith("//!SIZE ") -> {
                    val dimensions = line.substringAfter(' ').trim().split(whitespace).map(String::toInt)
                    val limit = if (dimensions.size == 3) max3dTextureSize else maxTextureSize
                    require(dimensions.all { it in 1..limit })
                }
                line.startsWith("//!FORMAT ") -> {
                    val format = line.substringAfter(' ').trim().lowercase()
                    if (format.endsWith("32f")) require(esMajor >= 3 || "GL_OES_texture_float" in extensions)
                    if (format.endsWith("16f")) require(esMajor >= 3 || "GL_OES_texture_half_float" in extensions)
                    textureFormat = format
                }
                line.startsWith("//!FILTER ") -> linear = line.substringAfter(' ').trim().equals("LINEAR", ignoreCase = true)
                line.startsWith("#extension") -> requiredExtension.find(line)?.let {
                    require(it.groupValues[1] in extensions)
                }
            }
        }
        checkFilter()
    }

    private companion object {
        val whitespace = Regex("\\s+")
        val requiredExtension = Regex("""^#extension\s+(\w+)\s*:\s*require\b""")
    }
}
