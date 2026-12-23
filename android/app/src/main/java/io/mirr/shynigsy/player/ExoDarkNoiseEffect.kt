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

/** One live SDR pass. Runtime load changes leave the user's settings and the effect graph intact. */
@UnstableApi
internal class ExoDarkNoiseEffect(initial: PictureSettings) : GlEffect {
    @Volatile var settings = initial.spatialPicture()
        private set
    @Volatile var loadMode = SpatialLoadMode.FULL
        private set

    fun update(value: PictureSettings) { settings = value.spatialPicture() }
    fun setSpatialLoadMode(mode: SpatialLoadMode) { loadMode = mode }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        ExoDarkNoiseProgram(useHdr, { loadMode }) { settings }
}

internal data class SpatialPicture(val noise: Int, val balanced: Boolean = false, val sharpness: Int = 0)

private fun PictureSettings.spatialPicture() =
    SpatialPicture(darkNoise.coerceIn(0, 2), sharpness = sharpness.coerceIn(SHARPNESS_RANGE))

/** Media3 invokes all methods on its GL thread, with the output framebuffer focused. */
@UnstableApi
internal class ExoDarkNoiseProgram(private val useHdr: Boolean,
    private val loadMode: () -> SpatialLoadMode = { SpatialLoadMode.FULL },
    private val settings: () -> SpatialPicture) :
    BaseGlShaderProgram(useHdr, 1) {
    private val program = try {
        GlProgram(EXO_NOISE_VERTEX_SHADER, exoNoiseFragmentShader(useHdr)).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
    } catch (error: GlUtil.GlException) {
        throw VideoFrameProcessingException(error)
    }
    private val pixelStep = FloatArray(2)

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        require(inputWidth > 0 && inputHeight > 0)
        pixelStep[0] = 1f / inputWidth
        pixelStep[1] = 1f / inputHeight
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            if (!useHdr) {
                val value = settings()
                program.setFloatUniform("uSpatialMode", when (loadMode()) {
                    SpatialLoadMode.BYPASS -> 0f
                    SpatialLoadMode.LIGHT -> 1f
                    SpatialLoadMode.FULL -> 2f
                })
                program.setFloatsUniform("uPixelStep", pixelStep)
                program.setFloatUniform("uStrength", when (value.noise.coerceIn(0, 2)) {
                    1 -> 0.40f
                    2 -> 0.70f
                    else -> 0f
                })
                program.setFloatUniform("uBalanced", if (value.balanced) 1f else 0f)
                program.setFloatUniform("uSharpness", value.sharpness.toFloat() / SHARPNESS_RANGE.last)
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
uniform float uSpatialMode;
uniform float uStrength;
uniform float uBalanced;
uniform float uSharpness;
varying highp vec2 vTexSamplingCoord;
$BALANCED_SDR_GLSL
$SHARPNESS_GLSL
$LIGHT_SPATIAL_GLSL
vec4 weightedNeighbor(vec3 value, float center) {
    float weight = 1.0 - smoothstep(0.015, 0.09, abs(balancedLuma(value) - center));
    return vec4(value * weight, weight);
}
void main() {
    vec4 c = texture2D(uTexSampler, vTexSamplingCoord);
    if (uSpatialMode < 0.5 || (uStrength <= 0.0 && uBalanced <= 0.0 && uSharpness <= 0.0)) {
        gl_FragColor = c;
        return;
    }
    float y = balancedLuma(c.rgb);
    float dark = 1.0 - smoothstep(0.10, 0.38, y);
    if (uBalanced <= 0.0 && uSharpness <= 0.0 && dark <= 0.0) {
        gl_FragColor = c;
        return;
    }
    vec3 left = texture2D(uTexSampler, vTexSamplingCoord - vec2(uPixelStep.x, 0.0)).rgb;
    vec3 right = texture2D(uTexSampler, vTexSamplingCoord + vec2(uPixelStep.x, 0.0)).rgb;
    if (uSpatialMode < 1.5) {
        gl_FragColor = vec4(lightSpatialSdr(c.rgb, left, right, uStrength, uSharpness), c.a);
        return;
    }
    vec3 up = texture2D(uTexSampler, vTexSamplingCoord - vec2(0.0, uPixelStep.y)).rgb;
    vec3 down = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, uPixelStep.y)).rgb;
    vec3 result = c.rgb;
    if (uStrength > 0.0) {
        vec4 sum = vec4(c.rgb * 2.0, 2.0) + weightedNeighbor(left, y) + weightedNeighbor(right, y)
            + weightedNeighbor(up, y) + weightedNeighbor(down, y);
        result = mix(c.rgb, sum.rgb / sum.a, dark * uStrength);
    }
    if (uBalanced > 0.0) result = balancedSdr(result, left, right, up, down);
    if (uSharpness > 0.0) result = sharpenSdr(result, left, right, up, down, uSharpness);
    gl_FragColor = vec4(result, c.a);
}
"""
}
