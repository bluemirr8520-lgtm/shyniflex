package io.mirr.shynigsy.data

import java.text.Normalizer
import java.util.Locale

data class LibraryTitleIndexEntry(val key: String, val label: String, val offset: Int, val count: Int? = null)
data class LibraryTitleIndexState(
    val entries: List<LibraryTitleIndexEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
)

internal val libraryTitleIndexLabels = listOf("0–9", "ㄱ", "ㄴ", "ㄷ", "ㄹ", "ㅁ", "ㅂ", "ㅅ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ") +
    ('A'..'Z').map(Char::toString) + "#"

private val choseongLabels = listOf("ㄱ", "ㄱ", "ㄴ", "ㄷ", "ㄷ", "ㄹ", "ㅁ", "ㅂ", "ㅂ", "ㅅ", "ㅅ", "ㅇ", "ㅈ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ")

/** Use the displayed title; punctuation, accents and compatibility forms do not split a section. */
internal fun titleIndexLabel(title: String): String {
    val normalized = Normalizer.normalize(title, Normalizer.Form.NFKD).uppercase(Locale.ROOT)
    val first = normalized.codePoints().filter { Character.isLetterOrDigit(it) }.findFirst().orElse(-1)
    return when {
        first in 0x1100..0x1112 -> choseongLabels[first - 0x1100]
        first in 'A'.code..'Z'.code -> first.toChar().toString()
        first >= 0 && Character.isDigit(first) -> "0–9"
        else -> "#"
    }
}

/** Offsets refer to this exact authorized, sorted catalog, including rows not yet drawn. */
internal fun libraryTitleIndexEntries(items: List<MediaItem>): List<LibraryTitleIndexEntry> {
    val positions = LinkedHashMap<String, Int>()
    val counts = HashMap<String, Int>()
    items.forEachIndexed { index, item ->
        val label = titleIndexLabel(item.title)
        positions.putIfAbsent(label, index)
        counts[label] = (counts[label] ?: 0) + 1
    }
    return libraryTitleIndexLabels.mapNotNull { label ->
        positions[label]?.let { LibraryTitleIndexEntry(label, label, it, counts[label]) }
    }
}
