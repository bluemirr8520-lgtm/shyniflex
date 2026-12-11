package io.mirr.shynigsy.player

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import org.junit.Assert.*
import org.junit.Test

class PlaybackEnginePreferenceTest {
    @Test fun automaticAndUnknownSettingsMigrateToMpvAndChoicesContainOnlyExplicitEngines() {
        assertEquals(listOf("mpv", "exo"), PlaybackEnginePreference.entries.map { it.key })
        for (saved in listOf(null, "auto", "invalid", ""))
            assertEquals(PlaybackEnginePreference.MPV, PlaybackEnginePreference.fromKey(saved))
        assertEquals(PlaybackEnginePreference.EXO, PlaybackEnginePreference.fromKey("exo"))
    }

    @Test fun sourceAndFailureHintsNeverOverrideAnExplicitEngine() {
        for (preference in PlaybackEnginePreference.entries) {
            val expected = if (preference == PlaybackEnginePreference.EXO) EngineStart.MANUAL_EXO else EngineStart.MPV
            assertEquals(expected, engineStart(preference))
            assertEquals(expected, engineStart(preference, forceMpv = true, serverConversion = true,
                privateMedia = true, softwareOnly = true, nativeTextRestore = true, sessionMissing = true,
                nativeFormat = true, libraryShaderSelected = true, sourceVideoCodec = "wmv3", selectedAudioCodec = "dts"))
        }
    }

    @Test fun unknownOrUnsupportedSubtitlesDoNotRejectPlayableExoAudioVideo() {
        val video = ExtractedTrack(C.TRACK_TYPE_VIDEO, MimeTypes.VIDEO_H265, true, true)
        val audio = ExtractedTrack(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_E_AC3, true, true)
        val unavailable = ExtractedTrack(C.TRACK_TYPE_TEXT, MimeTypes.APPLICATION_PGS, false, false)
        assertNull(fixedExoUnsupportedAvType(listOf(video, audio, unavailable), false))
        assertNull(fixedExoUnsupportedAvType(listOf(video), false))
        assertNull(fixedExoUnsupportedAvType(listOf(video.copy(selected = false), audio.copy(selected = false)), false))
        val unsupportedVideo = video.copy(selected = false, supported = false)
        val unsupportedAudio = audio.copy(selected = false, supported = false)
        assertNull(fixedExoUnsupportedAvType(listOf(unsupportedVideo, audio), true))
        assertEquals(C.TRACK_TYPE_VIDEO, fixedExoUnsupportedAvType(listOf(unsupportedVideo, audio), false))
        assertEquals(C.TRACK_TYPE_AUDIO, fixedExoUnsupportedAvType(listOf(video, unsupportedAudio), true))
        assertNull(fixedExoUnsupportedAvType(listOf(video, unsupportedAudio, audio), true))
    }

    @Test fun manualExoAcceptsSupportedAdditionalCodecsWithoutDroppingEmbeddedSubtitles() {
        val video = ExtractedTrack(C.TRACK_TYPE_VIDEO, MimeTypes.VIDEO_H265, true, true)
        val audio = ExtractedTrack(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_E_AC3, true, true)
        val text = ExtractedTrack(C.TRACK_TYPE_TEXT, MimeTypes.APPLICATION_TX3G, true, false)
        assertTrue(manuallyExtractedTracksSafe(listOf(video, audio), false, true))
        assertTrue(manuallyExtractedTracksSafe(listOf(video), false, false))
        assertTrue(manuallyExtractedTracksSafe(listOf(video, audio, text), true, true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video), false, true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video, audio), true, true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video, audio, text.copy(supported = false)), true, true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video, audio, text.copy(mime = MimeTypes.TEXT_SSA)), true, true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video.copy(supported = false), audio), false, true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video, audio.copy(supported = false)), false, true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video, audio, text), false, true))
    }

    @Test fun manualExoIgnoresInBandTextOnlyWhenDisabledOrReplacedByLoadedOverlay() {
        assertTrue(manualExoMayIgnoreInBandText(false, false))
        assertTrue(manualExoMayIgnoreInBandText(false, true))
        assertTrue(manualExoMayIgnoreInBandText(true, true))
        assertFalse(manualExoMayIgnoreInBandText(true, false))
        val video = ExtractedTrack(C.TRACK_TYPE_VIDEO, MimeTypes.VIDEO_H265, true, true)
        val audio = ExtractedTrack(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_E_AC3, true, true)
        val bitmap = ExtractedTrack(C.TRACK_TYPE_TEXT, MimeTypes.APPLICATION_PGS, false, false)
        assertTrue(manuallyExtractedTracksSafe(listOf(video, audio, bitmap), false, true, ignoreText = true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video, audio, bitmap.copy(selected = true)), false, true, ignoreText = true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video, audio.copy(supported = false), bitmap), false, true, ignoreText = true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video, bitmap), false, true, ignoreText = true))
        assertFalse(manuallyExtractedTracksSafe(listOf(video, audio, bitmap), true, true, ignoreText = true))
    }
}
