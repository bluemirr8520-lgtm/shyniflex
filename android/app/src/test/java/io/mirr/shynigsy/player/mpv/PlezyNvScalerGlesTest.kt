package io.mirr.shynigsy.player.mpv

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class PlezyNvScalerGlesTest {
    private val source = File("src/main/assets/shaders/plezy/nvscaler/NVScaler.glsl").readText()
    private val generated = plezyNvScalerGles(source)

    @Test fun normalFilterOnlyMovesTheRepeatedCoefficientReads() {
        fun normal(text: String) = text.substringAfter("float FilterNormal(").substringBefore("float AddDirFilters(")
        fun compact(text: String) = text.replace(Regex("\\s+"), "")
        val prefetch = """
            float phaseYCoefficients[6];
            for (int i = 0; i < 6; ++i) {
                phaseYCoefficients[i] = nisCoefficient(coef_scaler, phase_y_frac_int, i);
            }
        """.trimIndent()
        val actual = compact(normal(generated))
        assertEquals("Exactly one coefficient prefetch loop", 1, actual.split(compact(prefetch)).size - 1)
        val restored = actual.replace(compact(prefetch), "").replace("phaseYCoefficients[i]",
            "nisCoefficient(coef_scaler,phase_y_frac_int,i)")
        val original = normal(source).replace("float p[6][6]", "float p[36]")
            .replace(Regex("""p\[([^\]]+)]\[([^\]]+)]"""), "p[($1) * 6 + ($2)]")
            .replace(Regex("""shCoefScaler\[(\w+)]\[(\w+)]"""), "nisCoefficient(coef_scaler, $1, $2)")
        assertEquals("Every product, sum and loop remains in original order", compact(original), restored)
    }

    @Test fun samplingPhasesBoundariesDirectionalFiltersAndCoefficientBanksAreUnchanged() {
        // Captured from the released generator. Only FilterNormal is excluded: this pins
        // all phase rounding, 36-tap boundary handling, directional filters and bank bytes.
        val unaffected = generated.replace(Regex("""float FilterNormal\([\s\S]*?(?=float AddDirFilters\()"""), "<NORMAL_FILTER>\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(unaffected.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals("ae7c717d85e308284b5abcc25fe44f57ae489fabf6a17c9bcf335b8c3ee512d0", digest)
    }

    @Test fun allPhasePairsKeepFloatBitsWhileReducingCoefficientDecodesFrom42To12() {
        val hex = source.substringAfter("//!TEXTURE coef_scaler").lineSequence()
            .first { it.matches(Regex("[0-9a-fA-F]{4096}")) }
        val bank = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val originalBank = ByteBuffer.wrap(bank).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        fun coefficient(phase: Int, tap: Int): Float {
            val offset = (phase * 8 + tap) * 4
            // Same byte-preserving reconstruction as the generated RGBA8 bank decoder.
            var bits = 0
            for (byte in 0..3) bits = bits or ((bank[offset + byte].toInt() and 255) shl (byte * 8))
            return Float.fromBits(bits)
        }
        for (phase in 0..63) for (tap in 0..5) {
            assertEquals(originalBank.get(phase * 8 + tap).toRawBits(), coefficient(phase, tap).toRawBits())
        }
        val patches = listOf(
            FloatArray(36), FloatArray(36) { 1f }, FloatArray(36) { 0.37f },
            FloatArray(36) { (it % 6) / 5f }, FloatArray(36) { (it / 6) / 5f },
            FloatArray(36) { if ((it / 6 + it % 6) % 2 == 0) 1f else 0f },
            FloatArray(36) { if (it == 0) 1f else 0f }, FloatArray(36) { if (it == 35) 1f else 0f },
            FloatArray(36) { if (it % 6 < 3) 0.2f else 0.8f },
            // Asymmetric edge-clamped/wrapped samples and deterministic textured samples.
            FloatArray(36) { if (it % 6 == 0 || it / 6 == 0) 0.91f else (it * 7 % 31) / 31f },
            FloatArray(36) { (it * 73 % 257) / 256f },
        )
        fun evaluate(p: FloatArray, x: Int, y: Int, cacheVertical: Boolean): Pair<Int, Int> {
            var decodes = 0
            fun read(phase: Int, tap: Int): Float { decodes++; return coefficient(phase, tap) }
            val vertical = if (cacheVertical) FloatArray(6) { read(y, it) } else null
            var horizontalSum = 0f
            for (column in 0..5) {
                var verticalSum = 0f
                for (row in 0..5) verticalSum += p[row * 6 + column] * (vertical?.get(row) ?: read(y, row))
                horizontalSum += verticalSum * read(x, column)
            }
            return horizontalSum.toRawBits() to decodes
        }
        for (y in 0..63) for (x in 0..63) for ((fixture, patch) in patches.withIndex()) {
            val original = evaluate(patch, x, y, false)
            val cached = evaluate(patch, x, y, true)
            assertEquals("phase=($x,$y), fixture=$fixture", original.first, cached.first)
            assertEquals(42, original.second)
            assertEquals(12, cached.second)
        }
    }
}
