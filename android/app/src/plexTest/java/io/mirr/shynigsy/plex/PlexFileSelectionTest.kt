package io.mirr.shynigsy.plex

import io.mirr.shynigsy.data.MediaVersion
import org.junit.Assert.*
import org.junit.Test

class PlexFileSelectionTest {
    private val files = listOf(MediaVersion(11, "Film - CD1.mkv", "1080p"),
        MediaVersion(12, "Film - CD2.mkv", "1080p"))

    @Test fun anExplicitSecondFileSurvivesReloadAndServerReordering() {
        assertEquals(12, preservedPlexPartSelection(files, 12, 11))
        assertEquals(12, preservedPlexPartSelection(files.reversed(), 12, 11))
    }

    @Test fun anUnselectedDetailStartsWithTheFileContainingTheResumePosition() {
        assertEquals(12, preservedPlexPartSelection(files, null, 12))
    }

    @Test fun aRemovedFileFallsBackToTheCurrentResumeFile() {
        assertEquals(12, preservedPlexPartSelection(files, 999, 12))
    }

    @Test fun missingResumeMetadataUsesTheFirstAvailablePhysicalFile() {
        assertEquals(11, preservedPlexPartSelection(files, null, null))
        assertEquals(11, preservedPlexPartSelection(files, 999, 998))
    }

    @Test fun invalidOrEmptyPartListsNeverProduceAnUnplayableSelection() {
        assertNull(preservedPlexPartSelection(emptyList(), 11, 12))
        assertEquals(11, preservedPlexPartSelection(listOf(MediaVersion(-1, "invalid")) + files, -1, 0))
    }
}
