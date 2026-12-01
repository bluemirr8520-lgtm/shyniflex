package io.mirr.shynigsy.player

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import org.junit.Assert.*
import org.junit.Test

class ManualExoStartPolicyTest {
    @Test fun runtimeAudioChoiceKeepsNativeProbeUnlessThePreviousSourceHasExactlyOneMatchingTrack() {
        val main = PlaybackTrackPreference("en", "Main")
        val commentary = PlaybackTrackPreference("en", "Commentary")
        val unnamed = PlaybackTrackPreference(null, null)
        fun direct(pending: PlaybackTrackPreference, previous: List<PlaybackTrackPreference>) =
            manualExoCanStartWithoutNativeProbe(true, 1, 0, pending, previous)
        assertTrue(direct(main, listOf(main)))
        assertTrue(direct(unnamed, listOf(unnamed)))
        assertFalse(direct(commentary, listOf(main, commentary)))
        assertFalse(direct(main, listOf(main, main)))
        assertFalse(direct(main, listOf(commentary)))
        assertFalse(direct(main, emptyList()))
        assertFalse(direct(unnamed, listOf(unnamed, unnamed)))
    }

    @Test fun restoringManualAudioRequiresOneSupportedExoTrackWithoutGuessingFromLabels() {
        val pending = PlaybackTrackPreference(null, null)
        assertTrue(manualExoAudioRestoreSafe(pending, listOf(true)))
        assertFalse(manualExoAudioRestoreSafe(pending, emptyList()))
        assertFalse(manualExoAudioRestoreSafe(pending, listOf(false)))
        assertFalse(manualExoAudioRestoreSafe(pending, listOf(true, true)))
        assertFalse(manualExoAudioRestoreSafe(pending, listOf(true, false)))
        assertTrue(manualExoAudioRestoreSafe(null, listOf(true, true)))
    }

    @Test fun subtitleOffAndVerifiedOverlayStartTheRequestedEngineWithoutMpvHeaders() {
        for (textIndependent in listOf(
            manualExoMayIgnoreInBandText(subtitlesEnabled = false, verifiedOverlay = false),
            manualExoMayIgnoreInBandText(subtitlesEnabled = true, verifiedOverlay = true))) {
            assertTrue(manualExoCanStartWithoutNativeProbe(textIndependent, null, null))
            assertTrue(manualExoCanStartWithoutNativeProbe(textIndependent, 1, 0))
        }
    }

    @Test fun enabledUnverifiedTextAndNonDefaultAudioKeepNativeIdentityChecks() {
        assertFalse(manualExoCanStartWithoutNativeProbe(
            manualExoMayIgnoreInBandText(true, false), null, null))
        assertFalse(manualExoCanStartWithoutNativeProbe(true, 3, null))
        assertFalse(manualExoCanStartWithoutNativeProbe(true, 3, 1))
        assertFalse(manualExoCanStartWithoutNativeProbe(true, null, -1))
    }

    @Test fun directExoStillRejectsUnsupportedOrMissingVideoAudioAndSelectedBitmapSubtitles() {
        val video = ExtractedTrack(C.TRACK_TYPE_VIDEO, MimeTypes.VIDEO_H265, true, true)
        val audio = ExtractedTrack(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_AAC, true, true)
        val bitmap = ExtractedTrack(C.TRACK_TYPE_TEXT, MimeTypes.APPLICATION_PGS, false, false)
        fun safe(vararg tracks: ExtractedTrack) = manuallyExtractedTracksSafe(
            tracks.toList(), embeddedExpected = false, sourceHasAudio = true, ignoreText = true)
        assertTrue(safe(video, audio, bitmap))
        assertFalse(safe(video, bitmap))
        assertFalse(safe(audio, bitmap))
        assertFalse(safe(video.copy(supported = false), audio))
        assertFalse(safe(video, audio.copy(supported = false)))
        assertFalse(safe(video, audio, bitmap.copy(selected = true)))
        assertFalse(manualExoMayIgnoreInBandText(true, false))
    }
}
