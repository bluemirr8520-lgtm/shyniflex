package io.mirr.shynigsy.data

import org.junit.Assert.*
import org.junit.Test

class LibraryTitleIndexTest {
    @Test fun koreanSyllablesAndDoubleConsonantsUseBasicInitials() {
        assertEquals("ㄱ", titleIndexLabel("구가의 서"))
        assertEquals("ㄱ", titleIndexLabel("꿀알바"))
        assertEquals("ㄷ", titleIndexLabel("떨리는 순간"))
        assertEquals("ㅈ", titleIndexLabel("짜장면"))
        assertEquals("ㅎ", titleIndexLabel("하늘"))
        assertEquals("ㄴ", titleIndexLabel("나의 이야기"))
    }

    @Test fun latinAccentsWidthAndPunctuationDoNotCreateDuplicateSections() {
        assertEquals("E", titleIndexLabel("  ‘Éclair’"))
        assertEquals("A", titleIndexLabel("[Ａlpha]"))
        assertEquals("B", titleIndexLabel("🎬 beta"))
        assertEquals("0–9", titleIndexLabel("100일의 거짓말"))
        assertEquals("#", titleIndexLabel("東京"))
        assertEquals("#", titleIndexLabel("..."))
    }

    @Test fun indexReachesUnloadedRowsAndRetainsTheExactCatalogOffset() {
        val items = (0 until 130).map { MediaItem(it + 1, 2, if (it < 100) "가 $it" else "나 $it", "movie") }
        val entries = libraryTitleIndexEntries(items)
        assertEquals(0, entries.single { it.key == "ㄱ" }.offset)
        assertEquals(100, entries.single { it.key == "ㄴ" }.offset)
        assertEquals(30, entries.single { it.key == "ㄴ" }.count)
        assertEquals(items[100].id, items[entries.single { it.key == "ㄴ" }.offset].id)
    }

    @Test fun emptyCatalogHasNoInventedTargets() {
        assertTrue(libraryTitleIndexEntries(emptyList()).isEmpty())
    }
}
