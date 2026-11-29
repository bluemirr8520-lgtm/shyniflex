package io.mirr.shynigsy.player

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/** A live-updatable spatial filter for Media3's linear-light working space. */
@UnstableApi
internal class ExoDarkNoiseEffect(initialLevel: Int) : GlEffect {
    @Volatile private var level = initialLevel.coerceIn(0, 2)

    fun update(value: Int) { level = value.coerceIn(0, 2) }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        ExoDarkNoiseProgram(useHdr) { level }
}

/** Media3 invokes all methods on its GL thread, with the output framebuffer focused. */
@UnstableApi
internal class ExoDarkNoiseProgram(private val useHdr: Boolean, private val level: () -> Int) :
    BaseGlShaderProgram(useHdr, 1) {
    private val program = try {
        GlProgram(EXO_NOISE_VERTEX_SHADER, exoNoiseFragmentShader(useHdr)).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
    } catch (error: GlUtil.GlException) {
        throw VideoFrameProcessingException(error)
    }
    private var width = 0
    private var height = 0

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        require(inputWidth > 0 && inputHeight > 0)
        width = inputWidth
        height = inputHeight
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setFloatsUniform("uPixelStep", floatArrayOf(1f / width, 1f / height))
            program.setFloatUniform("uStrength", when (level().coerceIn(0, 2)) {
                1 -> 0.40f
                2 -> 0.70f
                else -> 0f
            })
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (error: GlUtil.GlException) {
            throw VideoFrameProcessingException(error, presentationTimeUs)
        }
    }

    override fun release() {
        try {
            program.delete()
            super.release()
        } catch (error: GlUtil.GlException) {
            throw VideoFrameProcessingException(error)
        }
    }
}

internal const val EXO_NOISE_VERTEX_SHADER = """
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

// Media3 hands effects linear-light RGB, not the gamma-encoded MPV MAIN hook.
// Work only in shadows, and weight the four neighbours by luma difference so
// high-contrast edges are preserved. Bright pixels and alpha are untouched.
internal fun exoNoiseFragmentShader(useHdr: Boolean): String {
    // HDR works in linear BT.2020; preserve extended-range values and use a
    // narrower shadow threshold than SDR's linear BT.709 working space.
    val precision = if (useHdr) "highp" else "mediump"
    val coefficients = if (useHdr) "0.2627, 0.6780, 0.0593" else "0.2126, 0.7152, 0.0722"
    val near = if (useHdr) "0.0004, 0.010" else "0.002, 0.035"
    val shadows = if (useHdr) "0.001, 0.05" else "0.01, 0.12"
    return """
precision $precision float;
uniform sampler2D uTexSampler;
uniform vec2 uPixelStep;
uniform float uStrength;
varying vec2 vTexSamplingCoord;
float luminance(vec3 c) { return dot(c, vec3($coefficients)); }
vec4 neighbor(vec2 offset, float center) {
    vec3 value = texture2D(uTexSampler, vTexSamplingCoord + offset * uPixelStep).rgb;
    float weight = 1.0 - smoothstep($near, abs(luminance(value) - center));
    return vec4(value * weight, weight);
}
void main() {
    vec4 c = texture2D(uTexSampler, vTexSamplingCoord);
    if (uStrength <= 0.0) {
        gl_FragColor = c;
        return;
    }
    float y = luminance(c.rgb);
    float dark = 1.0 - smoothstep($shadows, y);
    if (dark <= 0.0) {
        gl_FragColor = c;
        return;
    }
    vec4 sum = vec4(c.rgb * 2.0, 2.0);
    sum += neighbor(vec2(-1.0, 0.0), y);
    sum += neighbor(vec2( 1.0, 0.0), y);
    sum += neighbor(vec2(0.0, -1.0), y);
    sum += neighbor(vec2(0.0,  1.0), y);
    gl_FragColor = vec4(mix(c.rgb, sum.rgb / sum.a, dark * uStrength), c.a);
}
"""
}
