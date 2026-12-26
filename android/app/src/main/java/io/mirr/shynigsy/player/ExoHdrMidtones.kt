package io.mirr.shynigsy.player

import android.content.Context
import android.opengl.GLES20
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.common.VideoFrameProcessor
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

// Server labels are vetoes only. Profile and transfer are verified on the selected video track.
private val sourceDvProfile = Regex("""(?:dolby[\s_.-]*vision|dovi|dvhe|dvh1|\bdv\b)[\s_.:-]*(?:profile|p)?[\s_.:-]*(\d+)""",
    RegexOption.IGNORE_CASE)

internal fun exoHdrSourceAllowed(codec: String?): Boolean {
    val label = codec.orEmpty().lowercase().filter { it.isLetterOrDigit() || it == '+' }
    sourceDvProfile.find(codec.orEmpty())?.let { if (it.groupValues[1].toIntOrNull() != 8) return false }
    return listOf("hdr10+", "hdr10plus", "smpte2094", "hdrvivid", "dvav", "dva1", "dav1").none { it in label }
}

private val compatibleDolbyVision = Regex("""(?:dvhe|dvh1)\.0?8(?:\.\d+)?""", RegexOption.IGNORE_CASE)

/** Profile 8 may carry a compatible base layer. Never guess PQ from the profile alone. */
internal fun exoHdrPictureSupported(format: Format): Boolean {
    val color = format.colorInfo ?: return false
    val codec = format.codecs.orEmpty().trim()
    val supported = when (exoPictureUnsupportedReason(format)) {
        ExoPictureUnsupportedReason.DOLBY_VISION ->
            (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION || format.sampleMimeType == MimeTypes.VIDEO_H265) &&
                compatibleDolbyVision.matches(codec)
        ExoPictureUnsupportedReason.HDR ->
            (format.sampleMimeType == MimeTypes.VIDEO_H265 || format.sampleMimeType == MimeTypes.VIDEO_AV1 ||
                format.sampleMimeType == MimeTypes.VIDEO_VP9) && HdrMidtones.allowsCodec(codec)
        else -> false // includes DRM
    }
    return supported && color.colorSpace == C.COLOR_SPACE_BT2020 &&
        (color.colorTransfer == C.COLOR_TRANSFER_ST2084 || color.colorTransfer == C.COLOR_TRANSFER_HLG) &&
        color.colorRange == C.COLOR_RANGE_LIMITED &&
        (color.lumaBitdepth == Format.NO_VALUE || color.lumaBitdepth == 10) &&
        (color.chromaBitdepth == Format.NO_VALUE || color.chromaBitdepth == 10)
}

private fun compatibleHdrSet(formats: List<Format>): Boolean {
    val first = formats.firstOrNull() ?: return false
    return formats.all { exoHdrPictureSupported(it) && it.colorInfo?.colorTransfer == first.colorInfo?.colorTransfer &&
        exoPictureUnsupportedReason(it) == exoPictureUnsupportedReason(first) }
}

internal fun exoHdrPictureSupported(tracks: Tracks): Boolean = compatibleHdrSet(
    tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { group ->
        (0 until group.length).filter(group::isTrackSelected).map { group.getTrackFormat(it) }
    })

internal enum class ExoOutputRoute { DIRECT, SDR, MIDTONES }

/** REDRAW replays the current graph. Replacing that graph with SDR effects would lose HDR. */
internal fun exoEffectMessageAllowed(output: ExoOutputRoute, message: Any?): Boolean =
    output == ExoOutputRoute.SDR || output == ExoOutputRoute.MIDTONES && message == VideoFrameProcessor.REDRAW

internal data class ExoHdrOutput(val route: ExoOutputRoute, val manualOnly: Boolean = false,
    val hlg: Boolean = false, val canEditHdr: Boolean = false)

/** No GL probing for SDR, tunneling, ambiguous tracks, or when retrying without effects. */
internal fun exoHdrOutput(formats: Array<out Format>, tunneling: Boolean, sdk: Int,
    profile: HdrMidtones.Profile?, adjusted: Boolean, sourceCodec: String? = null,
    glReady: (Boolean) -> Boolean): ExoHdrOutput {
    if (tunneling || formats.isEmpty()) return ExoHdrOutput(ExoOutputRoute.DIRECT)
    if (formats.all { exoPictureUnsupportedReason(it) == null }) return ExoHdrOutput(ExoOutputRoute.SDR)
    val first = formats.first()
    val hlg = first.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG
    // The extractor may expose just a compatible HEVC base. Preserve direct playback by default.
    val manual = hlg || exoPictureUnsupportedReason(first) == ExoPictureUnsupportedReason.DOLBY_VISION ||
        !HdrMidtones.allowsCodec(sourceCodec)
    // Media3 1.10.1 rejects PQ output below API 33. A graph there could tone-map to SDR.
    val editable = sdk >= 33 && profile != null && exoHdrSourceAllowed(sourceCodec) &&
        compatibleHdrSet(formats.asList()) && glReady(hlg)
    val attached = editable && (!manual || adjusted)
    return ExoHdrOutput(if (attached) ExoOutputRoute.MIDTONES else ExoOutputRoute.DIRECT, manual, hlg, editable)
}

/**
 * Per player. Renderer.enable is the first point with the selected formats and the last point
 * before MediaCodecVideoRenderer creates its sink. Keep Exo's original audio/text renderers.
 */
@UnstableApi
internal class ExoHdrMidtoneRoute(private val profile: HdrMidtones.Profile?, private val sourceCodec: String? = null) {
    @Volatile private var output: ExoHdrOutput? = null
    private val route get() = output?.route
    val active get() = route == ExoOutputRoute.MIDTONES
    val direct get() = route == ExoOutputRoute.DIRECT
    val manualOnly get() = output?.manualOnly == true
    val canEditHdr get() = output?.canEditHdr == true
    val automaticHdrMidtones get() = profile.takeUnless { manualOnly }
    @Volatile internal var picture = exoHdrControls(PictureSettings())
        private set

    fun setPictureSettings(settings: PictureSettings) {
        picture = exoHdrControls(settings)
    }

    @Volatile internal var midtoneLogGain = profile?.logGain?.toFloat() ?: 0f
        private set

    // Publish one value to the GL thread. Leave the display profile and routing checks intact.
    fun setHdrMidtonePercent(percent: Int?) {
        val automatic = automaticHdrMidtones ?: return
        midtoneLogGain = HdrMidtones.withOverride(automatic, percent).logGain.toFloat()
    }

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

    private val pqReady by lazy {
        try {
            GlUtil.isColorTransferSupported(C.COLOR_TRANSFER_ST2084) && GlUtil.isYuvTargetExtensionSupported()
        } catch (_: Exception) { false } catch (_: LinkageError) { false }
    }

    private val hlgReady by lazy {
        try {
            // Media3 prefers PQ for HLG on API 33 and native HLG on API 34+.
            if (Build.VERSION.SDK_INT == 33 && pqReady) true
            else GlUtil.isColorTransferSupported(C.COLOR_TRANSFER_HLG) && GlUtil.isYuvTargetExtensionSupported()
        } catch (_: Exception) { false } catch (_: LinkageError) { false }
    }

    private fun select(formats: Array<out Format>, tunneling: Boolean) =
        exoHdrOutput(formats, tunneling, Build.VERSION.SDK_INT, profile, picture.adjusted, sourceCodec) { hlg ->
            if (hlg) hlgReady else pqReady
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
                val output = route
                if (output == null) {
                    if (message != VideoFrameProcessor.REDRAW) pendingSdrEffects = message
                    return
                }
                if (!exoEffectMessageAllowed(output, message)) return
                graphAttached = true
            }
            super.handleMessage(messageType, message)
        }

        override fun enable(configuration: RendererConfiguration, formats: Array<out Format>, stream: SampleStream,
            positionUs: Long, joining: Boolean, mayRenderStartOfStream: Boolean, startPositionUs: Long,
            offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
            val target = select(formats, configuration.tunneling)
            if (route == null) {
                output = target
                if (active) {
                    graphAttached = true
                    codec.setVideoEffects(listOf(ExoHdrMidtoneEffect(
                        { if (target.manualOnly) 0f else midtoneLogGain }, { picture }, target.hlg)))
                } else if (target.route == ExoOutputRoute.SDR) {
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
                verifyCompatible(select(formats, false))
            }
            super.replaceStream(formats, stream, startPositionUs, offsetUs, mediaPeriodId)
        }

        private fun verifyCompatible(target: ExoHdrOutput) {
            // Media3 cannot detach its graph in place. Use the existing one-time direct retry
            // rather than submitting DRM, HLG, DV or SDR frames to an old PQ graph.
            if (graphAttached && output != target) throw ExoPlaybackException.createForUnexpected(
                IllegalStateException("Video output color space changed"),
                PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)
        }
    }
}

@UnstableApi
private class ExoHdrMidtoneEffect(private val logGain: () -> Float, private val picture: () -> ExoHdrControls,
    private val hlg: Boolean) : GlEffect {
    override fun isNoOp(inputWidth: Int, inputHeight: Int) = false

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (!useHdr) throw VideoFrameProcessingException("HDR output unavailable")
        return ExoHdrMidtoneProgram(logGain, picture, hlg)
    }
}

/** One linear BT.2020 pass. Preserve the automatic adjustment when all manual sliders are zero. */
internal fun exoMidtoneFragmentShader(hlg: Boolean = false) = """
precision highp float;
uniform highp sampler2D uTexSampler;
uniform highp float uMidtoneLogGain;
varying highp vec2 vTexSamplingCoord;
${HdrMidtones.linearUniformGlsl()}
${exoHdrCorrectionGlsl(hlg)}
void main() {
    vec4 source = texture2D(uTexSampler, vTexSamplingCoord);
    vec3 adjusted = adjustHdrPicture(source.rgb);
    if (uMidtoneLogGain > 0.0) adjusted = liftLinearMidtones(adjusted);
    gl_FragColor = vec4(adjusted, source.a);
}
"""

@UnstableApi
private class ExoHdrMidtoneProgram(private val logGain: () -> Float, private val picture: () -> ExoHdrControls,
    hlg: Boolean) : BaseGlShaderProgram(true, 1) {
    private val step = FloatArray(2)
    private val program = try {
        GlProgram(EXO_NOISE_VERTEX_SHADER, exoMidtoneFragmentShader(hlg)).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        require(inputWidth > 0 && inputHeight > 0)
        step[0] = 1f / inputWidth
        step[1] = 1f / inputHeight
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setFloatUniform("uMidtoneLogGain", logGain())
            val values = picture()
            program.setFloatsUniform("uStep", step)
            program.setFloatUniform("uExposure", values.exposure)
            program.setFloatUniform("uContrast", values.contrast)
            program.setFloatUniform("uSaturation", values.saturation)
            program.setFloatUniform("uSharpness", values.sharpness)
            program.setFloatUniform("uDenoise", values.denoise)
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
