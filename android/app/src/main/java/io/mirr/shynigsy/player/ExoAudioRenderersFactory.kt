package io.mirr.shynigsy.player

import android.content.Context
import android.os.Handler
import androidx.annotation.RequiresApi
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/** Audio policy shared by neutral and picture-corrected Exo playback. */
@UnstableApi
internal open class ExoAudioRenderersFactory(
    context: Context,
    private val audioPassthroughEnabled: Boolean = false,
) : DefaultRenderersFactory(context) {
    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        // Prefer device decoding or configured passthrough, then decode unsupported audio to PCM.
        super.buildAudioRenderers(context, EXTENSION_RENDERER_MODE_ON, mediaCodecSelector,
            enableDecoderFallback, audioSink, eventHandler, eventListener, out)
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioOutputPlaybackParams: Boolean,
    ): AudioSink? {
        val sink = super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams)
            ?: return null
        // Keep Media3's live route/capability detection and PCM fallback when enabled.
        // A new player is required when this policy changes; an already configured
        // compressed renderer cannot switch to a decoder by changing sink support alone.
        return ExoPassthroughAudioSink(sink, audioPassthroughEnabled)
    }
}

/** Declining encoded formats makes MediaCodecAudioRenderer select an audio decoder. */
@UnstableApi
internal class ExoPassthroughAudioSink(
    sink: AudioSink,
    private val audioPassthroughEnabled: Boolean = false,
) : ForwardingAudioSink(sink) {
    override fun supportsFormat(format: Format): Boolean =
        (audioPassthroughEnabled || format.sampleMimeType == MimeTypes.AUDIO_RAW) &&
            super.supportsFormat(format)

    override fun getFormatSupport(format: Format): Int =
        if (audioPassthroughEnabled || format.sampleMimeType == MimeTypes.AUDIO_RAW) super.getFormatSupport(format)
        else AudioSink.SINK_FORMAT_UNSUPPORTED

    // Offload is distinct from receiver passthrough. Keep it disabled in both modes
    // so it cannot bypass the PCM policy or interfere with playback speed changes.
    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
        AudioOffloadSupport.DEFAULT_UNSUPPORTED

    @RequiresApi(29)
    override fun setOffloadMode(offloadMode: Int) {
        super.setOffloadMode(AudioSink.OFFLOAD_MODE_DISABLED)
    }
}
