package io.mirr.shynigsy.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class ExoServerHlsPlayerTest {
    @Test fun everyJavaDefaultListenerCallbackIsExplicitlyForwarded() {
        val native = Native()
        val player = native.wrap(100_000, 30_000)
        val received = mutableListOf<String>()
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() { received += "frame" }
            override fun onTracksChanged(tracks: Tracks) { received += "tracks" }
            override fun onVideoSizeChanged(videoSize: VideoSize) { received += "size" }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { received += "intent" }
        })
        val wrapped = native.listeners.single()
        // A Java default method silently inherited here would discard the Activity or
        // PlayerView callback; reflection protects all callbacks, not just this sample.
        for (method in Player.Listener::class.java.declaredMethods) {
            if (!java.lang.reflect.Modifier.isStatic(method.modifiers))
                assertEquals(method.name, wrapped.javaClass,
                    wrapped.javaClass.getMethod(method.name, *method.parameterTypes).declaringClass)
        }
        wrapped.onRenderedFirstFrame()
        wrapped.onTracksChanged(Tracks.EMPTY)
        wrapped.onVideoSizeChanged(VideoSize.UNKNOWN)
        wrapped.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        assertEquals(listOf("frame", "tracks", "size", "intent"), received)
        player.release()
        assertTrue(native.listeners.isEmpty())
    }

    @Test fun eventPlaylistStartsAtOriginWithoutLiveSpeedAdjustmentOrOverflow() {
        val known = sourceHlsLiveConfiguration(100_000)
        assertEquals(100_000L, known.targetOffsetMs)
        assertEquals(1f, known.minPlaybackSpeed, 0f)
        assertEquals(1f, known.maxPlaybackSpeed, 0f)
        assertEquals(Long.MAX_VALUE / 1_000, sourceHlsLiveConfiguration(null).targetOffsetMs)
        assertEquals(Long.MAX_VALUE / 1_000, sourceHlsLiveConfiguration(Long.MAX_VALUE).targetOffsetMs)
    }

    @Test fun resumeAndGrowingPlaylistExposeOnlyTheSourceClock() {
        val native = Native().apply { position = 5_000; buffered = 17_000; duration = 20_000 }
        val player = native.wrap(100_000, 30_000)
        assertEquals(35_000L, player.currentPosition)
        assertEquals(35_000L, player.contentPosition)
        assertEquals(47_000L, player.bufferedPosition)
        assertEquals(47_000L, player.contentBufferedPosition)
        assertEquals(12_000L, player.totalBufferedDuration)
        assertEquals(100_000L, player.duration)
        assertEquals(100_000L, player.contentDuration)
        assertEquals(47, player.bufferedPercentage)
        native.duration = 70_000
        assertEquals(100_000L, player.duration)
        assertFalse(player.isCurrentMediaItemLive)
    }

    @Test fun unknownSourceLengthNeverUsesShortPlaylistForCompletion() {
        val native = Native().apply { position = 4_000; duration = 5_000 }
        val player = native.wrap(0, 30_000)
        assertEquals(C.TIME_UNSET, player.duration)
        assertEquals(34_000L, player.currentPosition)
        assertEquals(0, player.bufferedPercentage)
    }

    @Test fun initialMediaItemPositionIsLocalAndDefaultDoesNotJumpToLiveEdge() {
        val native = Native()
        val player = native.wrap(100_000, 30_000)
        player.setMediaItem(MediaItem.EMPTY, 30_000)
        assertEquals(0L, native.mediaStart)
        player.setMediaItem(MediaItem.EMPTY, 35_000)
        assertEquals(5_000L, native.mediaStart)
        player.setMediaItem(MediaItem.EMPTY)
        assertEquals(0L, native.mediaStart)
        player.setMediaItem(MediaItem.EMPTY, C.TIME_UNSET)
        assertEquals(0L, native.mediaStart)
    }

    @Test fun seeksRequireOwnerApprovalAndNeverSeekRetiredPlaylist() {
        val native = Native().apply { position = 5_000 }
        var allowed = false
        val requests = mutableListOf<Long>()
        val player = ExoServerHlsPlayer(native.player, 100_000, 30_000, { allowed }, requests::add)
        player.seekTo(80_000)
        assertTrue(requests.isEmpty())
        assertEquals(35_000L, player.currentPosition)
        assertEquals(0, native.stops)
        allowed = true
        player.seekTo(80_000)
        assertEquals(listOf(80_000L), requests)
        assertEquals(80_000L, player.currentPosition)
        assertEquals(80_000L, player.bufferedPosition)
        assertEquals(Player.STATE_BUFFERING, player.playbackState)
        assertEquals(1, native.stops)
        assertTrue(player.playWhenReady)
        assertEquals(0, native.seeks)
        native.position = 8_000 // Late samples from the retired encoder cannot roll progress back.
        assertEquals(80_000L, player.currentPosition)
        player.seekBack()
        player.seekForward()
        player.seekToDefaultPosition()
        player.seekTo(0, Long.MAX_VALUE)
        player.seekTo(1, 10_000) // Cannot cross a source/session boundary.
        assertEquals(listOf(80_000L, 70_000L, 80_000L, 0L), requests)
        assertEquals(100_000L, player.currentPosition)
        assertEquals(Player.STATE_ENDED, player.playbackState)
        assertFalse(player.isLoading)
    }

    @Test fun bufferedForwardSeekUsesPlaylistTimeWithoutStoppingOrReplacingTheSession() {
        val native = bufferedNative()
        val requests = mutableListOf<Long>()
        val player = ExoServerHlsPlayer(native.player, 100_000, 30_000, true, { true }, requests::add)
        player.seekForward()
        assertEquals(15_000L, native.lastSeek)
        assertEquals(45_000L, player.currentPosition)
        assertEquals(47_000L, player.bufferedPosition)
        assertEquals(Player.STATE_READY, player.playbackState)
        assertTrue(requests.isEmpty())
        assertEquals(0, native.stops)
        player.seekTo(65_000L)
        assertEquals(listOf(65_000L), requests)
        assertEquals(1, native.stops)
        assertEquals(1, native.seeks)
    }

    @Test fun localSeekRequiresAnApprovedResidentRangeAndAnUnshiftedWindow() {
        fun checkFallback(target: Long = 42_000, length: Long = 100_000, change: Native.() -> Unit = {}) {
            val native = bufferedNative().apply(change)
            val requests = mutableListOf<Long>()
            val player = ExoServerHlsPlayer(native.player, length, 30_000, true, { true }, requests::add)
            player.seekTo(target)
            assertEquals(listOf(target), requests)
            assertEquals(0, native.seeks)
            assertEquals(1, native.stops)
        }
        checkFallback(34_000) // No proof of a retained back buffer.
        checkFallback(45_001) // Less than two seconds of media would remain.
        checkFallback(48_000)
        checkFallback(length = C.TIME_UNSET)
        checkFallback(length = 44_000)
        checkFallback { state = Player.STATE_BUFFERING }
        checkFallback { ad = true }
        checkFallback { seekable = false }
        checkFallback { seekCommand = false }
        checkFallback { timeline = Timeline.EMPTY }
        checkFallback { timeline = shortTimeline(seekable = true, windows = 2) }
        checkFallback { timeline = shortTimeline(seekable = true, offsetUs = 1_000) }
        checkFallback { timeline = shortTimeline() }
        checkFallback { duration = C.TIME_UNSET }
        checkFallback { position = C.TIME_UNSET }
        checkFallback { buffered = 21_000 }
        checkFallback { ahead = 2_000 }
    }

    @Test fun progressiveAndRetiredSessionsNeverDispatchLocalSeeks() {
        val native = bufferedNative()
        val requests = mutableListOf<Long>()
        val progressive = ExoServerHlsPlayer(native.player, 100_000, 30_000, { true }, requests::add)
        progressive.seekTo(42_000)
        assertEquals(listOf(42_000L), requests)
        assertEquals(0, native.seeks)
        var allowed = false
        val hls = ExoServerHlsPlayer(native.player, 100_000, 30_000, true, { allowed }, requests::add)
        native.state = Player.STATE_READY
        hls.seekTo(43_000)
        assertEquals(1, requests.size)
        allowed = true
        hls.suspendHlsForReplacement(50_000)
        native.state = Player.STATE_READY
        hls.seekTo(44_000)
        assertEquals(listOf(42_000L, 44_000L), requests)
        assertEquals(0, native.seeks)
    }

    @Test fun nativeSeekFailureReplacesTheLeaseAtSourceTimeExactlyOnce() {
        val native = bufferedNative().apply { failSeek = true }
        val requests = mutableListOf<Long>()
        val player = ExoServerHlsPlayer(native.player, 100_000, 30_000, true, { true }, requests::add)
        player.seekTo(42_000)
        assertEquals(1, native.seeks)
        assertEquals(1, native.stops)
        assertEquals(listOf(42_000L), requests)
        assertEquals(42_000L, player.currentPosition)
    }

    private fun bufferedNative() = Native().apply {
        position = 5_000
        buffered = 17_000
        ahead = 12_000
        timeline = shortTimeline(seekable = true)
    }

    @Test fun nativePositionEventsAndTimelineUseOriginalPositionAndLength() {
        val native = Native()
        val player = native.wrap(100_000, 30_000)
        var positions: Pair<Long, Long>? = null
        var timeline: Timeline? = null
        val listener = object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                positions = oldPosition.positionMs to newPosition.positionMs
            }
            override fun onTimelineChanged(changed: Timeline, reason: Int) { timeline = changed }
        }
        player.addListener(listener)
        native.listeners.single().onPositionDiscontinuity(info(1_000), info(5_000), Player.DISCONTINUITY_REASON_SEEK)
        assertEquals(31_000L to 35_000L, positions)
        native.listeners.single().onTimelineChanged(shortTimeline(), Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
        val window = timeline!!.getWindow(0, Timeline.Window())
        assertEquals(100_000L, window.durationMs)
        assertFalse(window.isDynamic)
        assertTrue(window.isSeekable)
        assertNull(window.liveConfiguration)
        assertEquals(30_000L, timeline!!.getPeriod(0, Timeline.Period()).positionInWindowMs)
        player.removeListener(listener)
        assertTrue(native.listeners.isEmpty())
    }

    @Test fun sourceEndRemainsEndedAndReleaseRejectsFurtherSeeks() {
        val native = Native().apply { position = 70_000; state = Player.STATE_ENDED }
        val player = native.wrap(100_000, 30_000)
        assertEquals(Player.STATE_ENDED, player.playbackState)
        assertNull(player.playerError)
        player.release()
        player.release()
        player.seekTo(50_000)
        assertEquals(1, native.releases)
        assertEquals(0, native.stops)
    }

    private fun info(position: Long) = Player.PositionInfo(null, 0, MediaItem.EMPTY, null, 0,
        position, position, C.INDEX_UNSET, C.INDEX_UNSET)

    private fun shortTimeline(seekable: Boolean = false, windows: Int = 1, offsetUs: Long = 0): Timeline = object : Timeline() {
        override fun getWindowCount() = windows
        override fun getPeriodCount() = 1
        override fun getIndexOfPeriod(uid: Any) = if (uid == "period") 0 else C.INDEX_UNSET
        override fun getUidOfPeriod(periodIndex: Int): Any = "period"
        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window =
            window.set("window", MediaItem.EMPTY, null, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET,
                seekable, true, null, 15_000_000, 20_000_000, 0, 0, offsetUs)
        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
            period.set("period", "period", 0, 20_000_000, 0)
    }

    private class Native {
        var position = 0L
        var buffered = 0L
        var ahead = 0L
        var timeline = Timeline.EMPTY
        var seekable = true
        var seekCommand = true
        var ad = false
        var failSeek = false
        var lastSeek = -1L
        var duration = 20_000L
        var mediaStart = -1L
        var state = Player.STATE_READY
        var stops = 0
        var seeks = 0
        var releases = 0
        val listeners = mutableListOf<Player.Listener>()
        val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { proxy, method, args ->
            when (method.name) {
                "getCurrentPosition", "getContentPosition" -> position
                "getBufferedPosition", "getContentBufferedPosition" -> buffered
                "getTotalBufferedDuration" -> ahead
                "getCurrentTimeline" -> timeline
                "isCurrentMediaItemSeekable" -> seekable
                "isCommandAvailable" -> seekCommand && args!![0] == Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM
                "isPlayingAd" -> ad
                "getDuration", "getContentDuration" -> duration
                "getPlaybackState" -> state
                "getPlayWhenReady" -> true
                "getSeekBackIncrement", "getSeekForwardIncrement" -> 10_000L
                "getCurrentMediaItemIndex" -> 0
                "setMediaItem" -> { mediaStart = args!![1] as Long; null }
                "stop" -> { stops++; state = Player.STATE_IDLE; null }
                "seekTo" -> {
                    seeks++
                    check(!failSeek)
                    lastSeek = args!!.last() as Long
                    position = lastSeek
                    null
                }
                "release" -> { releases++; null }
                "addListener" -> { listeners += args!![0] as Player.Listener; null }
                "removeListener" -> { listeners.remove(args!![0] as Player.Listener); null }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                "toString" -> "FakeExo"
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
        fun wrap(duration: Long, origin: Long) = ExoServerHlsPlayer(player, duration, origin, { true }) {}
    }
}
