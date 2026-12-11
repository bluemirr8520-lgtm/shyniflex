package io.mirr.shynigsy

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExoEmbeddedSubtitlePlaybackTest : EmbeddedSubtitlePlaybackFixture() {
    @Test fun subripReselectionKeepsExoAfterExternalAndOff() = verify("subrip", "Embedded SubRip cue")
    @Test fun exoBitmapCaptionUsesItsOwnSubtitleViewWithoutChangingEngine() =
        verify("subrip", "Embedded SubRip cue", bitmapCues = true)
    @Test fun subripPausedSeekStaysInExoAtTheTarget() = verify("subrip", "Embedded SubRip cue", seekOnly = true)
    @Test fun subripPlayingSeekStaysInExoAtTheTarget() = verify("subrip", "Embedded SubRip cue", seekOnly = true, seekWhilePlaying = true)
    @Test fun subripRemoteSeekNearEofRetainsPausedTarget() = verify("subrip", "Embedded SubRip cue", seekOnly = true, seekNearEnd = true)
    @Test fun subripResumeStaysInExoAndRetainsTheCueAfterSeeking() =
        verify("subrip", "Embedded SubRip cue", resumeMs = 600, seekOnly = true)
    @Test fun preloadedSubripResumesInExoWithoutServerVtt() =
        verify("subrip", "Embedded SubRip cue", resumeMs = 600, seekOnly = true, preloaded = true)
    @Test fun manualSwitchKeepsPlayingSubripWithoutServerVtt() =
        verify("subrip", "Embedded SubRip cue", resumeMs = 600, switchFromMpv = true)
    @Test fun manualSwitchKeepsSecondNativeSubripWhenServerListsNoSubtitles() =
        verify("subrip", "Second same-language caption", resumeMs = 600, switchFromMpv = true, unlisted = true)
    @Test fun unsupportedWebmWebvttReportsCaptionFailureAndKeepsExo() = verify("webvtt", "Embedded WebVTT cue")
    @Test fun mismatchedServerSubtitleMetadataKeepsExoAndReportsTheCaption() = verify("subrip", "Embedded SubRip cue", reportedFormat = "webvtt")
    @Test fun manualInitialUnlistedSubripResumesAndSeeksInExoWithoutServerVtt() =
        verify("subrip", "Embedded SubRip cue", resumeMs = 600, seekOnly = true, unsafeInventory = "missing")
    @Test fun manualInitialMultipleSubripDoesNotSwitchEnginesWhenServerChoiceIsAmbiguous() =
        verify("subrip", "Second same-language caption", resumeMs = 600, unsafeInventory = "multiple")
}
