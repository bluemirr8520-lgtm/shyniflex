package io.mirr.shynigsy.player.mpv

import org.junit.Assert.*
import org.junit.Test

class MultipartEofTest {
    @Test fun onlyTheEndOfTheWholeTimelineCanComplete() {
        assertFalse(multipartEofIsComplete(600_000, 300_000))
        assertFalse(multipartEofIsComplete(600_000, null))
        assertFalse(multipartEofIsComplete(0, 600_000))
        assertFalse(multipartEofIsComplete(600_000, 598_499))
        assertTrue(multipartEofIsComplete(600_000, 598_500))
        assertTrue(multipartEofIsComplete(600_000, 600_000))
        assertFalse(multipartEofIsComplete(2_000, 1_000))
        assertFalse(multipartEofIsComplete(2_000, 1_979))
        assertTrue(multipartEofIsComplete(2_000, 1_980))
    }
}
