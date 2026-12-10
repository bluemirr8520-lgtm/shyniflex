package io.mirr.shynigsy.data

import android.content.Context
import io.mirr.shynigsy.player.PlaybackCompletionSignals

/** Ownership is scoped to the exact server/account, without persisting credentials. */
internal class PlexCollectionOwnership(context: Context) {
    private val preferences = context.getSharedPreferences("plex_collection_ownership", Context.MODE_PRIVATE)

    fun read(server: String, token: String): Boolean? {
        val key = PlaybackCompletionSignals.scope(server, token) ?: return null
        return if (preferences.contains(key)) preferences.getBoolean(key, false) else null
    }

    fun save(server: String, token: String, owned: Boolean?) {
        val key = PlaybackCompletionSignals.scope(server, token) ?: return
        preferences.edit().apply {
            if (owned == null) remove(key) else putBoolean(key, owned)
        }.apply()
    }
}
