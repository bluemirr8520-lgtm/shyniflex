package io.mirr.shynigsy.player

/** A deliberate Exo choice can validate its own video/audio without opening MPV first.
 * Keep native identity checks for enabled in-band text and a non-default or unmapped
 * audio choice, whose container stream index cannot be inferred from Media3 ordinals.
 * The direct path still requires supported selected video AND audio before unpausing;
 * a missing audio track or a decoder failure falls back to MPV. */
internal fun manualExoCanStartWithoutNativeProbe(textIndependent: Boolean,
    selectedAudioStreamIndex: Int?, selectedAudioStreamOrdinal: Int?,
    pendingAudioPreference: PlaybackTrackPreference? = null,
    previousAudioTracks: List<PlaybackTrackPreference> = emptyList()): Boolean =
    textIndependent && (pendingAudioPreference == null ||
        previousAudioTracks.singleOrNull() == pendingAudioPreference) && when (selectedAudioStreamOrdinal) {
        0 -> true
        null -> selectedAudioStreamIndex == null
        else -> false
    }

/** A handoff from a verified single-audio source cannot silently substitute another
 * exposed track. Keep the pending preference intact when returning to MPV. */
internal fun manualExoAudioRestoreSafe(pending: PlaybackTrackPreference?,
    supportedTracks: List<Boolean>): Boolean = pending == null || supportedTracks.singleOrNull() == true
