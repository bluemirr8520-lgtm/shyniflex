package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SubtitleTrack
import io.mirr.shynigsy.player.subtitles.preferredSubtitle

/** Both engines expose original-file time, including after a 480p HLS seek.
 * Before a delayed first cue the overlay must stay empty, not display cue zero. */
internal fun subtitleSourceTimeMs(positionMs: Long, offsetMs: Long): Long? =
    (positionMs + offsetMs).takeIf { it >= 0 }

/** The converted stream contains no original native text. Resolve only against
 * its newly authorized list, even when that list arrives after the first frame. */
internal fun convertedSubtitleSelection(
    spec: PlaybackSpec,
    previous: SubtitleTrack?,
    native: PlaybackTrackPreference?,
    samePart: Boolean,
    manual: Boolean,
): SubtitleTrack? {
    if (samePart && previous != null) {
        // An embedded track becomes an external WebVTT row during conversion.
        // Stable IDs distinguish tracks with identical names and languages.
        spec.subtitles.singleOrNull { it.id == previous.id }?.let { return it }
    }
    val matched = if (previous != null) replacementSubtitle(previous, spec.subtitles)
        else native?.let { preference ->
            matchingPlaybackTrack(preference, spec.subtitles.map {
                PlaybackTrackPreference(it.language, it.title ?: it.label)
            })?.let(spec.subtitles::get)
        }
    return matched ?: if (manual) null else preferredSubtitle(spec)
}

/** A late result must never be attached to another playback or authorization context. */
internal fun sameDeferredSubtitleSource(current: PlaybackSpec, candidate: PlaybackSpec): Boolean =
    candidate.subtitlesPending && candidate.itemId == current.itemId && candidate.partId == current.partId &&
        candidate.libraryId == current.libraryId && candidate.viewItemId == current.viewItemId &&
        candidate.sessionId == current.sessionId && candidate.progressToken == current.progressToken &&
        candidate.url == current.url

/** Do not override a user's choice made while the server list was loading. */
internal fun deferredSubtitleSelection(
    spec: PlaybackSpec,
    savedId: Int?,
    previous: SubtitleTrack?,
    enabled: Boolean,
    manuallySelected: Boolean,
    nativePreferencePending: Boolean,
    selectionUnchanged: Boolean,
    convertedNative: PlaybackTrackPreference? = null,
    samePart: Boolean = false,
): SubtitleTrack? {
    if (!enabled || !selectionUnchanged) return null
    if (savedId != null) return spec.subtitles.firstOrNull { it.id == savedId }
    if (nativePreferencePending) return null
    if (spec.isServerConversion) return convertedSubtitleSelection(
        spec, previous, convertedNative, samePart, manuallySelected)
    // A transport refresh may give the explicitly chosen subtitle a new ID.
    // Only restore that carried choice; never guess a default for a manual choice.
    if (manuallySelected) return previous?.let { replacementSubtitle(it, spec.subtitles) }
    return replacementSubtitle(previous, spec.subtitles) ?: preferredSubtitle(spec)
}
