package io.mirr.shynigsy.player

/** An explicit engine choice remains fixed for replay, retries and following episodes. */
internal enum class PlaybackEnginePreference(val key: String, val label: String) {
    MPV("mpv", "MPV"), EXO("exo", "ExoPlayer");

    companion object {
        /** Old automatic/unknown settings migrate to the established MPV default. */
        fun fromKey(value: String?): PlaybackEnginePreference = entries.firstOrNull { it.key == value } ?: MPV
    }
}

internal enum class EngineStart { MPV, MANUAL_EXO }

/** Source hints may explain a playback error, but never override the user's engine. */
@Suppress("UNUSED_PARAMETER")
internal fun engineStart(preference: PlaybackEnginePreference, forceMpv: Boolean = false,
    serverConversion: Boolean = false, privateMedia: Boolean = false, softwareOnly: Boolean = false,
    nativeTextRestore: Boolean = false, sessionMissing: Boolean = false, nativeFormat: Boolean = false,
    libraryShaderSelected: Boolean = false, sourceVideoCodec: String? = null,
    selectedAudioCodec: String? = null): EngineStart =
    if (preference == PlaybackEnginePreference.EXO) EngineStart.MANUAL_EXO else EngineStart.MPV
