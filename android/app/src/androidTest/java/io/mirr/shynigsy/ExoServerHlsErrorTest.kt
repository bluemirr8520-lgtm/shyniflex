package io.mirr.shynigsy

import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mirr.shynigsy.player.ExoServerHlsPlayer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy

/** ExoPlaybackException uses Android TextUtils/SystemClock: verify its real Android path here. */
@RunWith(AndroidJUnit4::class)
class ExoServerHlsErrorTest {
    @Test fun truncatedPlaylistReportsAndroidSourceErrorWithoutCompletingOriginal() {
        var nativeState = Player.STATE_READY
        val nativeListeners = mutableListOf<Player.Listener>()
        val native = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { proxy, method, args ->
            when (method.name) {
                "getCurrentPosition", "getContentPosition" -> 5_000L
                "getPlaybackState" -> nativeState
                "addListener" -> { nativeListeners += args!![0] as Player.Listener; null }
                "removeListener" -> { nativeListeners.remove(args!![0] as Player.Listener); null }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                "toString" -> "Synthetic ended conversion"
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
        val player = ExoServerHlsPlayer(native, 100_000, 30_000, { true }) {}
        val states = mutableListOf<Int>()
        val errors = mutableListOf<PlaybackException>()
        val changedErrors = mutableListOf<PlaybackException?>()
        try {
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) { states += playbackState }
                override fun onPlayerError(error: PlaybackException) { errors += error }
                override fun onPlayerErrorChanged(error: PlaybackException?) { changedErrors += error }
            })
            nativeState = Player.STATE_ENDED
            nativeListeners.single().onPlaybackStateChanged(Player.STATE_ENDED)
            assertEquals(listOf(Player.STATE_IDLE), states)
            assertEquals(1, errors.size)
            assertEquals(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, errors.single().errorCode)
            assertEquals(1, changedErrors.size)
            assertSame(errors.single(), changedErrors.single())
            assertSame(errors.single(), player.playerError)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertEquals(35_000L, player.currentPosition)
            assertEquals(100_000L, player.duration)
            nativeListeners.single().onPlaybackStateChanged(Player.STATE_ENDED)
            assertEquals("A repeated native end event must not trigger duplicate recovery", 1, errors.size)
            assertFalse(states.contains(Player.STATE_ENDED))
        } finally { player.release() }
        assertTrue(nativeListeners.isEmpty())
    }
}
