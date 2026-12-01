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

/** One live-updatable five-tap SDR pass. HDR uses a pure copy shader. */
@UnstableApi
internal class ExoDarkNoiseEffect(initialLevel: Int, initialBalanced: Boolean = false) : GlEffect {
    @Volatile private var settings = SpatialPicture(initialLevel.coerceIn(0, 2), initialBalanced)

    fun update(value: Int, balanced: Boolean = false) { settings = SpatialPicture(value.coerceIn(0, 2), balanced) }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        ExoDarkNoiseProgram(useHdr) { settings }
}

internal data class SpatialPicture(val noise: Int, val balanced: Boolean = false)

/** Media3 invokes all methods on its GL thread, with the output framebuffer focused. */
@UnstableApi
internal class ExoDarkNoiseProgram(private val useHdr: Boolean, private val settings: () -> SpatialPicture) :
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
            val value = settings()
            if (!useHdr) {
                program.setFloatsUniform("uPixelStep", floatArrayOf(1f / width, 1f / height))
                program.setFloatUniform("uStrength", when (value.noise.coerceIn(0, 2)) {
                    1 -> 0.40f
                    2 -> 0.70f
                    else -> 0f
            })
            program.setFloatUniform("uBalanced", if (value.balanced) 1f else 0f)
            }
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
varying highp vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

// Media3 1.10.1's default working space retains SDR gamma; HDR is linear BT.2020.
// HDR deliberately uses only a texture copy, including extended-range values and alpha.
internal fun exoNoiseFragmentShader(useHdr: Boolean): String {
    if (useHdr) return """
precision highp float;
uniform highp sampler2D uTexSampler;
varying highp vec2 vTexSamplingCoord;
void main() { gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord); }
"""
    return """
precision highp float;
uniform highp sampler2D uTexSampler;
uniform vec2 uPixelStep;
uniform float uStrength;
uniform float uBalanced;
varying highp vec2 vTexSamplingCoord;
$BALANCED_SDR_GLSL
vec4 weightedNeighbor(vec3 value, float center) {
    float weight = 1.0 - smoothstep(0.015, 0.09, abs(balancedLuma(value) - center));
    return vec4(value * weight, weight);
}
void main() {
    vec4 c = texture2D(uTexSampler, vTexSamplingCoord);
    if (uStrength <= 0.0 && uBalanced <= 0.0) {
        gl_FragColor = c;
        return;
    }
    float y = balancedLuma(c.rgb);
    float dark = 1.0 - smoothstep(0.10, 0.38, y);
    if (uBalanced <= 0.0 && dark <= 0.0) {
        gl_FragColor = c;
        return;
    }
    vec3 left = texture2D(uTexSampler, vTexSamplingCoord - vec2(uPixelStep.x, 0.0)).rgb;
    vec3 right = texture2D(uTexSampler, vTexSamplingCoord + vec2(uPixelStep.x, 0.0)).rgb;
    vec3 up = texture2D(uTexSampler, vTexSamplingCoord - vec2(0.0, uPixelStep.y)).rgb;
    vec3 down = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, uPixelStep.y)).rgb;
    vec4 sum = vec4(c.rgb * 2.0, 2.0) + weightedNeighbor(left, y) + weightedNeighbor(right, y)
        + weightedNeighbor(up, y) + weightedNeighbor(down, y);
    vec3 result = mix(c.rgb, sum.rgb / sum.a, dark * uStrength);
    if (uBalanced > 0.0) result = balancedSdr(result, left, right, up, down);
    gl_FragColor = vec4(result, c.a);
}
"""
}
