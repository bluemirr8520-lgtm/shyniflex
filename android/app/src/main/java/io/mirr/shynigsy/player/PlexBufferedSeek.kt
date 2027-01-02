package io.mirr.shynigsy.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * One instance per Plex conversion player. A progressive MKV without cues maps
 * native seeks to zero, even if the selected queues already contain the target.
 * Intercept only the exact forward move approved by the player on its UI thread.
 * All access to MediaPeriod and SampleStream stays on the playback thread.
 */
internal class PlexBufferedSeek(
    private val trackType: (ExoTrackSelection) -> Int = { it.trackGroup.type },
) {
    private class Track(val stream: SampleStream, val type: Int) {
        val required = type == C.TRACK_TYPE_VIDEO || type == C.TRACK_TYPE_AUDIO
    }
    private class Attempt(val tracks: List<Track>, val onMiss: () -> Unit)

    private val periods = mutableSetOf<BufferedPeriod>()
    private var pending: Attempt? = null

    fun wrap(factory: MediaSource.Factory): MediaSource.Factory = object : MediaSource.Factory by factory {
        override fun createMediaSource(mediaItem: MediaItem): MediaSource =
            object : WrappingMediaSource(factory.createMediaSource(mediaItem)) {
                override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
                    BufferedPeriod(super.createPeriod(id, allocator, startPositionUs))

                override fun releasePeriod(mediaPeriod: MediaPeriod) {
                    val period = mediaPeriod as BufferedPeriod
                    period.detach()
                    super.releasePeriod(period.child)
                }
            }
    }

    @Synchronized fun arm(localMs: Long, onMiss: () -> Unit): Boolean {
        if (localMs <= 0 || localMs > Long.MAX_VALUE / 1_000 || pending != null) return false
        return periods.singleOrNull()?.reserve(localMs * 1_000, onMiss) == true
    }

    @Synchronized fun cancel() {
        // Keep a marker for any already queued seek. Never forward that old
        // request to the MKV extractor after cancellation or replacement.
        pending = null
    }

    internal inner class BufferedPeriod(val child: MediaPeriod) : MediaPeriod by child {
        private var tracks: List<Track> = emptyList()
        private val attempts = mutableMapOf<Long, Attempt>()

        init {
            synchronized(this@PlexBufferedSeek) { periods.add(this) }
        }

        fun detach() = synchronized(this@PlexBufferedSeek) {
            if (attempts.values.any { it === pending }) pending = null
            attempts.clear()
            tracks = emptyList()
            periods.remove(this)
        }

        fun reserve(targetUs: Long, onMiss: () -> Unit): Boolean {
            if (tracks.none { it.type == C.TRACK_TYPE_VIDEO } || attempts.containsKey(targetUs)) return false
            val attempt = Attempt(tracks, onMiss)
            attempts[targetUs] = attempt
            pending = attempt
            return true
        }

        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            child.prepare(object : MediaPeriod.Callback {
                override fun onPrepared(mediaPeriod: MediaPeriod) = callback.onPrepared(this@BufferedPeriod)
                override fun onContinueLoadingRequested(source: MediaPeriod) =
                    callback.onContinueLoadingRequested(this@BufferedPeriod)
            }, positionUs)
        }

        override fun selectTracks(
            selections: Array<out ExoTrackSelection?>,
            mayRetainStreamFlags: BooleanArray,
            streams: Array<out SampleStream?>,
            streamResetFlags: BooleanArray,
            positionUs: Long,
        ): Long {
            val result = child.selectTracks(selections, mayRetainStreamFlags, streams, streamResetFlags, positionUs)
            val selected = streams.mapIndexedNotNull { i, stream ->
                if (stream == null) null else Track(stream, selections[i]?.let(trackType) ?: C.TRACK_TYPE_UNKNOWN)
            }
            synchronized(this@PlexBufferedSeek) { tracks = selected }
            return result
        }

        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long {
            if (synchronized(this@PlexBufferedSeek) { attempts.containsKey(positionUs) }) return positionUs
            return child.getAdjustedSeekPositionUs(positionUs, seekParameters)
        }

        override fun seekToUs(positionUs: Long): Long {
            val attempt = synchronized(this@PlexBufferedSeek) { attempts[positionUs] }
                ?: return child.seekToUs(positionUs)
            val valid = synchronized(this@PlexBufferedSeek) {
                pending === attempt && tracks === attempt.tracks && periods.singleOrNull() === this
            }
            val moved = valid && try {
                advance(attempt.tracks, positionUs)
            } catch (_: RuntimeException) {
                false
            }
            val notify = synchronized(this@PlexBufferedSeek) {
                attempts.remove(positionUs)
                val current = pending === attempt
                if (current) pending = null
                current && !moved
            }
            // Partial AV moves are unusable. Reopen the server stream at the
            // requested source time rather than reading the MKV from byte zero.
            if (notify) attempt.onMiss()
            return positionUs
        }

        private fun advance(selected: List<Track>, positionUs: Long): Boolean {
            val end = child.bufferedPositionUs
            if (end != C.TIME_END_OF_SOURCE && (end < positionUs || end - positionUs < 2_000_000L)) return false
            if (selected.any { it.required && !it.stream.isReady }) return false
            for (track in selected) {
                if (track.stream.skipData(positionUs) <= 0 && track.required) return false
            }
            return true
        }
    }
}
