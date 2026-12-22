package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.RED_TONE_RANGE
import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.BALANCED_SDR_GLSL
import io.mirr.shynigsy.player.SHARPNESS_GLSL
import io.mirr.shynigsy.player.SHARPNESS_RANGE
import io.mirr.shynigsy.player.DeviceColorCalibration
import io.mirr.shynigsy.player.AndroidQualityMode
import io.mirr.shynigsy.player.HdrPictureSettings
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

/** HDR must never inherit an SDR preset, shader or automatic color adjustment. */
internal fun mpvHdrVideo(property: (String) -> String?): Boolean =
    property("video-params/gamma") in setOf("pq", "hlg") ||
        property("video-params/colormatrix") == "dolbyvision"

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
    private val hdrSaturationUnavailable: () -> Unit = {},
    private val hdrShaderUnavailable: (String) -> Unit = {},
    private val hdrSpatialUnavailable: () -> Unit = {},
    private val worker: ExecutorService = Executors.newSingleThreadExecutor(),
) {
    private var installedLibraryGeneration = 0L
    private var library: List<File> = emptyList()
    private var tone: File? = null
    private var spatial: File? = null
    private var spatialKey: String? = null
    private var hdrSpatial = false
    private var spatialShaderId: String? = null
    private var spatialGeneration = 0L
    private var spatialPending: Future<*>? = null
    private var omitSpatial = false
    private var deviceColor: File? = null
    private var deviceColorValue = DeviceColorCalibration()
    private var hdrSaturation = 0
    private var deviceColorGeneration = 0L
    private var deviceColorPending: Future<*>? = null
    private var omitDeviceColor = false
    private var toneValue = 0
    private var tonePending: Future<*>? = null
    private var omitTone = false
    private var applied: List<File> = emptyList()
    private var requested: String? = null
    private var hdrLibrary = false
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

    /** Only the bounded geometric upscaler is shared with SDR. Fold HDR detail and
     * debanding into the denoise/sharpness pass, ahead of any output resizing. */
    fun setHdrEffects(settings: HdrPictureSettings, rgbSaturation: Int) {
        val value = settings.normalized().takeIf { it.active } ?: HdrPictureSettings()
        val mode = androidQualityMode(value.libraryShaderId)
        val upscale = mode == AndroidQualityMode.UPSCALE
        select(value.libraryShaderId.takeIf { upscale }, hdr = true)
        setRedTone(0)
        setSpatialEffects(value.darkNoise, sharpness = value.sharpness, hdr = true,
            shaderId = value.libraryShaderId.takeIf { mode != null && !upscale })
        setDeviceColor(DeviceColorCalibration(), if (value.active) rgbSaturation else 0)
    }

    fun select(id: String?, hdr: Boolean = false) {
        if (closed || requested == id && hdr == hdrLibrary) return
        val changedDomain = hdrLibrary != hdr
        hdrLibrary = hdr
        requested = id
        omitTone = false
        omitSpatial = false
        val request = ++generation
        pending?.cancel(true)
        if (id == null || changedDomain) {
            library = emptyList()
            installedLibraryGeneration = request
            apply()
        }
        if (id == null) return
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
                    if (files.isEmpty()) reportLibraryFailure(id)
                }
            }
        }
    }

    private fun reportLibraryFailure(id: String) {
        if (hdrLibrary) hdrShaderUnavailable(id) else unavailable(id)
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
        hdr: Boolean = false, shaderId: String? = null) {
        val level = darkNoise.coerceIn(0, 2)
        val detail = sharpness.coerceIn(SHARPNESS_RANGE)
        val key = if (level == 0 && !balanced && detail == 0 && shaderId == null) null
            else "spatial:$hdr:$level:$balanced:$detail:$shaderId"
        if (closed || key == spatialKey) return
        val changedDomain = hdrSpatial != hdr
        hdrSpatial = hdr
        spatialKey = key
        val ticket = ++spatialGeneration
        spatialPending?.cancel(true)
        // Off or a change between HDR and SDR must clear immediately. For a strength change,
        // the screen never flashes an unfiltered frame while the worker prepares the hook.
        if (key == null || changedDomain) {
            spatial = null
            spatialShaderId = null
            omitSpatial = false
            apply()
        }
        if (key == null) return
        spatialPending = worker.submit {
            val file = try {
                extracted.getOrPut(key) {
                    val source = if (hdr) mpvHdrSpatialShaderSource(level, detail, shaderId)
                        else spatialShaderSource(level, balanced, detail)
                    store(source.toByteArray(Charsets.UTF_8))
                }
            } catch (_: Exception) { null }
            post {
                if (!closed && ticket == spatialGeneration) {
                    spatial = file
                    spatialShaderId = shaderId
                    omitSpatial = false
                    apply()
                    if (file == null) reportSpatialFailure()
                }
            }
        }
    }

    private fun reportSpatialFailure() {
        val id = spatialShaderId
        when {
            !hdrSpatial -> noiseUnavailable()
            id != null -> hdrShaderUnavailable(id)
            else -> hdrSpatialUnavailable()
        }
    }

    /** The two color hooks are mutually exclusive. Switching sources cancels any
     * outstanding work, so an old HDR hook cannot appear over an SDR frame. */
    fun setDeviceColor(value: DeviceColorCalibration, hdrRgbSaturation: Int = 0) {
        val amount = hdrRgbSaturation.coerceIn(-100, 100)
        val requested = if (amount != 0) DeviceColorCalibration() else value.normalized()
        if (closed || requested == deviceColorValue && amount == hdrSaturation) return
        val replacingHdr = amount != 0 && hdrSaturation != 0
        hdrSaturation = amount
        deviceColorValue = requested
        val ticket = ++deviceColorGeneration
        omitDeviceColor = false
        deviceColorPending?.cancel(true)
        if (!replacingHdr) {
            deviceColor = null
            apply()
        }
        if (requested.isNeutral && amount == 0) return
        deviceColorPending = worker.submit {
            val file = try {
                val key = if (amount == 0) "device-color:$requested" else "hdr-saturation:$amount"
                extracted.getOrPut(key) {
                    val source = if (amount == 0) mpvDeviceColorShaderSource(requested)
                        else mpvHdrSaturationShaderSource(amount)
                    store(source.toByteArray(Charsets.UTF_8))
                }
            } catch (_: Exception) { null }
            post {
                if (!closed && ticket == deviceColorGeneration && requested == deviceColorValue) {
                    deviceColor = file
                    apply()
                    if (file == null) reportColorFailure()
                }
            }
        }
    }

    private fun reportColorFailure() {
        if (hdrSaturation != 0) hdrSaturationUnavailable() else deviceColorUnavailable()
    }

    /** Frame analysis waits until the exact manual transform used for inversion is installed. */
    fun deviceColorReady(value: DeviceColorCalibration): Boolean {
        val requested = value.normalized()
        return !closed && hdrSaturation == 0 && requested == deviceColorValue &&
            (requested.isNeutral || (deviceColor != null && !omitDeviceColor))
    }

    private fun apply() {
        val paths = (if (omitSpatial) emptyList() else listOfNotNull(spatial)) + library +
            (if (omitTone) emptyList() else listOfNotNull(tone)) +
            (if (omitDeviceColor) emptyList() else listOfNotNull(deviceColor))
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
        worker.shutdownNow()
    }

    /** Native renderer errors arrive on the JNI event thread. A newer selection always wins. */
    fun rendererFailed(failure: MpvShaderFailure = MpvShaderFailure.SHADER) {
        val ticket = renderingGeneration.get()
        if (ticket == 0L || !renderingGeneration.compareAndSet(ticket, 0)) return
        post {
            val id = requested
            if (!closed && appliedRevision == ticket && generation == installedLibraryGeneration) {
                if (failure == MpvShaderFailure.TEXTURE_ALLOCATION && library.isNotEmpty() && id != null) {
                    library = emptyList()
                    apply()
                    reportLibraryFailure(id)
                } else if (!omitDeviceColor && deviceColor != null) {
                    // A GPU error must leave usable video, not retry the same calibration each frame.
                    omitDeviceColor = true
                    apply()
                    reportColorFailure()
                } else if (!omitTone && tone != null) {
                    // An anonymous native error can belong to either hook. Retry the library alone
                    // before reporting a bad preset, including when only the SDR balance failed.
                    omitTone = true
                    apply()
                } else if (!omitSpatial && spatial != null) {
                    omitSpatial = true
                    omitTone = false
                    // Keep the rejected HDR key until the user changes spatial
                    // settings or playback resets. Resizing or removing the
                    // upscaler must not reinstall a known failing hook.
                    if (hdrSpatial) spatial = null
                    apply()
                    reportSpatialFailure()
                } else if (library.isNotEmpty() && id != null) {
                    library = emptyList()
                    omitTone = false
                    omitSpatial = false
                    apply()
                    reportLibraryFailure(id)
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

    private fun store(bytes: ByteArray): File {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("Shader directory")
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val target = File(directory, "$digest.glsl")
        if (target.isFile && target.length() == bytes.size.toLong() && target.readBytes().contentEquals(bytes)) return target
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
