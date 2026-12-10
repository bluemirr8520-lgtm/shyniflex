package io.mirr.shynigsy.data

/** Names are shared by automatic completion, manual completion and the collection settings UI. */
data class WatchedCollectionSettings(
    val defaultName: String = "KILL",
    val specialName: String = "123",
) {
    fun normalizedOrNull(): WatchedCollectionSettings? {
        val normal = normalizeCollectionName(defaultName) ?: return null
        val special = normalizeCollectionName(specialName) ?: return null
        return copy(defaultName = normal, specialName = special)
    }
}

internal const val DefaultCollectionNameKey = "watched_collection_default_name"
internal const val SpecialCollectionNameKey = "watched_collection_special_name"

/** Keep punctuation and Unicode names intact; never silently remove control characters. */
internal fun normalizeCollectionName(value: String): String? {
    if (value.any { it.isISOControl() } ||
        value.codePoints().anyMatch { it in 0xD800..0xDFFF }) return null
    val name = value.trim()
    return name.takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= 100 }
}

internal fun readWatchedCollectionSettings(read: (String) -> String?): WatchedCollectionSettings {
    val defaults = WatchedCollectionSettings()
    return WatchedCollectionSettings(
        defaultName = read(DefaultCollectionNameKey)?.let(::normalizeCollectionName) ?: defaults.defaultName,
        specialName = read(SpecialCollectionNameKey)?.let(::normalizeCollectionName) ?: defaults.specialName,
    )
}

