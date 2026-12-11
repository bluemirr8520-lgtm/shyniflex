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

/** One of the app-authored Android quality passes. The selected mode is part of graph identity. */
@UnstableApi
internal class ExoAndroidQualityEffect(val mode: AndroidQualityMode, val outputSize: Pair<Int, Int> = 0 to 0) : GlEffect {
    val graphOutputSize: Pair<Int, Int>? get() = outputSize.takeIf { mode == AndroidQualityMode.UPSCALE }
    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean =
        exoAndroidQualityCopiesInput(mode, inputWidth, inputHeight, outputSize)

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        ExoAndroidQualityProgram(mode, useHdr, outputSize)
}

/** Media3 configures source-size changes and renders on its GL thread. */
@UnstableApi
internal class ExoAndroidQualityProgram(private val mode: AndroidQualityMode, private val useHdr: Boolean,
    private val outputSize: Pair<Int, Int> = 0 to 0) :
    BaseGlShaderProgram(useHdr, 1) {
    private fun createProgram(copyOnly: Boolean): GlProgram = try {
        GlProgram(EXO_QUALITY_VERTEX_SHADER, exoAndroidQualityFragmentShader(mode, copyOnly)).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
    } catch (error: GlUtil.GlException) {
        throw VideoFrameProcessingException(error)
    }
    private var program: GlProgram? = null
    private var copying: Boolean? = null
    private var texelSize = floatArrayOf(1f, 1f)

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        require(inputWidth > 0 && inputHeight > 0)
        texelSize = floatArrayOf(1f / inputWidth, 1f / inputHeight)
        val (width, height) = exoAndroidQualityOutputSize(mode, inputWidth, inputHeight, useHdr, outputSize)
        // Media3 may keep this program while an adaptive stream reaches the display resolution.
        // Never run the 16-tap reconstruction when the output cannot grow.
        val copyOnly = useHdr || exoAndroidQualityCopiesInput(mode, inputWidth, inputHeight, outputSize)
        if (copying != copyOnly) {
            val next = createProgram(copyOnly)
            try {
                program?.delete()
            } catch (error: GlUtil.GlException) {
                try { next.delete() } catch (_: GlUtil.GlException) { /* Preserve the first failure. */ }
                throw VideoFrameProcessingException(error)
            }
            program = next
            copying = copyOnly
        }
        return Size(width, height)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            val active = checkNotNull(program) { "configure must precede drawFrame" }
            active.use()
            active.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            if (copying == false) active.setFloatsUniform("uTexelSize", texelSize)
            active.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (error: GlUtil.GlException) {
            throw VideoFrameProcessingException(error, presentationTimeUs)
        }
    }

    override fun release() {
        try {
            try { program?.delete() } finally {
                program = null
                copying = null
                super.release()
            }
        } catch (error: GlUtil.GlException) {
            throw VideoFrameProcessingException(error)
        }
    }
}

internal fun exoAndroidQualityCopiesInput(mode: AndroidQualityMode, width: Int, height: Int, outputSize: Pair<Int, Int>): Boolean =
    mode == AndroidQualityMode.UPSCALE &&
        androidQualityOutputSize(mode, width, height, outputSize.first, outputSize.second) == (width to height)

internal fun exoAndroidQualityOutputSize(mode: AndroidQualityMode, width: Int, height: Int, useHdr: Boolean,
    outputSize: Pair<Int, Int>): Pair<Int, Int> =
    if (useHdr) width to height else androidQualityOutputSize(mode, width, height, outputSize.first, outputSize.second)

/** Use the actual final render buffer; a display's advertised mode can exceed that buffer. */
internal fun exoAndroidQualityOutputTarget(surfaceWidth: Int, surfaceHeight: Int, viewWidth: Int, viewHeight: Int,
    fallbackWidth: Int, fallbackHeight: Int): Pair<Int, Int> = when {
    surfaceWidth > 0 && surfaceHeight > 0 -> surfaceWidth to surfaceHeight
    viewWidth > 0 && viewHeight > 0 -> viewWidth to viewHeight
    else -> fallbackWidth to fallbackHeight
}

// HDR may reach GL before the host receives track metadata. Preserve its size and extended values
// until the activity switches this content to the original, unprocessed Exo output.
internal fun exoAndroidQualityFragmentShader(mode: AndroidQualityMode, useHdr: Boolean): String =
    if (useHdr) EXO_QUALITY_COPY_FRAGMENT_SHADER else androidQualityExoFragmentShader(mode)

private const val EXO_QUALITY_VERTEX_SHADER = """
#version 100
attribute vec4 aFramePosition;
varying highp vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

private const val EXO_QUALITY_COPY_FRAGMENT_SHADER = """
#version 100
precision highp float;
uniform highp sampler2D uTexSampler;
varying highp vec2 vTexSamplingCoord;
void main() { gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord); }
"""
