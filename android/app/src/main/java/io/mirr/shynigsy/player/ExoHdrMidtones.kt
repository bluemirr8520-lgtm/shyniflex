package io.mirr.shynigsy.player

import android.content.Context
import android.opengl.GLES20
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer

/** Require positive PQ evidence from every selected variant, independently of server hints. */
internal fun exoMidtoneFormat(format: Format): Boolean {
    val color = format.colorInfo ?: return false
    return format.cryptoType == C.CRYPTO_TYPE_NONE && format.drmInitData == null &&
        (format.sampleMimeType == MimeTypes.VIDEO_H265 || format.sampleMimeType == MimeTypes.VIDEO_AV1 ||
            format.sampleMimeType == MimeTypes.VIDEO_VP9) &&
        HdrMidtones.allowsCodec(format.codecs) && exoPictureUnsupportedReason(format) == ExoPictureUnsupportedReason.HDR &&
        color.colorSpace == C.COLOR_SPACE_BT2020 && color.colorTransfer == C.COLOR_TRANSFER_ST2084 &&
        color.colorRange == C.COLOR_RANGE_LIMITED &&
        (color.lumaBitdepth == Format.NO_VALUE || color.lumaBitdepth == 10) &&
        (color.chromaBitdepth == Format.NO_VALUE || color.chromaBitdepth == 10)
}

internal enum class ExoOutputRoute { DIRECT, SDR, MIDTONES }

/** No GL probing for SDR, tunneling, ambiguous tracks, or when retrying without effects. */
internal fun exoOutputRoute(formats: Array<out Format>, tunneling: Boolean, sdk: Int,
    profile: HdrMidtones.Profile?, glReady: () -> Boolean): ExoOutputRoute = when {
    tunneling || formats.isEmpty() -> ExoOutputRoute.DIRECT
    formats.all { exoPictureUnsupportedReason(it) == null } -> ExoOutputRoute.SDR
    // Media3 1.10.1's GlUtil rejects PQ output below 33. A graph there would tone-map to SDR.
    sdk >= 33 && profile != null && formats.all(::exoMidtoneFormat) && glReady() -> ExoOutputRoute.MIDTONES
    else -> ExoOutputRoute.DIRECT
}

/**
 * Per player. Renderer.enable is the first point with the selected formats and the last point
 * before MediaCodecVideoRenderer creates its sink. Keep Exo's original audio/text renderers.
 */
@UnstableApi
internal class ExoHdrMidtoneRoute(private val profile: HdrMidtones.Profile?) {
    @Volatile private var route: ExoOutputRoute? = null
    val active get() = route == ExoOutputRoute.MIDTONES
    val direct get() = route == ExoOutputRoute.DIRECT

    // A TV or an external display can change its HDR capability without resizing
    // the Surface. Wait for two matching readings across HDMI renegotiation.
    private var nextDisplayCheck = 0L
    private var lastDisplayProfile = profile

    fun displayChanged(nowMs: Long, read: () -> HdrMidtones.Profile?): Boolean {
        if (profile == null || nowMs < nextDisplayCheck) return false
        nextDisplayCheck = nowMs + 1_000
        val current = read()
        val changed = current != profile && current == lastDisplayProfile
        lastDisplayProfile = current
        return changed
    }

    private val glReady by lazy {
        try {
            GlUtil.isColorTransferSupported(C.COLOR_TRANSFER_ST2084) && GlUtil.isYuvTargetExtensionSupported()
        } catch (_: Exception) { false } catch (_: LinkageError) { false }
    }

    fun wrap(factory: RenderersFactory): RenderersFactory = RenderersFactory { handler, video, audio, text, metadata ->
        factory.createRenderers(handler, video, audio, text, metadata).also { renderers ->
            val index = renderers.indexOfFirst { it is MediaCodecVideoRenderer }
            if (index >= 0) renderers[index] = SelectingRenderer(renderers[index] as MediaCodecVideoRenderer)
        }
    }

    private inner class SelectingRenderer(private val codec: MediaCodecVideoRenderer) : ForwardingRenderer(codec) {
        private var pendingSdrEffects: Any? = null
        private var graphAttached = false

        override fun handleMessage(messageType: Int, message: Any?) {
            if (messageType == Renderer.MSG_SET_VIDEO_EFFECTS) {
                when (route) {
                    null -> { pendingSdrEffects = message; return }
                    ExoOutputRoute.SDR -> graphAttached = true
                    else -> return // Never install manual SDR changes over HDR or a protected surface.
                }
            }
            super.handleMessage(messageType, message)
        }

        override fun enable(configuration: RendererConfiguration, formats: Array<out Format>, stream: SampleStream,
            positionUs: Long, joining: Boolean, mayRenderStartOfStream: Boolean, startPositionUs: Long,
            offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
            val target = exoOutputRoute(formats, configuration.tunneling, Build.VERSION.SDK_INT, profile) { glReady }
            if (route == null) {
                route = target
                if (active) {
                    graphAttached = true
                    codec.setVideoEffects(listOf(ExoHdrMidtoneEffect(requireNotNull(profile))))
                } else if (target == ExoOutputRoute.SDR) {
                    pendingSdrEffects?.let {
                        graphAttached = true
                        super.handleMessage(Renderer.MSG_SET_VIDEO_EFFECTS, it)
                    }
                }
                pendingSdrEffects = null
            } else {
                verifyCompatible(target)
            }
            super.enable(configuration, formats, stream, positionUs, joining, mayRenderStartOfStream,
                startPositionUs, offsetUs, mediaPeriodId)
        }

        override fun replaceStream(formats: Array<out Format>, stream: SampleStream, startPositionUs: Long,
            offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
            if (graphAttached) {
                verifyCompatible(exoOutputRoute(formats, false, Build.VERSION.SDK_INT, profile) { glReady })
            }
            super.replaceStream(formats, stream, startPositionUs, offsetUs, mediaPeriodId)
        }

        private fun verifyCompatible(target: ExoOutputRoute) {
            // Media3 cannot detach its graph in place. Use the existing one-time direct retry
            // rather than submitting DRM, HLG, DV or SDR frames to an old PQ graph.
            if (graphAttached && route != target) throw ExoPlaybackException.createForUnexpected(
                IllegalStateException("Video output color space changed"),
                PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)
        }
    }
}

@UnstableApi
private class ExoHdrMidtoneEffect(private val profile: HdrMidtones.Profile) : GlEffect {
    override fun isNoOp(inputWidth: Int, inputHeight: Int) = false

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (!useHdr) throw VideoFrameProcessingException("PQ output unavailable")
        return ExoHdrMidtoneProgram(profile)
    }
}

/** Media3's high precision HDR textures use linear BT.2020 with 1.0 representing 10,000 nits. */
internal fun exoMidtoneFragmentShader(profile: HdrMidtones.Profile) = """
precision highp float;
uniform highp sampler2D uTexSampler;
varying highp vec2 vTexSamplingCoord;
${HdrMidtones.linearGlsl(profile)}
void main() {
    vec4 source = texture2D(uTexSampler, vTexSamplingCoord);
    gl_FragColor = vec4(liftLinearMidtones(source.rgb), source.a);
}
"""

@UnstableApi
private class ExoHdrMidtoneProgram(profile: HdrMidtones.Profile) : BaseGlShaderProgram(true, 1) {
    private val program = try {
        GlProgram(EXO_NOISE_VERTEX_SHADER, exoMidtoneFragmentShader(profile)).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }

    override fun configure(inputWidth: Int, inputHeight: Int) = Size(inputWidth, inputHeight)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        try { program.delete() }
        catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        finally { super.release() }
    }
}
