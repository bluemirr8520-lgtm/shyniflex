package io.mirr.shynigsy.data

import android.content.Context
import android.content.SharedPreferences

/** These device-local names are read only when a later watched action updates Plex. */
internal class WatchedCollectionStore(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE))

    fun read(): WatchedCollectionSettings = readWatchedCollectionSettings { key ->
        runCatching { preferences.getString(key, null) }.getOrNull()
    }

    /** Both validated names form one preference transaction; saving never contacts Plex. */
    fun save(value: WatchedCollectionSettings): WatchedCollectionSettings {
        val normalized = requireNotNull(value.normalizedOrNull()) {
            "컬렉션명은 줄바꿈 없이 1~100자로 입력해 주세요."
        }
        check(preferences.edit()
            .putString(DefaultCollectionNameKey, normalized.defaultName)
            .putString(SpecialCollectionNameKey, normalized.specialName)
            .commit()) { "컬렉션 이름 설정을 저장하지 못했습니다. 다시 시도해 주세요." }
        return normalized
    }
}
