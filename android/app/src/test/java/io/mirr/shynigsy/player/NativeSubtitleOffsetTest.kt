package io.mirr.shynigsy.player

import androidx.media3.exoplayer.Renderer
import io.mirr.shynigsy.player.mpv.mpvSubtitleDelaySeconds
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeSubtitleOffsetTest {
    @Test fun bothEnginesAdvanceWithPositiveOffsetsAndResetWhilePlaying() {
        val calls = mutableListOf<Pair<Long, Long>>()
        val text = Proxy.newProxyInstance(Renderer::class.java.classLoader, arrayOf(Renderer::class.java)) { _, method, args ->
            check(method.name == "render")
            calls += (args[0] as Long) to (args[1] as Long)
            null
        } as Renderer
        val offset = AtomicLong()
        val renderer = SubtitleOffsetRenderer(text, offset)
        for ((ms, expected) in listOf(500L to 4_500_000L, -1_000L to 3_000_000L, 0L to 4_000_000L)) {
            offset.set(ms)
            renderer.render(4_000_000L, 8_000_000L)
            assertEquals(expected to 8_000_000L, calls.last())
            assertEquals(expected.toDouble(), 4_000_000.0 - mpvSubtitleDelaySeconds(ms) * 1_000_000, 0.0)
        }
    }
}
