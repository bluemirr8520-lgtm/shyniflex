package io.mirr.shynigsy.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class ExoPassthroughAudioSinkTest {
    @Test fun defaultModeRequiresDecodingEvenWhenReceiverAcceptsCompressedAudio() {
        val sink = ExoPassthroughAudioSink(deviceSink { AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY })
        for (mimeType in listOf(
            MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC,
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_TRUEHD,
            MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_FLAC,
        )) {
            val format = Format.Builder().setSampleMimeType(mimeType).build()
            assertFalse(mimeType, sink.supportsFormat(format))
            assertEquals(mimeType, AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(format))
        }
    }

    @Test fun pcmRetainsDeviceSupportAndConversionRequirements() {
        val pcm = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        for (support in listOf(AudioSink.SINK_FORMAT_UNSUPPORTED,
            AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING)) {
            val sink = ExoPassthroughAudioSink(deviceSink { support })
            assertEquals(support, sink.getFormatSupport(pcm))
            assertEquals(support != AudioSink.SINK_FORMAT_UNSUPPORTED, sink.supportsFormat(pcm))
        }
    }

    @Test fun enabledModeUsesCurrentReceiverSupportAndFallsBackForUnsupportedFormats() {
        var receiverSupportsAc3 = true
        val sink = ExoPassthroughAudioSink(deviceSink {
            if (receiverSupportsAc3 && it.sampleMimeType == MimeTypes.AUDIO_AC3)
                AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else AudioSink.SINK_FORMAT_UNSUPPORTED
        }, audioPassthroughEnabled = true)
        val ac3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).build()
        val trueHd = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_TRUEHD).build()
        assertTrue(sink.supportsFormat(ac3))
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(ac3))
        assertFalse(sink.supportsFormat(trueHd))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(trueHd))
        receiverSupportsAc3 = false
        assertFalse(sink.supportsFormat(ac3))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(ac3))
    }

    @Test fun offloadCannotBypassEitherOutputMode() {
        for (enabled in listOf(false, true)) {
            val receivedModes = mutableListOf<Int>()
            val device = Proxy.newProxyInstance(AudioSink::class.java.classLoader,
                arrayOf(AudioSink::class.java)) { _, method, arguments ->
                when (method.name) {
                    "getFormatOffloadSupport" -> AudioOffloadSupport.Builder()
                        .setIsFormatSupported(true).build()
                    "setOffloadMode" -> { receivedModes += arguments[0] as Int; null }
                    else -> error("Unexpected device call: ${method.name}")
                }
            } as AudioSink
            val sink = ExoPassthroughAudioSink(device, enabled)
            val encoded = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).build()
            assertFalse(sink.getFormatOffloadSupport(encoded).isFormatSupported)
            sink.setOffloadMode(AudioSink.OFFLOAD_MODE_ENABLED_GAPLESS_NOT_REQUIRED)
            assertEquals(listOf(AudioSink.OFFLOAD_MODE_DISABLED), receivedModes)
        }
    }

    private fun deviceSink(support: (Format) -> Int): AudioSink = Proxy.newProxyInstance(
        AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java),
    ) { _, method, arguments ->
        when (method.name) {
            "supportsFormat" -> support(arguments[0] as Format) != AudioSink.SINK_FORMAT_UNSUPPORTED
            "getFormatSupport" -> support(arguments[0] as Format)
            else -> error("Unexpected device call: ${method.name}")
        }
    } as AudioSink
}
