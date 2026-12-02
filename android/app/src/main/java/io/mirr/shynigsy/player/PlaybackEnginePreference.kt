package io.mirr.shynigsy.player

/** A user choice is persisted, while the active engine is determined per playback. */
internal enum class PlaybackEnginePreference(val key: String, val label: String) {
    AUTO("auto", "자동"), MPV("mpv", "MPV"), EXO("exo", "ExoPlayer");

    companion object {
        fun fromKey(value: String?): PlaybackEnginePreference = entries.firstOrNull { it.key == value } ?: AUTO
    }
}

internal enum class EngineStart { AUTO, MPV, MANUAL_EXO, SAFE_MPV }

/** Explicit Exo still respects sources that require MPV's timebase or privacy handling. */
internal fun engineStart(preference: PlaybackEnginePreference, forceMpv: Boolean,
    serverConversion: Boolean, privateMedia: Boolean, softwareOnly: Boolean,
    nativeTextRestore: Boolean, sessionMissing: Boolean, nativeFormat: Boolean = false, libraryShaderSelected: Boolean = false,
    sourceVideoCodec: String? = null, selectedAudioCodec: String? = null): EngineStart {
    // A saved MPV shader would otherwise send the next item through MPV → Exo → MPV.
    if (forceMpv || (preference == PlaybackEnginePreference.AUTO && libraryShaderSelected)) return EngineStart.MPV
    if (preference == PlaybackEnginePreference.MPV) return EngineStart.MPV
    // The automatic policy below only considers AVC/AAC. If the authenticated
    // playback response already excludes that candidate, start MPV immediately
    // instead of waiting for the same answer from two more metadata requests.
    // Missing metadata still takes the existing probe; manual Exo is unchanged.
    if (preference == PlaybackEnginePreference.AUTO) {
        fun known(value: String?) = value?.trim()?.lowercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (known(sourceVideoCodec)?.let { it !in setOf("h264", "avc", "avc1") } == true ||
            known(selectedAudioCodec)?.let { it !in setOf("aac", "mp4a") } == true) return EngineStart.MPV
    }
    // Both engines support the saved fit/crop/stretch and zoom choices. A display
    // preference must not silently override the user's playback-engine choice.
    val requiresMpv = serverConversion || privateMedia || softwareOnly || nativeTextRestore || sessionMissing || nativeFormat
    if (requiresMpv) return if (preference == PlaybackEnginePreference.EXO) EngineStart.SAFE_MPV else EngineStart.MPV
    return if (preference == PlaybackEnginePreference.EXO) EngineStart.MANUAL_EXO else EngineStart.AUTO
}
