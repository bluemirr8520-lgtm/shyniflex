package io.mirr.shynigsy.player.mpv

/** The render target may be letterboxed. Use the video scale, not the window's total pixel count. */
internal data class ShaderFrameSize(val width: Int, val height: Int, val outputWidth: Int, val outputHeight: Int) {
    /** Every pass of these families is conditional on upscaling. Avoid loading inactive shaders. */
    fun allPassesInactive(id: String?, mayCropOrZoom: Boolean): Boolean {
        if (mayCropOrZoom || minOf(width, height, outputWidth, outputHeight) <= 0) return false
        if (id == "plezy/quality_upscale") return outputWidth <= width || outputHeight <= height
        return outputWidth <= width && outputHeight <= height &&
            (id == PLEZY_NVSCALER_ID || id?.startsWith("plezy/artcnn_") == true)
    }

    fun realtimeCandidate(id: String, mayCropOrZoom: Boolean = false): Boolean {
        if (minOf(width, height, outputWidth, outputHeight) <= 0 || allPassesInactive(id, mayCropOrZoom)) return false
        return id == PLEZY_NVSCALER_ID || id.startsWith("plezy/artcnn_") || id.startsWith("plezy/anime4k_")
    }
}

/** Choose before reading/compiling the heavy assets. Neither elapsed time nor frame drops
 * can switch modes later: optimization is stable, and an explicit original choice stays exact. */
internal fun shouldUseRealtimeShader(id: String?, size: ShaderFrameSize, enabled: Boolean,
    mayCropOrZoom: Boolean = false): Boolean = enabled && id != null && size.realtimeCandidate(id, mayCropOrZoom)

/** Bound the number of reads to five per source pixel. mpv scales the result once to the display.
 * Denoise modes blend small luminance differences, restore/sharpen modes reinforce edges.
 * Adjusting only luminance preserves the original chroma and leaves flat areas unchanged. */
internal fun realtimeShaderSource(id: String): String {
    val denoise = id.endsWith("_dn") || id.endsWith("_ds")
    val detail = when {
        id.endsWith("_dn") -> "0.0"
        id.endsWith("_ds") -> "0.38"
        id == PLEZY_NVSCALER_ID -> "0.32"
        id.endsWith("_modeAA") || id.endsWith("_modeBB") || id.endsWith("_modeCA") -> "0.44"
        id.endsWith("_modeA") -> "0.38"
        else -> "0.30"
    }
    val correction = if (denoise)
        "mix(-0.60 * delta, $detail * delta, smoothstep(0.025, 0.10, hi - lo))"
    else "$detail * delta"
    return """//!HOOK MAIN
        |//!BIND HOOKED
        |//!DESC Android realtime luminance detail
        |float lum(vec3 rgb) { return dot(rgb, vec3(0.2126, 0.7152, 0.0722)); }
        |vec4 hook() {
        |    vec4 c = HOOKED_tex(HOOKED_pos);
        |    float y = lum(c.rgb);
        |    float l = lum(HOOKED_texOff(vec2(-1.0, 0.0)).rgb);
        |    float r = lum(HOOKED_texOff(vec2( 1.0, 0.0)).rgb);
        |    float u = lum(HOOKED_texOff(vec2(0.0, -1.0)).rgb);
        |    float d = lum(HOOKED_texOff(vec2(0.0,  1.0)).rgb);
        |    float lo = min(y, min(min(l,r), min(u,d)));
        |    float hi = max(y, max(max(l,r), max(u,d)));
        |    float delta = y - 0.25 * (l + r + u + d);
        |    float adjust = clamp($correction, -0.04, 0.04);
        |    return vec4(clamp(c.rgb + vec3(adjust), 0.0, 1.0), c.a);
        |}
    """.trimMargin()
}
