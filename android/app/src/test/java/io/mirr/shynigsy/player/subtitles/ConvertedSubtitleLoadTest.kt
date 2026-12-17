package io.mirr.shynigsy.player.subtitles

import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.SubtitleTrack
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ConvertedSubtitleLoadTest {
    @Test fun seekJoinsOneExtractionAndNeverReusesItAfterPartOrGrantChanges() = runBlocking {
        val load = ConvertedSubtitleLoad()
        val owner = SubtitleOverlayOwner("https://test.invalid", "A", 1, 2, 3, 4, "session")
        val track = SubtitleTrack(9, "ko", "https://test.invalid/subtitles/track/9.vtt?ticket=one", source = "external")
        val source = PlaybackSpec("title", "https://test.invalid/transcode/3?mode=video",
            itemId = 2, libraryId = 1, partId = 3, sessionId = "session", progressToken = "source",
            sourceItem = MediaItem(2, 1, "title", "movie"), subtitles = listOf(track), conversionHeight = 480)
        val fresh = track.copy(url = track.url.replace("one", "two"))
        val seek = source.copy(subtitles = listOf(fresh), streamStartPositionMs = 88_000)
        var reads = 0
        val extract = suspend { reads++; SubtitleTimeline(emptyList()) }
        val first = load.request(this, owner, source, track, extract)!!
        assertSame(first, load.request(this, owner, seek, fresh, extract))
        first.await()
        assertSame(first, load.request(this, owner, seek, fresh, extract))
        assertEquals(1, reads)
        assertNotSame(first, load.request(this, owner.copy(part = 4), seek.copy(partId = 4), fresh, extract))
        assertNotSame(first, load.request(this, owner, seek.copy(progressToken = "new"), fresh, extract))
        assertNull(load.request(this, owner, seek, track, extract))
        load.clear()
    }
}
