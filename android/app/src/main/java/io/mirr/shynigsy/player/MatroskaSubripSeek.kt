package io.mirr.shynigsy.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingSeekMap
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackAwareSeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.CueDecoder
import io.mirr.shynigsy.player.subtitles.ManualSubtitleCue

/** One instance per Exo source. A video keyframe can follow the beginning of an
 * active SRT cue. Retain Media3's timed text samples while they are being read. */
internal class MatroskaSubripSeek(initialTextRequested: Boolean) {
    private val cues = LinkedHashSet<Pair<Int, ManualSubtitleCue>>()
    private val subripTracks = LinkedHashSet<Int>()
    @Volatile private var matroska = false
    private data class Selection(val allowUnresolvedFallback: Boolean, val track: Int? = null)
    // The extractor reads this on its loader thread; never read activity/UI state there.
    @Volatile private var selection = Selection(initialTextRequested)
    val hasSelectedSubrip: Boolean get() = matroska && selection.track != null

    fun select(tracks: Tracks) {
        if (tracks.isEmpty) return
        selectTextFormats(tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
            (0 until group.length).filter(group::isTrackSelected).map(group::getTrackFormat)
        })
    }

    /** Publish one resolved selection snapshot from the player's tracks event. */
    internal fun selectTextFormats(formats: List<Format>) {
        val selected = formats.singleOrNull()
        selection = Selection(allowUnresolvedFallback = false,
            track = selected?.takeIf { exoSubtitleMimeMatches("srt", it.sampleMimeType, it.codecs) }?.id?.toIntOrNull())
    }

    @Synchronized
    private fun remember(track: Int, cue: ManualSubtitleCue) {
        cues.add(track to cue)
        if (cues.size > 512) cues.remove(cues.first())
    }

    @Synchronized
    fun textAt(positionMs: Long): String {
        val track = selection.track ?: return ""
        return cues.asSequence().filter { (number, cue) ->
            number == track && positionMs >= cue.startMs && positionMs < cue.endMs
        }.map { it.second }.sortedBy { it.startMs }.joinToString("\n\n") { it.text }
    }

    @Synchronized
    internal fun registerSubripTrack(track: Int) { subripTracks.add(track) }

    @Synchronized
    private fun prerollTrack(): Int? {
        val current = selection
        return current.track ?: subripTracks.singleOrNull().takeIf { current.allowUnresolvedFallback }
    }

    /** Preserve the native seek map unless a requested SRT cue needs preceding samples. */
    internal fun prerollSeekMap(seekMap: SeekMap): SeekMap = object : ForwardingSeekMap(seekMap) {
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val original = seekMap.getSeekPoints(timeUs)
            // A first resume can precede the tracks event. Only requested text may
            // use that fallback; known disabled/non-SRT tracks must not read extra video.
            val track = prerollTrack() ?: return original
            if (textAt(timeUs / 1000).isNotEmpty()) return original
            val earlier = subtitleCluster(seekMap, timeUs, original.first, track) ?: return original
            return SeekMap.SeekPoints(SeekPoint(original.first.timeUs, earlier.position), original.second)
        }
    }

    fun extractors(): ExtractorsFactory {
        val defaults = DefaultExtractorsFactory()
        return object : ExtractorsFactory by defaults {
            override fun createExtractors() = wrap(defaults.createExtractors())
            override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>) =
                wrap(defaults.createExtractors(uri, responseHeaders))
        }
    }

    private fun wrap(extractors: Array<Extractor>): Array<Extractor> = extractors.map { extractor ->
        if (extractor !is MatroskaExtractor) extractor else object : ForwardingExtractor(extractor) {
            override fun init(output: ExtractorOutput) {
                matroska = true
                super.init(object : ForwardingExtractorOutput(output) {
                    override fun track(id: Int, type: Int): TrackOutput {
                        val original = super.track(id, type)
                        return if (type == C.TRACK_TYPE_TEXT) CapturingTrack(original, id) else original
                    }

                    override fun seekMap(seekMap: SeekMap) {
                        super.seekMap(prerollSeekMap(seekMap))
                    }
                })
            }
        }
    }.toTypedArray()

    private inner class CapturingTrack(output: TrackOutput, private val id: Int) : ForwardingTrackOutput(output) {
        private val decoder = CueDecoder()
        private var isSubrip = false
        private var sample: ByteArray? = null

        override fun format(format: Format) {
            isSubrip = format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES && format.codecs == MimeTypes.APPLICATION_SUBRIP
            if (isSubrip) registerSubripTrack(id)
            super.format(format)
        }

        override fun sampleData(data: ParsableByteArray, length: Int) =
            sampleData(data, length, TrackOutput.SAMPLE_DATA_PART_MAIN)

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            // SubtitleTranscodingTrackOutput supplies each encoded cue group as one sample.
            sample = if (isSubrip && length in 1..65_536 && sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN)
                data.data.copyOfRange(data.position, data.position + length) else null
            super.sampleData(data, length, sampleDataPart)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val data = sample
            sample = null
            super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            if (data == null || size != data.size || offset != 0 || cryptoData != null) return
            val timed = try { decoder.decode(timeUs, data, 0, size) } catch (_: RuntimeException) { return }
            if (timed.durationUs <= 0) return
            val text = timed.cues.mapNotNull { it.text?.toString() }.joinToString("\n\n")
            if (text.isNotEmpty() && text.length <= 8192)
                remember(id, ManualSubtitleCue(timed.startTimeUs / 1000, timed.endTimeUs / 1000, text))
        }
    }
}

private fun subtitleCluster(map: SeekMap, targetUs: Long, video: SeekPoint, track: Int): SeekPoint? {
    fun permitted(point: SeekPoint, indexed: Boolean = false) =
        withinSubripPreroll(targetUs, point.timeUs, video.position, point.position, indexed)
    if (map is TrackAwareSeekMap && map.isSeekable(track))
        return map.getSeekPoints(targetUs, track).first.takeIf { permitted(it, indexed = true) }
    // Older muxers index only video. Prefer a short lead-in, then try just the
    // preceding cluster for high-bitrate video. Preserve the original seek time.
    val lead = map.getSeekPoints((targetUs - 6_000_000).coerceAtLeast(0)).first
    return lead.takeIf { permitted(it) } ?:
        map.getSeekPoints((video.timeUs - 1).coerceAtLeast(0)).first.takeIf { permitted(it) }
}

internal fun withinSubripPreroll(targetUs: Long, cueUs: Long, videoPosition: Long, cuePosition: Long, indexed: Boolean = false): Boolean =
    cueUs >= 0 && cuePosition >= 0 && targetUs - cueUs in 0L..15_000_000L &&
        videoPosition - cuePosition in 1L..((if (indexed) 32L else 8L) * 1024 * 1024)
