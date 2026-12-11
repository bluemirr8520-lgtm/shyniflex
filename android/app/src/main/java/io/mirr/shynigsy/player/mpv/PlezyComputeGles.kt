package io.mirr.shynigsy.player.mpv

private val localComputeConst = Regex("""(?m)^([ \t]+)const """)
// mpv inserts hook code after its own GLSL declarations, where ES forbids #extension.
private val optionalHalfPrecision = Regex(
    """(?m)^#extension GL_EXT_shader_explicit_arithmetic_types_float16 : enable\r?\n#ifdef GL_EXT_shader_explicit_arithmetic_types_float16\r?\n[\s\S]*?^#else\r?\n([\s\S]*?)^#endif\b""",
)

/** The compute dispatch, weights and filter banks are shared with the upstream shader.
 * GLSL ES requires constant initializers and explicit numeric conversions. */
internal fun plezyComputeGles(path: String, original: String, load: (String) -> ByteArray): ByteArray {
    val source = if (path == "shaders/plezy/nvscaler/NVScaler.glsl") {
        val tables = original.indexOf("//!TEXTURE")
        require(tables >= 0) { "NVScaler coefficient textures missing" }
        val kernel = load("shaders/plezy/nvscaler/NVScaler_GLES.body").toString(Charsets.UTF_8)
        kernel + original.substring(tables)
            .replace("//!SIZE 2 64", "//!SIZE 8 64")
            .replace("//!FORMAT rgba32f", "//!FORMAT rgba8")
    } else {
        original.replace(optionalHalfPrecision, "$1").replace(localComputeConst, "$1")
            .replace("uvec2 local_xy = gl_LocalInvocationID.xy;", "ivec2 local_xy = ivec2(gl_LocalInvocationID.xy);")
            .replace("for (uint x =", "for (int x =")
            .replace("for (uint y =", "for (int y =")
    }
    return source.toByteArray(Charsets.UTF_8)
}
