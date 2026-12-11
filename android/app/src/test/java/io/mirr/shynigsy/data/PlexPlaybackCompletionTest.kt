package io.mirr.shynigsy.data

import org.junit.Assert.*
import org.junit.Test

class PlexPlaybackCompletionTest {
    private val first = PlaybackSpec("Fixture", "https://fixture.test/first.mp4", itemId = 7,
        libraryId = 3, partId = 81, viewItemId = 7, durationMs = 60_000,
        plexTimelineOffsetMs = 0, plexTimelineDurationMs = 100_000, plexPartIndex = 0, plexPartCount = 2)
    private val last = first.copy(partId = 82, durationMs = 40_000,
        plexTimelineOffsetMs = 60_000, plexPartIndex = 1)

    @Test fun onlyTheFinalPhysicalPartCanCompleteThePlexItem() {
        assertFalse(canCompletePlexItem(first))
        assertTrue(canCompletePlexItem(last))
        assertFalse(canCompletePlexItem(last.copy(plexPartIndex = 2)))
        assertFalse(canCompletePlexItem(last.copy(plexPartCount = 0)))
    }

    @Test fun unknownInconsistentAndOverflowingTimelinesCannotClaimWholeItemCompletion() {
        for (invalid in listOf(last.copy(plexTimelineOffsetMs = null), last.copy(plexTimelineOffsetMs = -1),
            last.copy(plexTimelineDurationMs = 0), last.copy(durationMs = 0),
            last.copy(durationMs = 41_000), last.copy(plexTimelineOffsetMs = 100_000),
            last.copy(plexTimelineOffsetMs = Long.MAX_VALUE, plexTimelineDurationMs = Long.MAX_VALUE),
            last.copy(durationMs = Long.MAX_VALUE, plexTimelineDurationMs = Long.MAX_VALUE))) {
            assertFalse(invalid.toString(), canCompletePlexItem(invalid))
        }
    }

    @Test fun singleFilesAndSeparateMediaVersionsKeepTheExistingCompletionPolicy() {
        val single = PlaybackSpec("Fixture", "https://fixture.test/one.mp4", itemId = 7, libraryId = 3, partId = 81)
        assertTrue(canCompletePlexItem(single))
        assertTrue(canCompletePlexItem(single.copy(partId = 82, durationMs = 20_000)))
        assertFalse(canCompletePlexItem(single.copy(plexPartIndex = 1)))
    }

    @Test fun partIdentitySeparatesThresholdsButEngineAndSessionRenewalsRetainThem() {
        assertNotEquals(plexPlaybackCompletionKey(first), plexPlaybackCompletionKey(last))
        assertEquals(plexPlaybackCompletionKey(last), plexPlaybackCompletionKey(last.copy(
            sessionId = "renewed", conversionHeight = 720, resumeMs = 32_000)))
    }
}
