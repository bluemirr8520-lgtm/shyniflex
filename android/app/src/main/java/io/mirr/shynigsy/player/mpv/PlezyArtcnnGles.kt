package io.mirr.shynigsy.player.mpv

private val artcnnAsset = Regex("""shaders/plezy/artcnn/ArtCNN_C4F(16|32)(?:_DN|_DS)?\.glsl""")
private val outputStride = Regex("""output_base = .*? \* ivec2\((\d+), (\d+)\);""")
private val inputPlane = Regex("""inp\[(\d+)]\[y]\[x] = ([^\r\n]+);""")
private val inputTap = Regex("""const (F|V4) (inp_(\d+)_(\d+)_(\d+)) = inp\[""")
private val calculation = Regex("""(?m)^[ \t]*((?:V4 )?result(\d+) (?:=|\+=) [^\r\n]+;)""")
private val outputPlane = Regex("""imageStore\(out_image, output_base \+ ivec2\((\d+), (\d+)\), ([^\r\n]+)\);""")
private val sampler = Regex("""(\w+)_mul \* texelFetch\(\1_raw, input_base \+ ivec2\(\d+, \d+\), 0\)""")

/** One fragment pass per full-resolution RGBA feature plane. The former C4F16 layout
 * assigned four different convolution bodies to the four pixels in every 2x2 quad.
 * Separate planes keep neighboring fragments on the same weights and code path. */
internal fun plezyArtcnnGles(assetPath: String, source: String): String {
    val features = artcnnAsset.matchEntire(assetPath)?.groupValues?.get(1) ?: return source
    if ("//!COMPUTE " !in source) return source
    val passes = source.split("//!DESC ")
    return buildString(source.length) {
        append(passes.first())
        for (stage in passes.drop(1)) {
            val metadata = stage.substringBefore("#extension")
            val stride = outputStride.find(stage)
            val headers = ("//!DESC " + metadata).lineSequence().filter {
                it.startsWith("//!") && !it.startsWith("//!COMPUTE ")
            }.toList()
            if (stride == null) {
                // Shuffle the original four output components onto the 2x LUMA target.
                require("(Depth-To-Space)" in metadata)
                headers.forEach { appendLine(if (it == "//!COMPONENTS 4") "//!COMPONENTS 1" else it) }
                appendLine("vec4 hook() {")
                append(stage.substringAfter("void hook() {").replace(
                    "imageStore(out_image, ivec2(gl_GlobalInvocationID), clamp(result, 0.0, 1.0));",
                    "return clamp(result, 0.0, 1.0);"))
                continue
            }
            val width = stride.groupValues[1].toInt()
            val height = stride.groupValues[2].toInt()
            val reads = inputPlane.findAll(stage).associate { it.groupValues[1] to it.groupValues[2] }
            val operations = calculation.findAll(stage).groupBy({ it.groupValues[2].toInt() }, { it.groupValues[1] })
            val outputs = outputPlane.findAll(stage).associate {
                it.groupValues[1].toInt() + width * it.groupValues[2].toInt() to it.groupValues[3]
            }
            require(outputs.size == width * height && operations.keys == outputs.keys && reads.isNotEmpty())
            appendArtcnnFeaturePlanes(features, headers, reads, operations, outputs, stage)
        }
    }
}

private fun StringBuilder.appendArtcnnFeaturePlanes(features: String, headers: List<String>,
    reads: Map<String, String>, operations: Map<Int, List<String>>, outputs: Map<Int, String>, stage: String) {
    val saved = headers.single { it.startsWith("//!SAVE ") }.substringAfter(' ')
    val dependencies = headers.filter { it.startsWith("//!BIND ") }.map { it.substringAfter(' ') }
    val trigger = headers.filter { it.startsWith("//!HOOK ") || it.startsWith("//!WHEN ") }
    val description = headers.first()
    fun name(layer: String, plane: String) = if (layer == "LUMA") layer else "art" + features + "_" + layer + "_" + plane
    fun fetch(layer: String, offset: String? = null) = if (offset == null)
        "${layer}_mul * texelFetch(${layer}_raw, coord, 0)"
    else "${layer}_mul * texelFetchOffset(${layer}_raw, base, 0, $offset)"
    fun header(title: String, target: String, binds: List<String>) {
        appendLine(title)
        trigger.forEach { appendLine(it) }
        binds.distinct().forEach { appendLine("//!BIND $it") }
        appendLine("//!SAVE $target\n//!WIDTH LUMA.w\n//!HEIGHT LUMA.h\n//!COMPONENTS 4")
    }
    // C4F16 can consume both sides of the skip connection directly (4 + 4 samplers).
    // Retain the existing C4F32 sum passes to fit its 8 + 8 inputs into eight bindings.
    val separateResidual = dependencies.size == 2 && reads.size * dependencies.size > 8
    if (separateResidual) for (plane in reads.keys) {
        val inputs = dependencies.map { name(it, plane) }
        header("$description residual $plane", name("residual", plane), inputs)
        appendLine("vec4 hook() { ivec2 coord = ivec2(gl_FragCoord.xy); return " + inputs.joinToString(" + ") { fetch(it) } + "; }")
    }
    val parents = if (separateResidual) reads.keys.map { name("residual", it) }
        else dependencies.flatMap { layer -> reads.keys.map { name(layer, it) } }
    val taps = inputTap.findAll(stage).associate { match ->
        val (type, variable, plane, x, y) = match.destructured
        val offset = "ivec2(" + (x.toInt() - 1) + ", " + (y.toInt() - 1) + ")"
        val expression = if (separateResidual) "V4(" + fetch(name("residual", plane), offset) + ")"
            else reads.getValue(plane).replace(sampler) { fetch(name(it.groupValues[1], plane), offset) }
        variable to ("    $type $variable = " + expression + ";")
    }
    for ((channel, expression) in outputs) {
        val target = if (outputs.size == 1) saved else name(saved, channel.toString())
        header(if (channel == 0) description else "$description plane $channel", target, parents)
        appendLine("#define F float\n#define V4 vec4\n#define M4 mat4")
        appendLine("vec4 hook() {\n    ivec2 base = ivec2(gl_FragCoord.xy);")
        val steps = operations.getValue(channel)
        require(steps.size == taps.size + 1 && steps.first().startsWith("V4 result$channel = "))
        appendLine("    " + steps.first())
        // Each tap is used once per output plane. Avoid keeping 36 or 72 vec4 values
        // live across the whole convolution. Preserve the asset's exact accumulation order.
        for (index in 1 until steps.size) {
            val operation = steps[index]
            appendLine(taps.getValue(operation.substringAfterLast(" * ").removeSuffix(";")))
            appendConvolution(operation)
        }
        appendLine("    return $expression;\n}")
    }
}

// A GLSL mat4 is column-major. Expose four vector multiply-adds to the driver, retaining
// every coefficient and channel. As with fused operations, the last bits may round differently.
private fun StringBuilder.appendConvolution(operation: String) {
    if (" += M4(" !in operation) {
        appendLine("    $operation")
        return
    }
    val result = operation.substringBefore(" +=")
    val tap = operation.substringAfterLast(" * ").removeSuffix(";")
    val weights = operation.substringAfter("M4(").substringBefore(')').split(", ")
    require(weights.size == 16)
    for (column in 0..3) {
        val vector = weights.subList(4 * column, 4 * column + 4).joinToString(", ")
        appendLine("    $result += V4($vector) * $tap.${"xyzw"[column]};")
    }
}
