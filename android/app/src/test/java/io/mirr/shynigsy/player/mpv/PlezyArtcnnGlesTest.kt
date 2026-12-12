package io.mirr.shynigsy.player.mpv

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class PlezyArtcnnGlesTest {
    private val path = "shaders/plezy/artcnn"
    private val files = File("src/main/assets/$path").listFiles { file -> file.extension == "glsl" }.orEmpty()

    @Test fun allSixFragmentPathsKeepEveryPassWeightBiasResidualAndDepthShuffle() {
        assertEquals(6, files.size)
        for (file in files) {
            val source = file.readText()
            val asset = "$path/" + file.name
            val result = plezyArtcnnGles(asset, source)
            for (token in listOf("//!COMPUTE", "#extension", "imageStore", "shared ", "gl_LocalInvocationID", "if (channel"))
                assertFalse("Unexpected token: $token", token in result)
            assertTrue(result.startsWith(source.substringBefore("//!DESC ")))
            val planes = if ("C4F32" in file.name) 8 else 4
            val stages = source.split("//!DESC ").drop(1)
            val passes = result.split("//!DESC ").drop(1)
            assertEquals(8, stages.size)
            assertEquals(if (planes == 8) 58 else 26, passes.size)
            val saved = mutableMapOf<String, String>()
            for (pass in passes) {
                val binds = pass.headers("BIND")
                assertTrue(binds.size in 1..8)
                assertTrue("All inputs must already exist", binds.all { it == "LUMA" || it in saved })
                assertEquals(listOf("LUMA"), pass.headers("HOOK"))
                val original = stages.single { pass.lineSequence().first().startsWith(it.lineSequence().first()) }
                assertEquals(original.headers("WHEN"), pass.headers("WHEN"))
                if (pass == passes.last()) continue
                assertEquals(listOf("LUMA.w"), pass.headers("WIDTH"))
                assertEquals(listOf("LUMA.h"), pass.headers("HEIGHT"))
                assertEquals(listOf("4"), pass.headers("COMPONENTS"))
                assertNull(saved.put(pass.headers("SAVE").single(), pass))
            }
            for (layer in 0..6) {
                val original = stages[layer]
                val target = original.headers("SAVE").single()
                val channelCount = if (layer == 6) 1 else planes
                for (channel in 0 until channelCount) {
                    val key = if (channelCount == 1) target else plane(planes, target, channel)
                    val pass = saved.getValue(key)
                    assertTrue("#define F float\n#define V4 vec4\n#define M4 mat4" in pass)
                    val before = original.operations(channel)
                    assertEquals("Bias and ordered weights for $key", before, pass.reconstructMatrices().operations(channel))
                    assertEquals(1 + 9 * if (layer == 0) 1 else planes, before.size)
                    val imageStore = original.lineSequence().map(String::trim).single {
                        it.startsWith("imageStore(") && "result$channel" in it
                    }
                    val activation = imageStore.substringAfter("), ").removeSuffix(");")
                    assertTrue("Original activation for $key", "return $activation;" in pass)
                    checkTaps(pass, layer, planes, before)
                }
            }
            if (planes == 8) for (index in 0 until planes) {
                val residual = saved.getValue("art32_residual_$index")
                val skip = plane(planes, "conv2d", index)
                val last = plane(planes, "conv2d_5", index)
                assertEquals(setOf(skip, last), residual.headers("BIND").toSet())
                assertTrue("ivec2 coord = ivec2(gl_FragCoord.xy)" in residual)
                assertTrue("return " + fetch(skip, "coord") + " + " + fetch(last, "coord") + ";" in residual)
            }
            val shuffle = passes.last()
            assertEquals(listOf("conv2d_6"), shuffle.headers("BIND"))
            assertEquals(listOf("1"), shuffle.headers("COMPONENTS"))
            assertEquals(stages.last().headers("WIDTH"), shuffle.headers("WIDTH"))
            assertEquals(stages.last().headers("HEIGHT"), shuffle.headers("HEIGHT"))
            assertTrue("Original depth-to-space indexing", stages.last().substringAfter("void hook() {")
                .substringBefore("imageStore(").trim() in shuffle)
            assertTrue("return clamp(result, 0.0, 1.0);" in shuffle)
            assertEquals(result, plezyArtcnnGles(asset, result))
            assertEquals(source, plezyArtcnnGles("shaders/other/" + file.name, source))
        }
    }

    /** Derive each 3x3 position independently from the source convolution's tap index.
     * Adjacent operands must come from the same plane and from the correct side of its skip. */
    private fun checkTaps(pass: String, layer: Int, planes: Int, operations: List<String>) {
        val body = pass.reconstructMatrices().substringAfter("ivec2 base = ivec2(gl_FragCoord.xy);")
            .substringBefore("return ").trim().lines().map(String::trim)
        assertEquals(1 + 2 * (operations.size - 1), body.size)
        assertEquals(operations.first(), body.first())
        val parents = mutableSetOf<String>()
        operations.drop(1).forEachIndexed { index, operation ->
            val input = index / 9
            val x = index % 3
            val y = index / 3 % 3
            val tap = "inp_" + input + "_" + x + "_" + y
            assertTrue(operation.endsWith(" * $tap;"))
            val coord = "ivec2(" + (x - 1) + ", " + (y - 1) + ")"
            fun read(source: String): String {
                parents.add(source)
                return source + "_mul * texelFetchOffset(" + source + "_raw, base, 0, $coord)"
            }
            val expected = when {
                layer == 0 -> "F $tap = F(" + read("LUMA") + ".x);"
                layer == 6 && planes == 8 -> "V4 $tap = V4(" + read("art32_residual_$input") + ");"
                layer == 6 -> "V4 $tap = V4(" + read(plane(planes, "conv2d_5", input)) +
                    " + " + read(plane(planes, "conv2d", input)) + ");"
                else -> {
                    val previous = if (layer == 1) "conv2d" else "conv2d_" + (layer - 1)
                    "V4 $tap = V4(" + read(plane(planes, previous, input)) + ");"
                }
            }
            assertEquals("Plane and coordinates of $tap", expected, body[2 * index + 1])
            assertEquals("Sample must feed the next operation", operation, body[2 * index + 2])
        }
        assertEquals(parents, pass.headers("BIND").toSet())
    }

    // Rebuild each original mat4 from the emitted xyzw operations before comparing
    // every bias, tap, component and literal in order to the shipped model.
    private fun String.reconstructMatrices(): String {
        val column = Regex("""(result\d+ \+= )V4\(([^)]+)\) \* (inp_\d+_\d+_\d+)\.([xyzw]);""")
        val lines = lines().iterator()
        return buildString {
            while (lines.hasNext()) {
                val line = lines.next()
                val first = column.matchEntire(line.trim())
                if (first == null) {
                    appendLine(line)
                    continue
                }
                val (result, _, tap) = first.destructured
                val weights = "xyzw".map { component ->
                    val op = if (component == 'x') first else requireNotNull(column.matchEntire(lines.next().trim()))
                    assertEquals(result, op.groupValues[1])
                    assertEquals(tap, op.groupValues[3])
                    assertEquals(component.toString(), op.groupValues[4])
                    op.groupValues[2].also { assertEquals(4, it.split(", ").size) }
                }
                appendLine(result + "M4(" + weights.joinToString(", ") + ") * $tap;")
            }
        }
    }

    private fun plane(count: Int, layer: String, index: Int) = "art" + (count * 4) + "_" + layer + "_" + index
    private fun fetch(layer: String, coord: String) = layer + "_mul * texelFetch(" + layer + "_raw, $coord, 0)"
    private fun String.headers(key: String) = lineSequence().filter { it.startsWith("//!$key ") }
        .map { it.substringAfter(' ') }.toList()
    private fun String.operations(channel: Int) = lineSequence().map(String::trim).filter {
        it.startsWith("V4 result$channel = ") || it.startsWith("result$channel += ")
    }.toList()
}
