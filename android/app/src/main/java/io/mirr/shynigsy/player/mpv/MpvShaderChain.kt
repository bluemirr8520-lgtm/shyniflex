package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.RED_TONE_RANGE
import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.BALANCED_SDR_GLSL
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

internal const val PLEZY_NVSCALER_ID = "plezy/nvscaler"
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

/** HDR retains mpv's normal color processing, without app-authored picture corrections. */
internal fun mpvHdrVideo(property: (String) -> String?): Boolean =
    property("video-params/gamma") in setOf("pq", "hlg") ||
        property("video-params/colormatrix") == "dolbyvision"

internal fun effectiveMpvPictureSettings(settings: PictureSettings, eligible: Boolean,
    property: (String) -> String?): PictureSettings =
    if (eligible && !mpvHdrVideo(property)) settings else PictureSettings()

internal fun mpvBalancedSdrApplies(requested: Boolean, eligible: Boolean, property: (String) -> String?): Boolean =
    requested && eligible && sdrRedTone(1, property) > 0

/** Plezy skips NVScaler when decoded HDR colour information becomes available. Retain the requested
 * preset in preferences so a subsequent SDR title automatically restores it. */
internal fun effectivePlezyShader(requested: String?, property: (String) -> String?): String? {
    if (androidQualityMode(requested) != null) return requested.takeIf { sdrRedTone(1, property) > 0 }
    if (requested != PLEZY_NVSCALER_ID) return requested
    if (property("video-params/colormatrix")?.contains("bt.2020") == true ||
        property("video-params/primaries")?.contains("bt.2020") == true) return null
    val gamma = property("video-params/gamma").orEmpty()
    return requested.takeUnless { "pq" in gamma || "hlg" in gamma }
}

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

/** A light, edge-aware spatial filter. It does not average consecutive frames. */
internal fun darkNoiseShaderSource(level: Int, balanced: Boolean = false): String {
    val strength = when (level.coerceIn(0, 2)) { 1 -> "0.40"; 2 -> "0.70"; else -> "0.0" }
    val balancedFunctions = if (balanced) BALANCED_SDR_GLSL else ""
    val balancedOutput = if (balanced) "filtered = balancedSdr(filtered, left, right, up, down);" else ""
    return """//!HOOK MAIN
        |//!BIND HOOKED
        |//!DESC SDR dark-area spatial noise reduction
        |$balancedFunctions
        |float luminance(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
        |vec4 sampleNeighbor(vec3 n, float center) {
        |    float weight = 1.0 - smoothstep(0.015, 0.09, abs(luminance(n) - center));
        |    return vec4(n * weight, weight);
        |}
        |vec4 hook() {
        |    vec4 c = HOOKED_tex(HOOKED_pos);
        |    vec3 left = HOOKED_texOff(vec2(-1.0, 0.0)).rgb;
        |    vec3 right = HOOKED_texOff(vec2(1.0, 0.0)).rgb;
        |    vec3 up = HOOKED_texOff(vec2(0.0, -1.0)).rgb;
        |    vec3 down = HOOKED_texOff(vec2(0.0, 1.0)).rgb;
        |    float y = luminance(c.rgb);
        |    vec4 sum = vec4(c.rgb * 2.0, 2.0);
        |    sum += sampleNeighbor(left, y);
        |    sum += sampleNeighbor(right, y);
        |    sum += sampleNeighbor(up, y);
        |    sum += sampleNeighbor(down, y);
        |    float dark = 1.0 - smoothstep(0.10, 0.38, y);
        |    vec3 filtered = mix(c.rgb, sum.rgb / sum.a, dark * $strength);
        |    $balancedOutput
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
) {
    /** Set by the owning player once after libmpv initialization; absent on the legacy runtime. */
    var nativeComputeStorage = false
    private data class PreparedShader(val file: File, val nativeCompute: Boolean = false)
    private val preparedLibrary = mutableMapOf<Pair<String, Boolean>, PreparedShader>()
    private val compatibilityOnly = mutableSetOf<String>()
    private var libraryUsesCompute = false
    private var installedLibraryGeneration = 0L
    private var library: List<File> = emptyList()
    private var tone: File? = null
    private var noise: File? = null
    private var noiseValue = 0
    private var noiseBalanced = false
    private var noiseGeneration = 0L
    private var noisePending: Future<*>? = null
    private var omitNoise = false
    private var deviceColor: File? = null
    private var deviceColorValue = DeviceColorCalibration()
    private var deviceColorGeneration = 0L
    private var deviceColorPending: Future<*>? = null
    private var omitDeviceColor = false
    private var toneValue = 0
    private var tonePending: Future<*>? = null
    private var omitTone = false
    private var applied: List<File> = emptyList()
    private var requested: String? = null
    private var realtime = false
    private var generation = 0L
    private var appliedRevision = 0L
    private val renderingGeneration = AtomicLong()
    private var pending: Future<*>? = null
    private var closed = false
    // Only this instance's single worker reads this map. A new APK starts a new process.
    private val extracted = mutableMapOf<String, File>()
    private val gpu by lazy(LazyThreadSafetyMode.NONE, capabilities)

    fun discardPreviousShaderCache(filesDir: File) {
        val oldLibrary = File(filesDir, "mpv-shader-library")
        val oldFilters = listOf("playback-denoise.glsl", "playback-denoise-1.glsl", "playback-denoise-2.glsl",
            "playback-denoise-3.glsl").map { File(filesDir, it) }
        if (!oldLibrary.exists() && oldFilters.none { it.exists() }) return
        worker.execute {
            oldFilters.forEach { if (it.isFile) it.delete() }
            if (!oldLibrary.isDirectory || Files.isSymbolicLink(oldLibrary.toPath())) return@execute
            val generatedName = Regex("""[0-9a-f]{64}\.glsl|shader-[0-9]+\.tmp""")
            oldLibrary.listFiles()?.forEach { file ->
                if (file.isFile && generatedName.matches(file.name)) file.delete()
            }
            oldLibrary.delete() // Succeeds only if the obsolete directory is empty.
        }
    }

    fun select(id: String?, useRealtime: Boolean = false) {
        if (closed || (requested == id && realtime == useRealtime)) return
        requested = id
        realtime = useRealtime
        omitTone = false
        omitNoise = false
        prepareLibrary()
    }

    private fun prepareLibrary() {
        val id = requested
        val useRealtime = realtime
        val request = ++generation
        pending?.cancel(true)
        if (id == null) {
            library = emptyList()
            libraryUsesCompute = false
            installedLibraryGeneration = request
            apply()
            return
        }
        val allowCompute = nativeComputeStorage && id !in compatibilityOnly
        // Keep the installed chain playing until its entire replacement is ready.
        pending = worker.submit {
            val files = try {
                val original = lookup(id).also { require(it.isNotEmpty()) }
                if (useRealtime) listOf(PreparedShader(extracted.getOrPut("realtime:$id") {
                    store(realtimeShaderSource(id).toByteArray(Charsets.UTF_8))
                })) else original.map { path ->
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    preparedLibrary.getOrPut(path to allowCompute) { extract(path, allowCompute) }
                }
            } catch (_: InterruptedException) {
                return@submit
            } catch (_: Exception) {
                emptyList()
            }
            post {
                if (!closed && generation == request) {
                    library = files.map { it.file }
                    libraryUsesCompute = files.any { it.nativeCompute }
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

    fun setDarkNoise(value: Int, balanced: Boolean = false) {
        val requested = value.coerceIn(0, 2)
        if (closed || (requested == noiseValue && balanced == noiseBalanced)) return
        noiseValue = requested
        noiseBalanced = balanced
        val ticket = ++noiseGeneration
        omitNoise = false
        noisePending?.cancel(true)
        // Clear the previous spatial filter before an off/HDR transition or a new request.
        noise = null
        apply()
        if (requested == 0 && !balanced) {
            return
        }
        noisePending = worker.submit {
            val file = try {
                extracted.getOrPut("dark-noise:$requested:$balanced") {
                    store(darkNoiseShaderSource(requested, balanced).toByteArray(Charsets.UTF_8))
                }
            } catch (_: IOException) { null }
            post {
                if (!closed && ticket == noiseGeneration && requested == noiseValue && balanced == noiseBalanced) {
                    noise = file
                    apply()
                    if (file == null) noiseUnavailable()
                }
            }
        }
    }

    /** The final OUTPUT hook is static between manual profile changes; auto matching uses native EQ. */
    fun setDeviceColor(value: DeviceColorCalibration) {
        val requested = value.normalized()
        if (closed || requested == deviceColorValue) return
        deviceColorValue = requested
        val ticket = ++deviceColorGeneration
        omitDeviceColor = false
        deviceColorPending?.cancel(true)
        deviceColor = null
        apply()
        if (requested.isNeutral) return
        deviceColorPending = worker.submit {
            val file = try {
                extracted.getOrPut("device-color:$requested") {
                    store(mpvDeviceColorShaderSource(requested).toByteArray(Charsets.UTF_8))
                }
            } catch (_: Exception) { null }
            post {
                if (!closed && ticket == deviceColorGeneration && requested == deviceColorValue) {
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
            (requested.isNeutral || (deviceColor != null && !omitDeviceColor))
    }

    private fun apply() {
        val paths = (if (omitNoise) emptyList() else listOfNotNull(noise)) + library +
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
        noisePending?.cancel(true)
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
                    // Both implementations allocate feature textures for the same network.
                    // Drop the preset before drawing again when the renderer cannot allocate them.
                    library = emptyList()
                    libraryUsesCompute = false
                    apply()
                    unavailable(id)
                } else if (libraryUsesCompute && id != null) {
                    // A driver can reject a valid compute shader. Retry the same preset's
                    // fragment implementation without changing the user's optimization setting.
                    compatibilityOnly.add(id)
                    library = emptyList()
                    libraryUsesCompute = false
                    apply()
                    prepareLibrary()
                } else if (!omitDeviceColor && deviceColor != null) {
                    // A GPU error must leave usable video, not retry the same calibration each frame.
                    omitDeviceColor = true
                    apply()
                    deviceColorUnavailable()
                } else if (!omitTone && tone != null) {
                    // An anonymous native error can belong to either hook. Retry the library alone
                    // before reporting a bad preset, including when only the SDR balance failed.
                    omitTone = true
                    apply()
                } else if (!omitNoise && noise != null) {
                    omitNoise = true
                    omitTone = false
                    apply()
                    noiseUnavailable()
                } else if (library.isNotEmpty() && id != null) {
                    library = emptyList()
                    omitTone = false
                    omitNoise = false
                    apply()
                    unavailable(id)
                }
            }
        }
    }

    private fun extract(path: String, allowCompute: Boolean): PreparedShader {
        require(path.startsWith("shaders/plezy/") && path.endsWith(".glsl"))
        require(path.none { it == '\\' || it == ':' || it.isISOControl() })
        require(path.split('/').all { it.isNotBlank() && it != "." && it != ".." })
        val original = openAsset(path).use { it.readBytes() }
        require(original.isNotEmpty())
        val raw = original.toString(Charsets.UTF_8)
        val nvScaler = path == "shaders/plezy/nvscaler/NVScaler.glsl"
        val artCnn = path.startsWith("shaders/plezy/artcnn/")
        if (allowCompute && (artCnn || nvScaler) && !gpu.usesArtcnnFragment(path) && "//!COMPUTE " in raw &&
            (!nvScaler || gpu.maxSharedMemoryBytes >= 21_776) &&
            runCatching { gpu.checkRequirements(raw) }.isSuccess) {
            val bytes = plezyComputeGles(path, raw) { asset -> openAsset(asset).use { it.readBytes() } }
            return PreparedShader(store(bytes), nativeCompute = true)
        }
        val source = when {
            artCnn -> plezyArtcnnGles(path, raw)
            nvScaler -> plezyNvScalerGles(raw)
            else -> raw
        }
        val bytes = if (source === raw) original else
            ("// Android OpenGL ES adaptation, 2026-11-24. Original notices follow.\n" + source).toByteArray(Charsets.UTF_8)
        if (source.contains("//!COMPUTE") || source.contains("//!TEXTURE") || source.contains("#extension") || source.contains("textureGather")) {
            gpu.checkRequirements(source)
        }
        return PreparedShader(store(bytes))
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
    val maxSharedMemoryBytes: Int = 0,
    val renderer: String = "",
) {
    // Adreno stalls on the packed 16-channel compute path and can render the 32-channel
    // variant black. Both use the same model in separate full-resolution feature planes.
    fun usesArtcnnFragment(path: String): Boolean =
        renderer.contains("Adreno", ignoreCase = true) && path.startsWith("shaders/plezy/artcnn/ArtCNN_C4F")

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
