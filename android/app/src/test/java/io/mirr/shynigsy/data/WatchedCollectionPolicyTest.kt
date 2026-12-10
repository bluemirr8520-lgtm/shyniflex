package io.mirr.shynigsy.data

import org.junit.Assert.*
import org.junit.Test

class WatchedCollectionPolicyTest {
    private val base = "GDRIVE/VIDEO/AV/자막B"

    @Test fun registeredVideoLibrariesDoNotNeedANameAllowlist() {
        for (library in listOf("Movies", "VOD 드라마", "AV-자막B", "새 라이브러리", "개인 🎬")) {
            for (type in listOf("movie", "episode", "clip", "video")) {
                assertTrue(managesWatchedCollections(library, type))
                assertEquals("KILL", watchedCollectionTag(library, type, "/media/film.mkv"))
                assertEquals("123", watchedCollectionTag(library, type, "/$base/NO_META/film.mkv"))
            }
        }
    }

    @Test fun missingSectionsAndNonVideoTypesAreNotEligible() {
        for (library in listOf(null, "", " ", "\t"))
            assertNull(watchedCollectionTag(library, "movie", "/$base/NO_META/film.mkv"))
        for (type in listOf("track", "album", "show", "season", "photo", "collection", "", "Movie")) {
            assertFalse(managesWatchedCollections("Movies", type))
            assertNull(watchedCollectionTag("Movies", type, "/movie.mkv"))
        }
    }

    @Test fun specialRulesAreIndependentOfTheMountPrefix() {
        for (prefix in listOf("/", "/mnt/GDS2/", "/mnt/gds9/", "/data/storage/", "/volume1/")) {
            for (tail in listOf("NO_META", "Uncensored/NO_META", "Western/NO_META", "기타",
                "new/deep/folder/NO_META/season", "기타/season")) {
                assertEquals(prefix + tail, "123", watchedCollectionTag("Movies", "movie", "$prefix$base/$tail/a.mkv"))
            }
        }
    }

    @Test fun otherFolderRuleAppliesOnlyDirectlyUnderTheCommonBase() {
        assertEquals("123", watchedCollectionTag("Movies", "movie", "/$base/기타/season/a.mkv"))
        assertEquals("KILL", watchedCollectionTag("Movies", "movie", "/$base/nested/기타/a.mkv"))
        assertEquals("KILL", watchedCollectionTag("Movies", "movie", "/$base/기타2/a.mkv"))
    }

    @Test fun noMetaAndTheCommonBaseMustBeWholeDirectoryComponents() {
        for (path in listOf(
            "/NO_META/$base/normal/a.mkv",
            "/GDRIVE2/VIDEO/AV/자막B/NO_META/a.mkv",
            "/GDRIVE/VIDEO2/AV/자막B/NO_META/a.mkv",
            "/GDRIVE/VIDEO/AV2/자막B/NO_META/a.mkv",
            "/GDRIVE/VIDEO/AV/자막B2/NO_META/a.mkv",
            "/$base/NO_META2/a.mkv",
            "/$base/MY_NO_META/a.mkv",
            "/$base/NO_META.mkv",
            "/$base/기타.mkv",
            "/$base/regular/a.mkv",
        )) assertEquals(path, "KILL", watchedCollectionTag("Movies", "movie", path))
    }

    @Test fun posixMatchingIsCaseSensitiveButWindowsIsNot() {
        assertEquals("KILL", watchedCollectionTag("Movies", "movie", "/gdrive/VIDEO/AV/자막B/NO_META/a.mkv"))
        assertEquals("KILL", watchedCollectionTag("Movies", "movie", "/$base/no_meta/a.mkv"))
        for (path in listOf(
            "D:/mount/gdrive/video/av/자막b/no_meta/a.mkv",
            """Z:\Media\GDrive\Video\AV\자막B\Western\No_Meta\a.mkv""",
            """\\NAS\Media\gdrive\video\av\자막b\no_meta\a.mkv""",
            "//NAS/Media/GDRIVE/VIDEO/AV/자막B/기타/a.mkv",
        )) assertEquals(path, "123", watchedCollectionTag("Movies", "movie", path))
    }

    @Test fun uncHostAndShareAreNotPhysicalDirectoriesInTheShare() {
        assertEquals("KILL", watchedCollectionTag("Movies", "movie", "//GDRIVE/VIDEO/AV/자막B/NO_META/a.mkv"))
        assertEquals("123", watchedCollectionTag("Movies", "movie", "//NAS/Media/$base/NO_META/a.mkv"))
        assertEquals("KILL", watchedCollectionTag("Movies", "movie", """\\NAS\Media\NO_META\a.mkv"""))
    }

    @Test fun percentEncodingAndPosixBackslashesAreNotDecodedAsFolders() {
        assertEquals("KILL", watchedCollectionTag("Movies", "movie", "/$base/Uncensored%2FNO_META/a.mkv"))
        assertEquals("KILL", watchedCollectionTag("Movies", "movie", "/GDRIVE%2FVIDEO/AV/자막B/NO_META/a.mkv"))
        assertEquals("KILL", watchedCollectionTag("Movies", "movie", """/GDRIVE\VIDEO/AV/자막B/NO_META/a.mkv"""))
    }

    @Test fun dotComponentsNormalizeButParentTraversalNeverDoes() {
        assertEquals("123", watchedCollectionTag("Movies", "movie", "/$base/./NO_META/./a.mkv"))
        for (path in listOf("/$base/NO_META/../a.mkv", "/$base/A/../NO_META/a.mkv", "/../a.mkv",
            """D:\GDRIVE\VIDEO\AV\자막B\NO_META\..\a.mkv""",
            """/media/folder\..\file.mkv""")) {
            assertNull(path, watchedCollectionTag("Movies", "movie", path))
        }
    }

    @Test fun missingRelativeUrlAndDirectoryPathsAreRejected() {
        for (path in listOf(null, "", " ", "movie.mkv", "folder/a.mkv", "../a.mkv", "C:a.mkv",
            "https://server/media/a.mkv", "file:///media/a.mkv", "smb://NAS/share/a.mkv",
            "/$base/NO_META/", "/folder/.", "/folder/..", "//NAS/share")) {
            assertNull(path, watchedCollectionTag("Movies", "movie", path))
        }
    }

    @Test fun plexApiEndpointsAreNotProofOfAPhysicalFile() {
        for (path in listOf("/library/parts/42/movie.mkv", "/library/metadata/42",
            "/library/metadata/42/children", "/library/streams/1", "/video/:/transcode/universal/start.m3u8")) {
            assertNull(path, watchedCollectionTag("Movies", "movie", path))
        }
        assertEquals("KILL", watchedCollectionTag("Movies", "movie", "/library/parts2/movie.mkv"))
    }

    @Test fun ambiguousAbsoluteAndWindowsDevicePathsAreRejected() {
        for (path in listOf(" /media/a.mkv", "/media/a.mkv ", "///server/share/a.mkv",
            "/media//a.mkv", """\\?\C:\media\a.mkv""", """\\.\C:\media\a.mkv""",
            "C:/media/a.mkv:stream", "C:/media./a.mkv", "C:/media /a.mkv", "C:/NUL/a.mkv",
            "C:/media/COM1.mkv", "C:/media/a?.mkv", "/media/a.mkv?download=1", "/media/a.mkv#fragment")) {
            assertNull(path, watchedCollectionTag("Movies", "movie", path))
        }
    }

    @Test fun controlCharactersAndInvalidUnicodeNeverSelectATag() {
        for (char in listOf('\u0000', '\n', '\r', '\t', '\u007F', '\u0085', '\u009F', '\uD83D')) {
            assertNull(watchedCollectionTag("Movies", "movie", "/$base/NO_META/" + char + "a.mkv"))
        }
    }

    @Test fun rootFilesAndUnrelatedFoldersRemainOrdinary() {
        for (path in listOf("/film.mkv", "/media/film.mkv", "D:/film.mkv", """C:\Videos\film.mkv""",
            "//NAS/Media/film.mkv")) assertEquals("KILL", watchedCollectionTag("Movies", "movie", path))
    }

    @Test fun manualCompletionNeedsAgreementAcrossEveryVersion() {
        val ordinary = listOf("/one/a.mkv", "/two/b.mkv")
        val special = listOf("/mnt/$base/new/NO_META/a.mkv", "/other/$base/기타/b.mkv")
        assertEquals("KILL", manualWatchedCollectionTag("Movies", "movie", ordinary))
        assertEquals("123", manualWatchedCollectionTag("Movies", "movie", special))
        assertNull(manualWatchedCollectionTag("Movies", "movie", ordinary + special))
        assertNull(manualWatchedCollectionTag("Movies", "movie", emptyList()))
    }

    @Test fun manualCompletionCannotDiscardAnUnknownOrUnsafeVersion() {
        for (invalid in listOf("", "relative.mkv", "https://server/a.mkv", "/a/../movie.mkv", "/library/parts/1/a")) {
            assertNull(manualWatchedCollectionTag("Movies", "movie", listOf("/safe/movie.mkv", invalid)))
        }
    }

    @Test fun customNamesApplyToAutomaticAndManualCompletionIdentically() {
        val settings = WatchedCollectionSettings(" 본 영상 ", " 따로 보관 ")
        for ((path, tag) in listOf("/movie.mkv" to "본 영상", "/$base/new/NO_META/a.mkv" to "따로 보관")) {
            for (type in listOf("movie", "episode", "clip", "video")) {
                assertEquals(tag, watchedCollectionTag("Movies", type, path, settings))
                assertEquals(tag, manualWatchedCollectionTag("Movies", type, listOf(path), settings))
            }
        }
    }
}

