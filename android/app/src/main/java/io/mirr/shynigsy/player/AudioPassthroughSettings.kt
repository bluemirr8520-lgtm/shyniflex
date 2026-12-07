package io.mirr.shynigsy.player

import androidx.media3.common.PlaybackException

internal const val AUDIO_PASSTHROUGH_SETTING = "audio_passthrough"

/** Encoded audio cannot run through the PCM speed/pitch processor. */
internal fun exoAudioPassthroughEnabled(requested: Boolean, speed: Float): Boolean =
    requested && speed == 1f

internal fun recreateExoAudioForSpeed(requested: Boolean, previous: Float, next: Float): Boolean =
    exoAudioPassthroughEnabled(requested, previous) != exoAudioPassthroughEnabled(requested, next)

/** A receiver can advertise an encoded format and still reject its AudioTrack. Retry PCM once. */
internal fun retryExoAudioAsPcm(attempted: Boolean, alreadyBypassed: Boolean, errorCode: Int): Boolean =
    attempted && !alreadyBypassed && errorCode in setOf(
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
    )
