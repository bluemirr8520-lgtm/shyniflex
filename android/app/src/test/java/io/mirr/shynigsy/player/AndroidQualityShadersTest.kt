package io.mirr.shynigsy.player

import java.io.File
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import org.junit.Assert.*
import org.junit.Test

class AndroidQualityShadersTest {
    @Test fun explicitIdsDoNotClaimImportedShaders() {
        assertEquals(AndroidQualityMode.UPSCALE, androidQualityMode("plezy/quality_upscale"))
        assertEquals(AndroidQualityMode.DETAIL, androidQualityMode("plezy/quality_detail"))
        assertEquals(AndroidQualityMode.DEBAND, androidQualityMode("plezy/quality_deband"))
        for (id in listOf(null, "", "quality_upscale", "plezy/nvscaler", "plezy/artcnn_c4f16_neutral"))
            assertNull(androidQualityMode(id))
    }

    @Test fun outputGeometryPreservesAspectAndFitsTheActualSurfaceWithoutFixedCaps() {
        val fixtures = mapOf((640 to 360) to (1920 to 1080), (1280 to 720) to (1920 to 1080),
            (720 to 1280) to (720 to 1280), (960 to 960) to (1080 to 1080),
            (1280 to 544) to (1920 to 816), (3840 to 2160) to (3840 to 2160),
            (1920 to 1080) to (1920 to 1080), (0 to 720) to (0 to 720))
        for ((input, expected) in fixtures) {
            assertEquals(expected, androidQualityOutputSize(AndroidQualityMode.UPSCALE, input.first, input.second, 1920, 1080))
            for (mode in listOf(AndroidQualityMode.DETAIL, AndroidQualityMode.DEBAND))
                assertEquals(input, androidQualityOutputSize(mode, input.first, input.second, 1920, 1080))
        }
        assertEquals(3840 to 2160, androidQualityOutputSize(AndroidQualityMode.UPSCALE, 640, 360, 3840, 2160))
        assertEquals(2160 to 3840, androidQualityOutputSize(AndroidQualityMode.UPSCALE, 360, 640, 2160, 3840))
        assertEquals(1280 to 720, androidQualityOutputSize(AndroidQualityMode.UPSCALE, 1280, 720, 0, 0))
        for (w in 1..2400 step 37) for (h in 1..2400 step 53) {
            val (ow, oh) = androidQualityOutputSize(AndroidQualityMode.UPSCALE, w, h, 3840, 2160)
            assertTrue(ow >= w && oh >= h)
            if (ow != w || oh != h) {
                assertTrue(ow <= 3840 && oh <= 2160)
                assertTrue("Aspect quantization must stay within one pixel per axis", abs(ow.toDouble() * h - oh.toDouble() * w) <= max(w, h))
            }
        }
    }

    @Test fun mpvMetadataUsesSupportedRpnAndExactlyOnePassWithMatchingGeometry() {
        val shader = androidQualityMpvShader(AndroidQualityMode.UPSCALE)
        val passes = shader.split("//!DESC ").drop(1)
        assertEquals(2, passes.size)
        fun header(pass: String, name: String) = pass.lineSequence().single { it.startsWith("//!$name ") }.substringAfter(' ')
        for (pass in passes) for (name in listOf("WHEN", "WIDTH", "HEIGHT"))
            assertTrue("MPV v0.40.0 RPN is limited to 32 tokens", header(pass, name).split(' ').size <= 32)
        for (w in listOf(1, 320, 540, 640, 720, 959, 960, 961, 1079, 1080, 1280, 1920, 2560, 3840))
            for (h in listOf(1, 360, 540, 541, 720, 960, 1080, 1280, 1920, 2160)) {
                val values = mapOf("NATIVE.w" to w.toDouble(), "NATIVE.h" to h.toDouble(), "OUTPUT.w" to 8000.0, "OUTPUT.h" to 8000.0)
                val active = passes.filter { rpn(header(it, "WHEN"), values) != 0.0 }
                val expected = androidQualityOutputSize(AndroidQualityMode.UPSCALE, w, h, 8000, 8000)
                assertEquals("$w x $h", if (expected == w to h) 0 else 1, active.size)
                if (active.isNotEmpty()) {
                    assertEquals(expected.first, rpn(header(active.single(), "WIDTH"), values).toInt())
                    assertEquals(expected.second, rpn(header(active.single(), "HEIGHT"), values).toInt())
                }
                val smallerOutput = values + mapOf("OUTPUT.w" to w.toDouble(), "OUTPUT.h" to h.toDouble())
                assertTrue(passes.none { rpn(header(it, "WHEN"), smallerOutput) != 0.0 })
            }
    }

    @Test fun constantsChromaAndAlphaSurviveEveryKernel() {
        for (c in listOf(doubleArrayOf(0.0, 0.0, 0.0, 0.0), doubleArrayOf(1.0, 1.0, 1.0, 1.0),
            doubleArrayOf(0.17, 0.42, 0.83, 0.37), doubleArrayOf(1.0, 0.0, 0.0, 0.62))) {
            for (t in listOf(0.0, 0.25, 0.5, 0.99))
                assertArrayEquals(c, cubic(Array(16) { c.copyOf() }, t, 1.0 - t), 1e-12)
            assertArrayEquals(c, detail(c, List(4) { c.copyOf() }), 1e-12)
            for (y in 0..3) for (x in 0..3)
                assertArrayEquals(c, deband(c, List(4) { c.copyOf() }, x, y), 1e-12)
        }
        // A chroma-only edge with equal Rec.709 luma must not create detail halos.
        val c = doubleArrayOf(0.5, 0.5, 0.5, 0.3)
        val chroma = doubleArrayOf(0.7, 0.5 - 0.2 * 0.2126 / 0.7152, 0.5, 0.9)
        assertArrayEquals(c, detail(c, List(4) { chroma }), 1e-12)
        assertArrayEquals(c, deband(c, List(4) { chroma }, 1, 3), 1e-12)
    }

    @Test fun cubicClampsRingingAndInterpolatesAlphaWithoutSharpeningIt() {
        val samples = Array(16) { i -> doubleArrayOf(if (i % 4 < 2) 0.1 else 0.9, 0.4, 0.7, (i % 4) / 3.0) }
        for (x in 0..100) for (y in 0..10) {
            val result = cubic(samples, x / 100.0, y / 10.0)
            assertTrue(result[0] in 0.1..0.9)
            assertEquals(0.4, result[1], 1e-12)
            assertEquals(0.7, result[2], 1e-12)
            assertEquals((1.0 + x / 100.0) / 3.0, result[3], 1e-12)
        }
        val overshoot = Array(16) { i -> doubleArrayOf(if (i % 4 == 0 || i % 4 == 3) 0.0 else 0.8, 0.2, 0.3, 1.0) }
        assertEquals(0.8, cubic(overshoot, 0.5, 0.5)[0], 1e-12)
        assertArrayEquals(samples[5], cubic(samples, 0.0, 0.0), 1e-12)
    }

    @Test fun detailAddsBoundedLumaAndRejectsNoiseAndHardEdges() {
        val c = doubleArrayOf(0.5, 0.4, 0.3, 0.37)
        val neighbors = List(4) { doubleArrayOf(0.48, 0.38, 0.28, 1.0) }
        val enhanced = detail(c, neighbors)
        assertTrue(enhanced[0] > c[0] && enhanced[0] < c[0] + 0.012)
        assertEquals(c[0] - c[1], enhanced[0] - enhanced[1], 1e-12)
        assertEquals(c[1] - c[2], enhanced[1] - enhanced[2], 1e-12)
        assertEquals(c[3], enhanced[3], 0.0)
        assertArrayEquals(c, detail(c, List(4) { doubleArrayOf(0.4995, 0.3995, 0.2995, 1.0) }), 1e-12)
        assertArrayEquals(c, detail(c, List(4) { doubleArrayOf(0.0, 0.0, 0.0, 1.0) }), 1e-12)
    }

    @Test fun debandSmoothsSmallStepsButPreservesStrongEdgesAndHasStableZeroMeanDither() {
        val c = doubleArrayOf(0.5, 0.4, 0.3, 0.42)
        val near = doubleArrayOf(0.5 + 1.0/255, 0.4 + 1.0/255, 0.3 + 1.0/255, 1.0)
        val result = deband(c, List(4) { near }, 2, 1)
        assertTrue(result[0] > c[0] && result[0] < near[0])
        assertEquals(c[0] - c[1], result[0] - result[1], 1e-12)
        assertEquals(c[3], result[3], 0.0)
        assertArrayEquals(c, deband(c, List(4) { doubleArrayOf(0.7, 0.6, 0.5, 0.0) }, 2, 1), 1e-12)
        val pattern = (0..3).flatMap { y -> (0..3).map { x -> dither(x, y) } }
        assertEquals(16, pattern.toSet().size)
        assertEquals(0.0, pattern.sum(), 1e-12)
        assertTrue(pattern.all { abs(it) < 0.25 / 255.0 })
        for (y in 0..15) for (x in 0..15) assertEquals(dither(x, y), dither(x + 4, y + 4), 0.0)
    }

    @Test fun bundledMpvAssetsAreExactlyRegeneratedFromTheSharedKernel() {
        for (mode in AndroidQualityMode.entries) {
            val name = mode.name.lowercase()
            val file = File("src/main/assets/shaders/plezy/android_quality/$name.glsl")
            assertEquals("Regenerate with AndroidQualityShaderAssets.main", androidQualityMpvShader(mode), file.readText().replace("\r\n", "\n"))
            assertTrue(androidQualityExoFragmentShader(mode).contains(androidQualityKernelGlsl(mode)))
            assertFalse(androidQualityMpvShader(mode).contains("//!COMPUTE"))
        }
    }

    private fun rpn(source: String, sizes: Map<String, Double>): Double {
        val stack = mutableListOf<Double>()
        for (token in source.split(' ')) {
            if (token == "!") { stack[stack.lastIndex] = if (stack.last() == 0.0) 1.0 else 0.0; continue }
            if (token in listOf("+", "-", "*", "/", "%", ">", "<", "=")) {
                val b = stack.removeAt(stack.lastIndex)
                val a = stack.removeAt(stack.lastIndex)
                stack += when (token) {
                    "+" -> a + b; "-" -> a - b; "*" -> a * b; "/" -> a / b; "%" -> a % b
                    ">" -> if (a > b) 1.0 else 0.0; "<" -> if (a < b) 1.0 else 0.0
                    else -> if (a == b) 1.0 else 0.0
                }
            } else stack += sizes[token] ?: token.toDouble()
        }
        assertEquals(1, stack.size)
        assertTrue(stack.single().isFinite())
        return stack.single()
    }

    // Double-precision references specify observable numerical behavior independently of GLSL syntax.
    private fun cubic(samples: Array<DoubleArray>, x: Double, y: Double): DoubleArray {
        fun weights(t: Double): DoubleArray {
            val t2 = t*t; val t3 = t2*t
            return doubleArrayOf(-0.5*t+t2-0.5*t3, 1-2.5*t2+1.5*t3, 0.5*t+2*t2-1.5*t3, -0.5*t2+0.5*t3)
        }
        val wx = weights(x); val wy = weights(y)
        val centers = listOf(samples[5], samples[6], samples[9], samples[10])
        return DoubleArray(4) { channel ->
            if (channel == 3) (samples[5][3]*(1-x)+samples[6][3]*x)*(1-y) + (samples[9][3]*(1-x)+samples[10][3]*x)*y
            else samples.indices.sumOf { i -> samples[i][channel]*wx[i%4]*wy[i/4] }
                .coerceIn(centers.minOf { it[channel] }, centers.maxOf { it[channel] })
        }
    }
    private fun smooth(a: Double, b: Double, v: Double): Double {
        val t = ((v-a)/(b-a)).coerceIn(0.0, 1.0)
        return t*t*(3-2*t)
    }
    private fun detail(c: DoubleArray, neighbors: List<DoubleArray>): DoubleArray {
        fun luma(v: DoubleArray) = 0.2126*v[0]+0.7152*v[1]+0.0722*v[2]
        val y = luma(c); val ys = neighbors.map(::luma)
        val hp = y - ys.average()
        val range = max(y, ys.max()) - min(y, ys.min())
        val delta = (0.22 * sign(hp) * max(abs(hp)-1.0/1024, 0.0)).coerceIn(-0.012, 0.012) * (1-smooth(0.06, 0.20, range))
        return DoubleArray(4) { if (it == 3) c[it] else (c[it]+delta).coerceIn(0.0, 1.0) }
    }
    private fun dither(x: Int, y: Int): Double {
        fun bayer2(x: Int, y: Int) = 2*x+3*y-4*x*y
        val value = 4*bayer2(x%2,y%2)+bayer2((x/2)%2,(y/2)%2)
        return ((value+0.5)/16-0.5)*(0.5/255)
    }
    private fun deband(c: DoubleArray, neighbors: List<DoubleArray>, x: Int, y: Int): DoubleArray {
        val diffs = neighbors.map { n -> (0..2).maxOf { abs(c[it]-n[it]) } }
        val weights = diffs.map { 1-smooth(0.004, 0.012, it) }
        val range = diffs.max()
        val guard = 1-smooth(0.012, 0.025, range)
        val noise = dither(x,y)*smooth(0.0005,0.0039215686,range)*guard
        return DoubleArray(4) { channel ->
            if (channel == 3) c[channel] else {
                val average = (2*c[channel]+neighbors.indices.sumOf { neighbors[it][channel]*weights[it] })/(2+weights.sum())
                (c[channel]+(average-c[channel])*0.65*guard+noise).coerceIn(0.0,1.0)
            }
        }
    }
}

/** Run from android/app, or pass its absolute path. No Android runtime is required. */
internal object AndroidQualityShaderAssets {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args.firstOrNull() ?: ".", "src/main/assets/shaders/plezy/android_quality")
        root.mkdirs()
        for (mode in AndroidQualityMode.entries)
            File(root, "${mode.name.lowercase()}.glsl").writeText(androidQualityMpvShader(mode))
    }
}
