package io.mirr.shynigsy.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultipartEdlTest {
    @Test fun preservesOrderAndEscapesDelimitersByUtf8ByteLength() {
        val first = "https://example.test/a,b;한글.mkv?x=1"
        val second = "https://example.test/part2.mkv"
        assertEquals("edl://!no_chapters;%${first.toByteArray(Charsets.UTF_8).size}%$first,length=1.5;%${second.toByteArray(Charsets.UTF_8).size}%$second,length=2",
            multipartEdl(listOf(first, second), listOf(1500, 2000)))
        assertTrue(runCatching { multipartEdl(listOf(first), listOf(1500)) }.isFailure)
        assertTrue(runCatching { multipartEdl(listOf(first, second), listOf(0, 1000)) }.isFailure)
    }
}
