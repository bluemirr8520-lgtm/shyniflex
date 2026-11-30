package io.mirr.shynigsy.data

import org.junit.Assert.*
import org.junit.Test

class MultipartResumePolicyTest {
    private val item = MediaItem(id = 3, libraryId = 1, title = "Example", type = "movie", viewItemId = 2)
    private val revision = "a".repeat(64)
    private val record = MultipartResume(partId = 20, positionMs = 5_000, durationMs = 10_000,
        savedAtMs = 123, serverRevision = revision, ownerSessionId = "test-session")
    private val parts = VerifiedMovieParts(listOf(10, 20))

    @Test fun explicitRestartAndFileChoiceAlwaysWin() {
        assertTrue(mayRestoreMultipartResume(item, false, false, true))
        assertFalse(mayRestoreMultipartResume(item, true, false, true))
        assertFalse(mayRestoreMultipartResume(item, false, true, true))
        assertFalse(mayRestoreMultipartResume(item.copy(navigationPartId = 10), false, false, true))
        assertFalse(mayRestoreMultipartResume(item.copy(watched = true), false, false, true))
        assertFalse(mayRestoreMultipartResume(item.copy(type = "episode"), false, false, true))
        assertFalse(mayRestoreMultipartResume(item.copy(isSpoiler = true), false, false, false))
    }

    @Test fun acceptsOnlyFreshlyVerifiedPartAndUnchangedServerRevision() {
        assertEquals(5_000L, verifiedMultipartResumePosition(record, parts, 20, 10_000, revision))
        assertNull(verifiedMultipartResumePosition(record, null, 20, 10_000, revision))
        assertEquals(5_000L, verifiedMultipartResumePosition(record, VerifiedMovieParts(listOf(20)), 20, 10_000, revision))
        assertNull(verifiedMultipartResumePosition(record, VerifiedMovieParts(emptyList()), 20, 10_000, revision))
        assertNull(verifiedMultipartResumePosition(record, parts, 10, 10_000, revision))
        assertNull(verifiedMultipartResumePosition(record, VerifiedMovieParts(listOf(10, 30)), 20, 10_000, revision))
        assertNull(verifiedMultipartResumePosition(record, parts, 20, 10_000, null))
        assertNull(verifiedMultipartResumePosition(record, parts, 20, 10_000, "b".repeat(64)))
        assertNull(verifiedMultipartResumePosition(record, parts, 20, 4_000, revision))
        assertNull(verifiedMultipartResumePosition(record, parts, 20, 0, revision))
        assertEquals(0L, verifiedMultipartResumePosition(record.copy(positionMs = 0), parts, 20, 0, revision))
    }

    @Test fun failedHandoffAtEndRetriesTheLastSecond() {
        assertEquals(9_000L, verifiedMultipartResumePosition(record.copy(positionMs = 10_000), parts, 20, 10_000, revision))
    }
}
