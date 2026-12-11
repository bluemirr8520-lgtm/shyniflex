package io.mirr.shynigsy.player.mpv

import org.junit.Assert.*
import org.junit.Test

class MpvTrackSnapshotTest {
    @Test fun liveHandoffCountsTheMovieWithoutCountingItsUnselectedCover() {
        val movie = """{"id":1,"type":"video","codec":"hevc","selected":true}"""
        val cover = """{"id":2,"type":"video","albumart":true,"selected":false}"""
        fun evidence(rows: String) = MpvTrackSnapshot.manualExoEvidence(
            rows, emptyList(), null, null, ignoreText = true, allowUnselectedAlbumArt = true)
        assertEquals(MpvManualExoEvidence(false), evidence("[$movie,$cover]"))
        assertNull(evidence("[$cover]"))
        assertNull(evidence("[$movie,${cover.replace("albumart", "image")}]"))
        assertNull(evidence("[$movie,${cover.replace("false", "true")}]"))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$movie,$cover]", emptyList(), null, null, ignoreText = true))
    }

    @Test fun manualEvidenceMayIgnoreOnlyUnneededTextAndStillChecksAudio() {
        val video = """{"id":1,"type":"video","codec":"h264","selected":true}"""
        val audio = """{"id":2,"type":"audio","codec":"aac","ff-index":1,"selected":true}"""
        val pgs = """{"id":3,"type":"sub","codec":"hdmv_pgs_subtitle","ff-index":4}"""
        val ass = """{"id":4,"type":"sub","codec":"ass","ff-index":5}"""
        val rows = "[$video,$audio,$pgs,$ass]"
        assertNull(MpvTrackSnapshot.manualExoEvidence(rows, emptyList(), 1, 0))
        assertEquals(MpvManualExoEvidence(true), MpvTrackSnapshot.manualExoEvidence(rows, emptyList(), 1, 0, ignoreText = true))
        assertNull(MpvTrackSnapshot.manualExoEvidence(rows, listOf(4), 1, 0, ignoreText = true))
        assertNull(MpvTrackSnapshot.manualExoEvidence(rows, emptyList(), 2, 0, ignoreText = true))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$audio,$pgs]", emptyList(), 1, 0, ignoreText = true))
    }
    @Test fun onlyFiniteSeekableHeaderIndexedContainersCanHandoffBeforeDecoding() {
        for (format in listOf("mov,mp4,m4a,3gp,3g2,mj2", "mp4", "Matroska,WebM", "mkv"))
            assertTrue(MpvTrackSnapshot.fixedHeadersReady(format, true, 120.0))
        for (format in listOf(null, "", "mpegts", "hls", "lavf", "mov,hls", "matroska,unknown", ",mp4"))
            assertFalse(MpvTrackSnapshot.fixedHeadersReady(format, true, 120.0))
        for (duration in listOf(null, -1.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY))
            assertFalse(MpvTrackSnapshot.fixedHeadersReady("mp4", true, duration))
        assertFalse(MpvTrackSnapshot.fixedHeadersReady("mp4", false, 120.0))
    }

    @Test fun manualExoProbeChecksHiddenSubtitlesAndSourceAudio() {
        val video = """{"id":1,"type":"video","codec":"hevc","selected":true}"""
        val audio = """{"id":2,"type":"audio","codec":"eac3","ff-index":1,"selected":true}"""
        val subtitle = """{"id":3,"type":"sub","codec":"mov_text","ff-index":4}"""
        assertEquals(MpvManualExoEvidence(true), MpvTrackSnapshot.manualExoEvidence("[$video,$audio]", emptyList(), 1, 0))
        assertEquals(MpvManualExoEvidence(false), MpvTrackSnapshot.manualExoEvidence("[$video]", emptyList(), null, null))
        assertEquals(MpvManualExoEvidence(true, "mov_text"), MpvTrackSnapshot.manualExoEvidence("[$video,$audio,$subtitle]", listOf(4), 1, 0))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$video,$audio,$subtitle]", emptyList(), null, null))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$video,$audio,$subtitle]", listOf(5), null, null))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$video,$audio,${subtitle.replace("mov_text", "ass")} ]", listOf(4), null, null))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$video,$audio,$audio]", emptyList(), 1, 0))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$video,$audio]", emptyList(), 2, 0))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$video,$audio]", emptyList(), 1, 1))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$audio]", emptyList(), null, null))
        assertNull(MpvTrackSnapshot.manualExoEvidence(null, emptyList(), null, null))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$video,$audio,{\"id\":7,\"type\":\"unknown\"}]", emptyList(), 1, 0))
    }

    @Test fun nativeEvidenceKeepsTextCodecAsWellAsIndex() {
        val video = """{"id":1,"type":"video","codec":"h264","selected":true}"""
        val audio = """{"id":2,"type":"audio","codec":"aac","selected":true}"""
        for ((nativeCodec, expected) in listOf("subrip" to "srt", "webvtt" to "vtt", "tx3g" to "mov_text")) {
            val subtitle = """{"id":3,"type":"sub","codec":"$nativeCodec","ff-index":4}"""
            val probe = MpvTrackSnapshot.exoEvidence("[$video,$audio,$subtitle]")!!
            assertEquals(4, probe.subtitleStreamIndex)
            assertEquals(expected, probe.subtitleCodec)
            assertEquals(expected, MpvTrackSnapshot.manualExoEvidence("[$video,$audio,$subtitle]", listOf(4), null, null)?.subtitleCodec)
            assertNull(MpvTrackSnapshot.manualExoEvidence("[$video,$audio,$subtitle]", listOf(5), null, null))
        }
        val unsupported = """{"id":3,"type":"sub","codec":"webvtt-webm","ff-index":4}"""
        assertNull(MpvTrackSnapshot.exoEvidence("[$video,$audio,$unsupported]"))
        assertNull(MpvTrackSnapshot.manualExoEvidence("[$video,$audio,$unsupported]", listOf(4), null, null))
    }

    @Test fun exoProbeRequiresExactlyTwoKnownNativeTracksAndNeverDropsSubtitles() {
        val video = """{"id":1,"type":"video","codec":"h264","selected":true}"""
        val audio = """{"id":2,"type":"audio","codec":"aac","selected":true}"""
        val subtitle = """{"id":3,"type":"sub","codec":"ass"}"""
        assertNotNull(MpvTrackSnapshot.exoEvidence("[$video,$audio]"))
        assertNull(MpvTrackSnapshot.exoEvidence("[$video,$audio,$subtitle]"))
        assertNull(MpvTrackSnapshot.exoEvidence("[$video,$audio,{\"unknown\":true}]"))
        assertNull(MpvTrackSnapshot.exoEvidence("[$video,{\"id\":2,\"type\":\"sub\"}]"))
        assertNull(MpvTrackSnapshot.exoEvidence(null))
    }

    @Test fun probeAcceptsOnlyOneIndexedInternalMovTextTrack() {
        val video = """{"id":1,"type":"video","codec":"h264","selected":true}"""
        val audio = """{"id":2,"type":"audio","codec":"aac","selected":true}"""
        val subtitle = """{"id":3,"type":"sub","codec":"mov_text","ff-index":4,"selected":false}"""
        assertEquals(4, MpvTrackSnapshot.exoEvidence("[$video,$audio,$subtitle]")?.subtitleStreamIndex)
        assertNull(MpvTrackSnapshot.exoEvidence("[$video,$audio,${subtitle.replace("mov_text", "ass")}]") )
        assertNull(MpvTrackSnapshot.exoEvidence("[$video,$audio,${subtitle.replace("\"ff-index\":4", "\"ff-index\":4.5")}]") )
        assertNull(MpvTrackSnapshot.exoEvidence("[$video,$audio,${subtitle.replace("\"selected\":false", "\"external\":true")}]") )
        assertNull(MpvTrackSnapshot.exoEvidence("[$video,$audio,$subtitle,$subtitle]"))
    }

    @Test fun snapshotKeepsNativeIdsGlobalStreamIndicesAndIndependentSelectionFlags() {
        val tracks = MpvTrackSnapshot.parse("""[
            {"id":3,"type":"audio","codec":"eac3","lang":"ko","title":"Surround",
             "selected":true,"default":false,"ff-index":8,"audio-channels":6,"demux-samplerate":48000},
            {"id":7,"type":"sub","codec":"hdmv_pgs_subtitle","lang":"ko",
             "selected":false,"default":true,"forced":true,"hearing-impaired":true,"ff-index":12}
        ]""")!!
        assertEquals(3, tracks[0].id)
        assertEquals(8, tracks[0].streamIndex)
        assertEquals(6, tracks[0].audioChannels)
        assertEquals(48_000, tracks[0].sampleRate)
        assertTrue(tracks[0].selected)
        assertFalse(tracks[0].default)
        assertFalse(tracks[1].selected)
        assertTrue(tracks[1].default && tracks[1].forced && tracks[1].hearingImpaired)
        assertEquals("hdmv_pgs_subtitle", tracks[1].codec)
    }

    @Test fun sameLanguageSubtitlesRemainSeparateAndVideoDimensionsArePreserved() {
        val tracks = MpvTrackSnapshot.parse("""[
            {"id":1,"type":"video","codec":"hevc","demux-w":3840,"demux-h":2160},
            {"id":2,"type":"sub","codec":"ass","lang":"ko","ff-index":4},
            {"id":3,"type":"sub","codec":"subrip","lang":"ko","ff-index":5}
        ]""")!!
        assertEquals(3, tracks.size)
        assertEquals(3840, tracks[0].width)
        assertEquals(2160, tracks[0].height)
        assertEquals(listOf(2, 3), tracks.filter { it.type == "sub" }.map { it.id })
        assertEquals(listOf(4, 5), tracks.filter { it.type == "sub" }.map { it.streamIndex })
    }

    @Test fun audioContainerTrackNumbersAreIndependentOfOrderAndExcludeExternalTracks() {
        val tracks = MpvTrackSnapshot.parse("""[
            {"id":1,"type":"audio","src-id":8,"ff-index":2,"lang":"ko"},
            {"id":2,"type":"audio","src-id":3,"ff-index":4,"lang":"ko"},
            {"id":3,"type":"audio","src-id":8,"external":true}
        ]""")!!
        assertEquals(listOf(8, 3, null), tracks.map { it.containerTrackNumber })
    }

    @Test fun emptySnapshotIsValidButMalformedSnapshotsCannotReplaceKnownTracks() {
        assertEquals(emptyList<MpvNativeTrack>(), MpvTrackSnapshot.parse("[]"))
        assertNull(MpvTrackSnapshot.parse("{"))
        assertNull(MpvTrackSnapshot.parse("""{"error":"unavailable"}"""))
        assertNull(MpvTrackSnapshot.parse(" ".repeat(1_048_577)))
    }

    @Test fun invalidRowsAndNumericOverflowDoNotInventTrackIdentities() {
        val tracks = MpvTrackSnapshot.parse("""[
            {"id":1.5,"type":"sub"},{"id":2147483648,"type":"audio"},
            {"id":0,"type":"video"},{"id":2,"type":"attachment"},
            {"id":4,"type":"audio","ff-index":-1,"audio-channels":0},
            {"id":5,"type":"sub","ff-index":2147483648}
        ]""")!!
        assertEquals(listOf(4, 5), tracks.map { it.id })
        assertNull(tracks[0].streamIndex)
        assertNull(tracks[0].audioChannels)
        assertNull(tracks[1].streamIndex)
    }

    @Test fun unrelatedSensitiveFieldsAreDiscardedAndTrackCountStaysBounded() {
        val row = """{"id":1,"type":"sub","codec":"ass","external-filename":"https://fixture.invalid/sub?ticket=private-sample"}"""
        val track = MpvTrackSnapshot.parse("[$row]")!!.single()
        assertFalse(track.toString().contains("private-sample"))
        val rows = (1..300).joinToString(",") { """{"id":$it,"type":"sub"}""" }
        assertEquals(256, MpvTrackSnapshot.parse("[$rows]")!!.size)
    }
}
