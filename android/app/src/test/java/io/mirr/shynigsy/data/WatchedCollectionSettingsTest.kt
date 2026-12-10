package io.mirr.shynigsy.data

import org.junit.Assert.*
import org.junit.Test

class WatchedCollectionSettingsTest {
    @Test fun missingPreferencesRetainTheEstablishedNames() {
        assertEquals(WatchedCollectionSettings("KILL", "123"), readWatchedCollectionSettings { null })
    }

    @Test fun storedNamesAreTrimmedWithoutLosingUnicodeOrPunctuation() {
        val stored = mapOf(DefaultCollectionNameKey to "  본 영상 🎬  ", SpecialCollectionNameKey to " 보관, A+B & C ")
        assertEquals(WatchedCollectionSettings("본 영상 🎬", "보관, A+B & C"),
            readWatchedCollectionSettings { stored[it] })
    }

    @Test fun invalidStoredNamesFallBackIndependently() {
        val stored = mapOf(DefaultCollectionNameKey to "\tinvalid", SpecialCollectionNameKey to "내 보관함")
        assertEquals(WatchedCollectionSettings("KILL", "내 보관함"), readWatchedCollectionSettings { stored[it] })
        assertEquals(WatchedCollectionSettings("KILL", "123"), readWatchedCollectionSettings { " \n " })
    }

    @Test fun maximumLengthCountsUnicodeCodePointsInsteadOfUtf16Units() {
        assertEquals("🎬".repeat(100), normalizeCollectionName("🎬".repeat(100)))
        assertEquals("a".repeat(100), normalizeCollectionName(" a".trim() + "a".repeat(99)))
        assertNull(normalizeCollectionName("🎬".repeat(101)))
        assertNull(normalizeCollectionName("가".repeat(101)))
    }

    @Test fun emptyControlAndMalformedUnicodeNamesAreRejected() {
        for (invalid in listOf("", "  ", "\u2003", "\nname", "name\t", "a\u0000b", "a\u007Fb",
            "a\u0085b", "\uD83D", "\uDC00", "a".repeat(101))) {
            assertNull(invalid, normalizeCollectionName(invalid))
            assertNull(WatchedCollectionSettings(invalid, "special").normalizedOrNull())
            assertNull(WatchedCollectionSettings("normal", invalid).normalizedOrNull())
        }
    }

    @Test fun invalidSettingsNeverProduceAReplacementTag() {
        val invalid = WatchedCollectionSettings("valid", "\ninvalid")
        assertNull(watchedCollectionTag("Movies", "movie", "/video/movie.mkv", invalid))
        assertNull(manualWatchedCollectionTag("Movies", "movie", listOf("/video/movie.mkv"), invalid))
    }

    @Test fun sameNamesAreAllowedWhileMissingEvidenceStillFails() {
        val settings = WatchedCollectionSettings(" 완료 ", "완료")
        val special = "/GDRIVE/VIDEO/AV/자막B/NO_META/a.mkv"
        assertEquals("완료", manualWatchedCollectionTag("Movies", "movie", listOf("/movie.mkv", special), settings))
        assertNull(manualWatchedCollectionTag("Movies", "movie", listOf("", special), settings))
    }
}

