package io.mirr.shynigsy.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.FlagSet
import androidx.media3.common.AudioAttributes
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaSource
import io.mirr.shynigsy.player.mpv.ServerHlsTimeline
import java.io.IOException
import java.util.IdentityHashMap

/**
 * A server EVENT playlist starts at a fixed position in a longer source file.
 * Exo decodes the local playlist clock; controls, subtitles and saved progress see
 * the source clock. Only buffered forward seeks in a fixed-origin HLS window
 * can reuse this session. Other seeks require a new authorized server session.
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
internal class ExoServerHlsPlayer(
    private val delegate: ExoPlayer,
    sourceDurationMs: Long,
    streamStartPositionMs: Long,
    allowBufferedHlsSeek: Boolean,
    private val maySeek: () -> Boolean,
    private val onSeekSourcePosition: (Long) -> Unit,
) : ExoPlayer by delegate {
    constructor(delegate: ExoPlayer, sourceDurationMs: Long, streamStartPositionMs: Long,
                maySeek: () -> Boolean, onSeekSourcePosition: (Long) -> Unit) :
        this(delegate, sourceDurationMs, streamStartPositionMs, false, maySeek, onSeekSourcePosition)

    private val clock = ServerHlsTimeline(sourceDurationMs, streamStartPositionMs)
    private val allowBufferedHlsSeek = allowBufferedHlsSeek &&
        streamStartPositionMs >= 0 && sourceDurationMs > streamStartPositionMs
    private val listeners = IdentityHashMap<Player.Listener, Player.Listener>()
    private var replacementPosition: Long? = null
    private var seekReachedSourceEnd = false
    private var earlyEndError: ExoPlaybackException? = null
    private var released = false

    override fun getCurrentPosition(): Long = replacementPosition ?: clock.sourcePosition(delegate.currentPosition)
    override fun getContentPosition(): Long = currentPosition
    override fun getDuration(): Long = clock.duration() ?: C.TIME_UNSET
    override fun getContentDuration(): Long = duration
    override fun getBufferedPosition(): Long = replacementPosition ?: clock.sourcePosition(delegate.bufferedPosition)
    override fun getContentBufferedPosition(): Long = bufferedPosition
    override fun getTotalBufferedDuration(): Long = (bufferedPosition - currentPosition).coerceAtLeast(0)
    override fun getBufferedPercentage(): Int = if (duration <= 0) 0 else
        (bufferedPosition.toDouble() * 100 / duration).toInt().coerceIn(0, 100)
    override fun isCurrentMediaItemLive(): Boolean = false
    override fun isCurrentWindowLive(): Boolean = false
    override fun isCurrentMediaItemDynamic(): Boolean = false
    override fun isCurrentWindowDynamic(): Boolean = false
    override fun isCurrentMediaItemSeekable(): Boolean = !released
    override fun isCurrentWindowSeekable(): Boolean = isCurrentMediaItemSeekable
    override fun getCurrentLiveOffset(): Long = C.TIME_UNSET
    override fun getCurrentTimeline(): Timeline = sourceTimeline(delegate.currentTimeline)

    override fun getPlaybackState(): Int {
        if (seekReachedSourceEnd) return Player.STATE_ENDED
        if (replacementPosition != null) return Player.STATE_BUFFERING
        detectPrematureEnd()
        return if (earlyEndError != null) Player.STATE_IDLE else delegate.playbackState
    }

    override fun getPlayerError(): ExoPlaybackException? {
        detectPrematureEnd()
        return earlyEndError ?: delegate.playerError
    }

    override fun isPlaying(): Boolean = replacementPosition == null && playerError == null && delegate.isPlaying
    override fun isLoading(): Boolean = !seekReachedSourceEnd && (replacementPosition != null || delegate.isLoading)

    override fun getAvailableCommands(): Player.Commands = delegate.availableCommands.buildUpon()
        .addAll(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD)
        .removeAll(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS)
        .build()

    override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)
    override fun hasNextMediaItem(): Boolean = false
    override fun hasPreviousMediaItem(): Boolean = false
    override fun getNextMediaItemIndex(): Int = C.INDEX_UNSET
    override fun getPreviousMediaItemIndex(): Int = C.INDEX_UNSET
    override fun getNextWindowIndex(): Int = C.INDEX_UNSET
    override fun getPreviousWindowIndex(): Int = C.INDEX_UNSET

    override fun seekTo(positionMs: Long) {
        if (released || !maySeek()) return
        val target = clock.clamp(positionMs.takeUnless { it == C.TIME_UNSET } ?: 0)
        if (clock.sourceDurationMs > 0 && target >= clock.sourceDurationMs) {
            replacementPosition = target
            seekReachedSourceEnd = true
            earlyEndError = null
            delegate.stop()
            return
        }
        if (tryBufferedHlsSeek(target)) return
        suspendHlsForReplacement(target)
        onSeekSourcePosition(target)
    }

    private fun tryBufferedHlsSeek(target: Long): Boolean {
        if (!allowBufferedHlsSeek || replacementPosition != null || seekReachedSourceEnd || earlyEndError != null) return false
        // Exo exposes no reliable lower bound for retained back-buffer samples.
        // Neither the growing playlist nor its duration proves a segment is resident.
        val local = target - clock.streamStartPositionMs
        if (local < 0 || clock.sourceDurationMs - target <= BUFFER_GUARD_MS) return false
        return try {
            if (delegate.playbackState != Player.STATE_READY || delegate.playerError != null || delegate.isPlayingAd ||
                !delegate.isCurrentMediaItemSeekable || !delegate.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) return false
            val timeline = delegate.currentTimeline
            if (timeline.windowCount != 1 || timeline.periodCount != 1 ||
                delegate.currentMediaItemIndex != 0 || delegate.currentPeriodIndex != 0) return false
            val window = timeline.getWindow(0, Timeline.Window())
            if (!window.isSeekable || window.isPlaceholder || window.positionInFirstPeriodUs != 0L ||
                window.durationMs <= 0 || window.durationMs != delegate.duration) return false
            val position = delegate.currentPosition
            val buffered = delegate.bufferedPosition
            if (position < 0 || local <= position || buffered > window.durationMs ||
                buffered < local || buffered - local < BUFFER_GUARD_MS) return false
            // A stale bufferedPosition alone must not cause an unbuffered seek.
            val ahead = delegate.totalBufferedDuration
            if (ahead < BUFFER_GUARD_MS || local - position > ahead - BUFFER_GUARD_MS) return false
            delegate.seekTo(local)
            true
        } catch (_: RuntimeException) {
            // A playlist can invalidate its seek window. Fall back to the exact source timestamp.
            false
        }
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (mediaItemIndex == currentMediaItemIndex) seekTo(positionMs)
    }
    override fun seekToDefaultPosition() = seekTo(0)
    override fun seekToDefaultPosition(mediaItemIndex: Int) = seekTo(mediaItemIndex, 0)
    override fun seekBack() = seekTo((currentPosition - seekBackIncrement).coerceAtLeast(0))
    override fun seekForward() = seekTo(saturatingAdd(currentPosition, seekForwardIncrement))
    override fun seekToPrevious() = seekTo(0)
    override fun seekToNext() = Unit
    override fun seekToPreviousMediaItem() = Unit
    override fun seekToNextMediaItem() = Unit

    /** Freeze the original clock while Activity replaces this exact HLS lease. */
    fun suspendHlsForReplacement(sourcePositionMs: Long) {
        if (released) return
        replacementPosition = clock.clamp(sourcePositionMs)
        seekReachedSourceEnd = false
        earlyEndError = null
        // stop() retains playWhenReady, so the user's play intent survives a seek.
        delegate.stop()
    }

    private fun localStart(sourcePositionMs: Long): Long =
        if (sourcePositionMs == C.TIME_UNSET) 0 else
            (clock.clamp(sourcePositionMs) - clock.streamStartPositionMs).coerceAtLeast(0)

    private fun sourcePlaybackItem(mediaItem: MediaItem): MediaItem {
        if (mediaItem.localConfiguration?.mimeType != MimeTypes.APPLICATION_M3U8) return mediaItem
        // MaskingMediaSource replaces an intentional initial zero with the HLS window's
        // default start. EVENT defaults to duration - 3 segments, which skips the start
        // of this fixed-origin conversion. Make that default zero too, without changing
        // the decoder/playlist time axis or allowing live catch-up speed adjustments.
        return mediaItem.buildUpon().setLiveConfiguration(sourceHlsLiveConfiguration(clock.duration())).build()
    }

    override fun setMediaItem(mediaItem: MediaItem) = delegate.setMediaItem(sourcePlaybackItem(mediaItem), 0L)
    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) =
        delegate.setMediaItem(sourcePlaybackItem(mediaItem), localStart(startPositionMs))
    override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) =
        delegate.setMediaItem(sourcePlaybackItem(mediaItem), if (resetPosition) 0 else delegate.currentPosition)
    override fun setMediaItems(mediaItems: MutableList<MediaItem>) = setMediaItems(mediaItems, true)
    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
        require(mediaItems.size <= 1) { "One server HLS lease owns one source file" }
        delegate.setMediaItems(mediaItems.map(::sourcePlaybackItem), 0, if (resetPosition) 0 else delegate.currentPosition)
    }
    override fun setMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) {
        require(mediaItems.size <= 1 && startIndex <= 0) { "One server HLS lease owns one source file" }
        delegate.setMediaItems(mediaItems.map(::sourcePlaybackItem), startIndex, localStart(startPositionMs))
    }
    override fun setMediaSource(mediaSource: MediaSource) = delegate.setMediaSource(mediaSource, 0L)
    override fun setMediaSource(mediaSource: MediaSource, startPositionMs: Long) =
        delegate.setMediaSource(mediaSource, localStart(startPositionMs))
    override fun setMediaSource(mediaSource: MediaSource, resetPosition: Boolean) =
        delegate.setMediaSource(mediaSource, if (resetPosition) 0 else delegate.currentPosition)
    override fun setMediaSources(mediaSources: MutableList<MediaSource>) = setMediaSources(mediaSources, true)
    override fun setMediaSources(mediaSources: MutableList<MediaSource>, resetPosition: Boolean) {
        require(mediaSources.size <= 1) { "One server HLS lease owns one source file" }
        delegate.setMediaSources(mediaSources, 0, if (resetPosition) 0 else delegate.currentPosition)
    }
    override fun setMediaSources(mediaSources: MutableList<MediaSource>, startIndex: Int, startPositionMs: Long) {
        require(mediaSources.size <= 1 && startIndex <= 0) { "One server HLS lease owns one source file" }
        delegate.setMediaSources(mediaSources, startIndex, localStart(startPositionMs))
    }

    override fun addListener(listener: Player.Listener) {
        if (released || listeners.containsKey(listener)) return
        // Kotlin delegation does not forward Media3's Java default listener methods.
        // Forward every callback explicitly; silently dropping first-frame, tracks or
        // errors leaves PlayerView's shutter visible and breaks subtitles/recovery.
        val wrapped = object : Player.Listener {
            private var deliveredEarlyError: ExoPlaybackException? = null

            private fun deliverEarlyError() {
                detectPrematureEnd()
                val error = earlyEndError ?: return
                if (deliveredEarlyError === error) return
                deliveredEarlyError = error
                listener.onPlayerErrorChanged(error)
                listener.onPlayerError(error)
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) =
                listener.onTimelineChanged(sourceTimeline(timeline), reason)

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = listener.onMediaItemTransition(mediaItem, reason)
            override fun onTracksChanged(tracks: Tracks) = listener.onTracksChanged(tracks)
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = listener.onMediaMetadataChanged(mediaMetadata)
            override fun onPlaylistMetadataChanged(mediaMetadata: MediaMetadata) = listener.onPlaylistMetadataChanged(mediaMetadata)
            override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) = listener.onTrackSelectionParametersChanged(parameters)
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = listener.onPlayWhenReadyChanged(playWhenReady, reason)
            override fun onPlaybackSuppressionReasonChanged(reason: Int) = listener.onPlaybackSuppressionReasonChanged(reason)
            override fun onRepeatModeChanged(repeatMode: Int) = listener.onRepeatModeChanged(repeatMode)
            override fun onShuffleModeEnabledChanged(enabled: Boolean) = listener.onShuffleModeEnabledChanged(enabled)
            override fun onPlayerError(error: PlaybackException) = listener.onPlayerError(error)
            override fun onPlayerErrorChanged(error: PlaybackException?) = listener.onPlayerErrorChanged(error)
            override fun onPlaybackParametersChanged(parameters: PlaybackParameters) = listener.onPlaybackParametersChanged(parameters)
            override fun onSeekBackIncrementChanged(increment: Long) = listener.onSeekBackIncrementChanged(increment)
            override fun onSeekForwardIncrementChanged(increment: Long) = listener.onSeekForwardIncrementChanged(increment)
            override fun onMaxSeekToPreviousPositionChanged(position: Long) = listener.onMaxSeekToPreviousPositionChanged(position)
            override fun onAudioSessionIdChanged(id: Int) = listener.onAudioSessionIdChanged(id)
            override fun onAudioAttributesChanged(attributes: AudioAttributes) = listener.onAudioAttributesChanged(attributes)
            override fun onVolumeChanged(volume: Float) = listener.onVolumeChanged(volume)
            override fun onSkipSilenceEnabledChanged(enabled: Boolean) = listener.onSkipSilenceEnabledChanged(enabled)
            override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) = listener.onDeviceInfoChanged(deviceInfo)
            override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) = listener.onDeviceVolumeChanged(volume, muted)
            override fun onVideoSizeChanged(videoSize: VideoSize) = listener.onVideoSizeChanged(videoSize)
            override fun onSurfaceSizeChanged(width: Int, height: Int) = listener.onSurfaceSizeChanged(width, height)
            override fun onRenderedFirstFrame() = listener.onRenderedFirstFrame()
            override fun onCues(cues: MutableList<Cue>) = listener.onCues(cues)
            override fun onCues(cueGroup: CueGroup) = listener.onCues(cueGroup)
            override fun onMetadata(metadata: Metadata) = listener.onMetadata(metadata)

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (replacementPosition == null)
                    listener.onPositionDiscontinuity(sourcePosition(oldPosition), sourcePosition(newPosition), reason)
            }

            override fun onPositionDiscontinuity(reason: Int) {
                if (replacementPosition == null) listener.onPositionDiscontinuity(reason)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                deliverEarlyError()
                listener.onPlaybackStateChanged(this@ExoServerHlsPlayer.playbackState)
            }

            override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) {
                deliverEarlyError()
                listener.onPlayerStateChanged(playWhenReady, this@ExoServerHlsPlayer.playbackState)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) = listener.onIsPlayingChanged(this@ExoServerHlsPlayer.isPlaying)
            override fun onIsLoadingChanged(isLoading: Boolean) = listener.onIsLoadingChanged(this@ExoServerHlsPlayer.isLoading)
            override fun onLoadingChanged(isLoading: Boolean) = listener.onLoadingChanged(this@ExoServerHlsPlayer.isLoading)
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) =
                listener.onAvailableCommandsChanged(this@ExoServerHlsPlayer.availableCommands)

            override fun onEvents(player: Player, events: Player.Events) {
                deliverEarlyError()
                val flags = FlagSet.Builder()
                for (index in 0 until events.size()) flags.add(events.get(index))
                if (earlyEndError != null) flags.add(Player.EVENT_PLAYER_ERROR)
                listener.onEvents(this@ExoServerHlsPlayer, Player.Events(flags.build()))
            }
        }
        listeners[listener] = wrapped
        delegate.addListener(wrapped)
    }

    override fun removeListener(listener: Player.Listener) {
        listeners.remove(listener)?.let(delegate::removeListener)
    }

    override fun release() {
        if (released) return
        released = true
        listeners.values.toList().forEach(delegate::removeListener)
        listeners.clear()
        delegate.release()
    }

    private fun detectPrematureEnd() {
        if (!released && replacementPosition == null && earlyEndError == null &&
            delegate.playbackState == Player.STATE_ENDED && !clock.acceptsEof(currentPosition)) {
            earlyEndError = ExoPlaybackException.createForSource(
                IOException("변환 영상 연결이 끝났습니다. 같은 위치에서 다시 연결해 주세요."),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
    }

    private fun sourcePosition(position: Player.PositionInfo) = Player.PositionInfo(
        position.windowUid, position.mediaItemIndex, position.mediaItem, position.periodUid,
        position.periodIndex, clock.sourcePosition(position.positionMs), clock.sourcePosition(position.contentPositionMs),
        position.adGroupIndex, position.adIndexInAdGroup)

    private fun sourceTimeline(original: Timeline): Timeline = if (original.isEmpty) original else object : ForwardingTimeline(original) {
        override fun getWindow(windowIndex: Int, window: Timeline.Window, defaultPositionProjectionUs: Long): Timeline.Window {
            super.getWindow(windowIndex, window, 0)
            window.durationUs = clock.duration()?.let(::microseconds) ?: C.TIME_UNSET
            window.defaultPositionUs = 0
            window.isSeekable = true
            window.isDynamic = false
            window.liveConfiguration = null
            window.positionInFirstPeriodUs -= microseconds(clock.streamStartPositionMs)
            return window
        }

        override fun getPeriod(periodIndex: Int, period: Timeline.Period, setIds: Boolean): Timeline.Period {
            super.getPeriod(periodIndex, period, setIds)
            period.positionInWindowUs = saturatingAdd(period.positionInWindowUs, microseconds(clock.streamStartPositionMs))
            return period
        }
    }

    private fun microseconds(ms: Long): Long = ms.coerceAtMost(Long.MAX_VALUE / 1_000) * 1_000
    private fun saturatingAdd(left: Long, right: Long): Long =
        if (right > 0 && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

    private companion object {
        const val BUFFER_GUARD_MS = 2_000L
    }
}

/** Target >= the whole source makes an EVENT playlist start at its beginning, even without EXT-X-START. */
internal fun sourceHlsLiveConfiguration(durationMs: Long?): MediaItem.LiveConfiguration =
    MediaItem.LiveConfiguration.Builder()
        .setTargetOffsetMs((durationMs?.takeIf { it > 0 } ?: (Long.MAX_VALUE / 1_000)).coerceAtMost(Long.MAX_VALUE / 1_000))
        .setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build()
