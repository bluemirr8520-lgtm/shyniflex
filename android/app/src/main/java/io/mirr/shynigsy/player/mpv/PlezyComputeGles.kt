package io.mirr.shynigsy.player.mpv

internal const val PLEZY_NVSCALER_ASSET = "shaders/plezy/nvscaler/NVScaler.glsl"

/** NVScaler's ES compute kernel reads the upstream coefficient textures as packed bytes. */
internal fun plezyComputeGles(path: String, original: String, load: (String) -> ByteArray): ByteArray {
    require(path == PLEZY_NVSCALER_ASSET)
    val tables = original.indexOf("//!TEXTURE")
    require(tables >= 0) { "NVScaler coefficient textures missing" }
    val kernel = load("shaders/plezy/nvscaler/NVScaler_GLES.body").toString(Charsets.UTF_8)
    val coefficients = original.substring(tables)
        .replace("//!SIZE 2 64", "//!SIZE 8 64")
        .replace("//!FORMAT rgba32f", "//!FORMAT rgba8")
    return (kernel + coefficients).toByteArray(Charsets.UTF_8)
}
