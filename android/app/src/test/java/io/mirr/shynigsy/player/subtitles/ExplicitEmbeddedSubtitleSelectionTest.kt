package io.mirr.shynigsy.player.subtitles

import io.mirr.shynigsy.data.SubtitleTrack
import org.junit.Assert.*
import org.junit.Test

class ExplicitEmbeddedSubtitleSelectionTest {
    private fun track(format: String = "srt", title: String? = null) = SubtitleTrack(
        id = 42, label = "English", url = "https://fixture.invalid/subtitle/42", source = "embedded",
        language = "eng", format = format, title = title)
    private fun option(label: String? = null, default: Boolean = false) =
        EmbeddedSubtitleOption(true, "en", label, "application/x-subrip", isDefault = default)

    @Test fun sameLanguageDoesNotGuessDefaultInsteadOfTheChosenServerTrack() {
        assertNull(explicitEmbeddedSubtitleIndex(track(), listOf(option(default = true), option())))
    }

    @Test fun uniqueLabelSelectsTheCorrectTrackWithoutRelyingOnContainerOrder() {
        assertEquals(1, explicitEmbeddedSubtitleIndex(track(title = "Director commentary"),
            listOf(option("Dialogue", true), option("Director commentary"))))
    }

    @Test fun codecMismatchOrUnavailableTracksDoNotChangeTheChosenCaption() {
        assertNull(explicitEmbeddedSubtitleIndex(track("webvtt"), listOf(option())))
        assertNull(explicitEmbeddedSubtitleIndex(track(), listOf(option().copy(supported = false))))
        assertEquals(0, explicitEmbeddedSubtitleIndex(track(), listOf(option())))
    }
}
