package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SubtitleTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredSubtitleSelectionTest {
    private val korean = SubtitleTrack(1, "한국어", "https://test.invalid/1", language = "ko", source = "external")
    private val english = SubtitleTrack(2, "English", "https://test.invalid/2", language = "en", source = "external")
    private val spec = PlaybackSpec("test", "https://test.invalid/video", itemId = 1, libraryId = 2, partId = 3,
        subtitles = listOf(english, korean))

    private fun choose(savedId: Int? = null, previous: SubtitleTrack? = null, enabled: Boolean = true,
        manual: Boolean = false, nativePending: Boolean = false, unchanged: Boolean = true) =
        deferredSubtitleSelection(spec, savedId, previous, enabled, manual, nativePending, unchanged)

    @Test fun defaultAndPreviousPreferenceSurviveDelayedList() {
        assertEquals(korean, choose())
        assertEquals(english, choose(previous = english.copy(id = 99)))
    }

    @Test fun manualSelectionAndDisableAreNotOverridden() {
        assertNull(choose(enabled = false))
        assertNull(choose(manual = true))
        assertNull(choose(nativePending = true))
        assertNull(choose(savedId = 1, unchanged = false))
    }

    @Test fun restoredServerSelectionWinsOverDefaultButMissingIdDoesNotGuess() {
        assertEquals(english, choose(savedId = 2, manual = true))
        assertNull(choose(savedId = 999, manual = true))
    }

    @Test fun explicitChoiceCanRestoreAfterRefreshButDoesNotBecomeAutomaticSelection() {
        assertEquals(english, choose(previous = english.copy(id = 99), manual = true))
        assertNull(choose(previous = english.copy(language = "fr", label = "French"), manual = true))
        assertNull(choose(previous = english, manual = true, enabled = false))
        assertNull(choose(previous = english, manual = true, nativePending = true))
        assertNull(choose(previous = english, manual = true, unchanged = false))
    }

    @Test fun prefetchedSelectionRetainsServerChoiceAndUserDisable() {
        val prefetched = spec.copy(subtitlesPending = false, selectedSubtitleId = english.id)
        assertEquals(english, deferredSubtitleSelection(prefetched, null, null, true, false, false, true))
        assertNull(deferredSubtitleSelection(prefetched, null, null, false, false, false, true))
        assertEquals(korean, deferredSubtitleSelection(prefetched, korean.id, null, true, true, false, true))
        assertNull(deferredSubtitleSelection(prefetched, null, null, true, true, false, true))
    }

    @Test fun prefetchedEmbeddedTextDoesNotOverrideExternalSelectionOrDisabledState() {
        val embedded = SubtitleTrack(3, "내장 한국어", "https://test.invalid/3", language = "ko",
            source = "embedded", format = "subrip", streamIndex = 4)
        val preloaded = spec.copy(subtitles = listOf(embedded, english), subtitlesPending = false,
            selectedSubtitleId = embedded.id)
        assertEquals(embedded, deferredSubtitleSelection(preloaded, null, null, true, false, false, true))
        assertEquals(english, deferredSubtitleSelection(preloaded, english.id, null, true, true, false, true))
        assertNull(deferredSubtitleSelection(preloaded, null, null, false, true, false, true))
    }

    @Test fun oldResultsCannotCrossPlaybackOrAuthorizationChanges() {
        val pending = spec.copy(subtitlesPending = true, sessionId = "session", progressToken = "grant")
        assertTrue(sameDeferredSubtitleSource(pending, pending))
        for (changed in listOf(pending.copy(itemId = 10), pending.copy(partId = 10),
            pending.copy(libraryId = 10), pending.copy(viewItemId = 10),
            pending.copy(sessionId = "new-session"), pending.copy(progressToken = "new-grant"),
            pending.copy(url = "https://test.invalid/new"), pending.copy(subtitlesPending = false))) {
            assertFalse(sameDeferredSubtitleSource(pending, changed))
        }
    }

    @Test fun convertedEmbeddedTrackKeepsItsIdButUsesFreshExternalUrl() {
        val original = korean.copy(source = "embedded", streamIndex = 4, url = "https://test.invalid/old")
        val converted = spec.copy(conversionHeight = 480, subtitles = listOf(korean.copy(id = 8), korean))
        assertEquals(korean, convertedSubtitleSelection(converted, original, null, samePart = true, manual = true))
        assertEquals(korean, deferredSubtitleSelection(converted, null, original, true, true, false, true, samePart = true))
        assertEquals(8, convertedSubtitleSelection(converted, original, null, samePart = false, manual = true)?.id)
    }

    @Test fun convertedManualNativeSelectionSurvivesDelayedServerListUnlessUserChangesIt() {
        val converted = spec.copy(conversionHeight = 480, hlsMode = "video", hlsSessionId = "a".repeat(32),
            streamStartPositionMs = 42_000, selectedSubtitleId = korean.id)
        val native = PlaybackTrackPreference("eng", "English")
        assertEquals(english, convertedSubtitleSelection(converted, null, native, true, true))
        assertEquals(english, deferredSubtitleSelection(converted, null, null, true, true, false, true, native))
        assertNull(deferredSubtitleSelection(converted, null, null, false, true, false, true, native))
        assertNull(deferredSubtitleSelection(converted, null, null, true, true, false, false, native))
        assertNull(convertedSubtitleSelection(converted, null, PlaybackTrackPreference("fr", null), true, true))
        assertEquals(korean, convertedSubtitleSelection(converted, null, null, true, false))
    }

    @Test fun originalClockReceivesOffsetOnceAndDelayedFirstCueStaysHidden() {
        assertEquals(42_500L, subtitleSourceTimeMs(42_000, 500))
        assertEquals(41_500L, subtitleSourceTimeMs(42_000, -500))
        assertNull(subtitleSourceTimeMs(300, -500))
        assertEquals(0L, subtitleSourceTimeMs(500, -500))
    }
}
