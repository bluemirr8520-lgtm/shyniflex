package io.mirr.shynigsy.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import org.junit.Assert.*
import org.junit.Test

class MatroskaSubripSeekTest {
    @Test fun disabledTextDoesNotReadEarlierClustersEvenBeforeTrackDiscovery() {
        val capture = MatroskaSubripSeek(initialTextRequested = false)
        capture.registerSubripTrack(9)
        val map = RecordingSeekMap()
        assertEquals(12_000_000L, capture.prerollSeekMap(map).getSeekPoints(30_000_000).first.position)
        assertEquals(listOf(30_000_000L), map.requests)
    }

    @Test fun requestedTextCanRecoverItsFirstResumeCueBeforeTrackDiscovery() {
        val capture = MatroskaSubripSeek(initialTextRequested = true)
        capture.registerSubripTrack(9)
        capture.select(Tracks.EMPTY)
        val map = RecordingSeekMap()
        val points = capture.prerollSeekMap(map).getSeekPoints(30_000_000)
        assertEquals(30_000_000L, points.first.timeUs)
        assertEquals(10_000_000L, points.first.position)
        assertEquals(12_000_000L, points.second.position)
        assertEquals(listOf(30_000_000L, 24_000_000L), map.requests)
    }

    @Test fun knownDisabledTextCannotFallBackToTheOnlySrtTrack() {
        val capture = MatroskaSubripSeek(initialTextRequested = true)
        capture.registerSubripTrack(9)
        capture.selectTextFormats(textFormats(selected = false))
        val map = RecordingSeekMap()
        assertEquals(12_000_000L, capture.prerollSeekMap(map).getSeekPoints(30_000_000).first.position)
        assertEquals(listOf(30_000_000L), map.requests)
    }

    @Test fun changingTextSelectionEnablesAndDisablesPrerollOnTheSameSource() {
        val capture = MatroskaSubripSeek(initialTextRequested = false)
        capture.registerSubripTrack(9)
        val map = RecordingSeekMap()
        val wrapped = capture.prerollSeekMap(map)
        capture.selectTextFormats(textFormats(selected = true))
        assertEquals(10_000_000L, wrapped.getSeekPoints(30_000_000).first.position)
        capture.selectTextFormats(textFormats(selected = false))
        map.requests.clear()
        assertEquals(12_000_000L, wrapped.getSeekPoints(30_000_000).first.position)
        assertEquals(listOf(30_000_000L), map.requests)
        capture.selectTextFormats(textFormats(selected = true))
        assertEquals(10_000_000L, wrapped.getSeekPoints(30_000_000).first.position)
    }

    @Test fun anotherSubtitleFormatDoesNotPrerollAnUnselectedSrt() {
        val capture = MatroskaSubripSeek(initialTextRequested = true)
        capture.registerSubripTrack(9)
        capture.selectTextFormats(textFormats(selected = true, mime = MimeTypes.TEXT_VTT))
        val map = RecordingSeekMap()
        assertEquals(12_000_000L, capture.prerollSeekMap(map).getSeekPoints(30_000_000).first.position)
        assertEquals(listOf(30_000_000L), map.requests)
    }

    @Test fun ambiguousInitialTracksWaitForAnExplicitSelection() {
        val capture = MatroskaSubripSeek(initialTextRequested = true)
        capture.registerSubripTrack(8)
        capture.registerSubripTrack(9)
        val map = RecordingSeekMap()
        val wrapped = capture.prerollSeekMap(map)
        assertEquals(12_000_000L, wrapped.getSeekPoints(30_000_000).first.position)
        assertEquals(listOf(30_000_000L), map.requests)
        capture.selectTextFormats(textFormats(selected = true))
        assertEquals(10_000_000L, wrapped.getSeekPoints(30_000_000).first.position)
    }

    @Test fun media3TranscodedSubripRemainsEligible() {
        val capture = MatroskaSubripSeek(initialTextRequested = false)
        capture.registerSubripTrack(9)
        capture.selectTextFormats(textFormats(selected = true, mime = MimeTypes.APPLICATION_MEDIA3_CUES,
            codecs = MimeTypes.APPLICATION_SUBRIP))
        assertEquals(10_000_000L, capture.prerollSeekMap(RecordingSeekMap())
            .getSeekPoints(30_000_000).first.position)
    }

    private fun textFormats(selected: Boolean, mime: String = MimeTypes.APPLICATION_SUBRIP,
        codecs: String? = null): List<Format> {
        val format = Format.Builder().setId("9").setSampleMimeType(mime).setCodecs(codecs).build()
        return if (selected) listOf(format) else emptyList()
    }

    private class RecordingSeekMap : SeekMap {
        val requests = mutableListOf<Long>()
        override fun isSeekable() = true
        override fun getDurationUs() = 60_000_000L
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            requests.add(timeUs)
            return SeekMap.SeekPoints(if (timeUs >= 30_000_000) SeekPoint(30_000_000, 12_000_000)
                else SeekPoint(24_000_000, 10_000_000))
        }
    }
}
