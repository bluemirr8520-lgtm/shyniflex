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

    @Test fun koreanSubripMatchesByAccessibilityRoleWhenMatroskaOnlyHasATitle() {
        val standard = track().copy(language = "ko", label = "한국어 (SRT)", sdh = false)
        val sdh = standard.copy(id = 43, label = "한국어 (청각장애인용, SRT)", sdh = true)
        val options = listOf(option("Korean (SDH)", default = true).copy(language = "kor"),
            option("Korean").copy(language = "kor"))
        assertEquals(1, explicitEmbeddedSubtitleIndex(standard, options))
        assertEquals(0, explicitEmbeddedSubtitleIndex(sdh, options))
        assertEquals(0, explicitEmbeddedSubtitleIndex(sdh.copy(sdh = null), options))
        assertNull(explicitEmbeddedSubtitleIndex(standard, options + options.last()))
        assertNull(explicitEmbeddedSubtitleIndex(sdh, listOf(options.last())))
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
