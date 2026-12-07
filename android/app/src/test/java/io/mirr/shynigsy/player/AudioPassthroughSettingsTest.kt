package io.mirr.shynigsy.player

import org.junit.Assert.*
import org.junit.Test
import androidx.media3.common.PlaybackException

class AudioPassthroughSettingsTest {
    @Test fun disabledNeverRequestsEncodedAudio() {
        for (speed in listOf(0.5f, 1f, 2f)) assertFalse(exoAudioPassthroughEnabled(false, speed))
    }

    @Test fun enabledUsesEncodedAudioOnlyAtNormalSpeed() {
        assertTrue(exoAudioPassthroughEnabled(true, 1f))
        for (speed in listOf(0.5f, 1.25f, 2f, Float.NaN, Float.POSITIVE_INFINITY))
            assertFalse(exoAudioPassthroughEnabled(true, speed))
    }

    @Test fun leavingAndReturningToNormalSpeedReconfiguresAudio() {
        assertTrue(recreateExoAudioForSpeed(true, 1f, 1.25f))
        assertTrue(recreateExoAudioForSpeed(true, 0.5f, 1f))
    }

    @Test fun pcmSpeedChangesDoNotRestartVideo() {
        assertFalse(recreateExoAudioForSpeed(true, 1.5f, 2f))
        assertFalse(recreateExoAudioForSpeed(false, 1f, 2f))
        assertFalse(recreateExoAudioForSpeed(true, 1f, 1f))
    }

    @Test fun failedReceiverGetsOnlyOnePcmRetry() {
        for (code in listOf(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)) {
            assertTrue(retryExoAudioAsPcm(true, false, code))
            assertFalse(retryExoAudioAsPcm(true, true, code))
            assertFalse(retryExoAudioAsPcm(false, false, code))
        }
    }

    @Test fun networkVideoAndDecoderErrorsAreNotMistakenForOutputRejection() {
        for (code in listOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED, PlaybackException.ERROR_CODE_UNSPECIFIED))
            assertFalse(retryExoAudioAsPcm(true, false, code))
    }
}
