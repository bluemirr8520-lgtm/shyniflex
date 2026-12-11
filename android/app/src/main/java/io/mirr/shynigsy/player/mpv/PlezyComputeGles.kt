package io.mirr.shynigsy.player.mpv

private val localComputeConst = Regex("""(?m)^([ \t]+)const """)

/** The compute dispatch, weights and filter banks are shared with the upstream shader.
 * GLSL ES requires constant initializers and explicit numeric conversions. */
internal fun plezyComputeGles(path: String, original: String, load: (String) -> ByteArray): ByteArray {
    val source = if (path == "shaders/plezy/nvscaler/NVScaler.glsl") {
        val tables = original.indexOf("//!TEXTURE")
        require(tables >= 0) { "NVScaler coefficient textures missing" }
        val kernel = load("shaders/plezy/nvscaler/NVScaler_GLES.body").toString(Charsets.UTF_8)
        kernel + original.substring(tables)
    } else {
        original.replace(localComputeConst, "$1")
            .replace("uvec2 local_xy = gl_LocalInvocationID.xy;", "ivec2 local_xy = ivec2(gl_LocalInvocationID.xy);")
            .replace("for (uint x =", "for (int x =")
            .replace("for (uint y =", "for (int y =")
    }
    return source.toByteArray(Charsets.UTF_8)
}
