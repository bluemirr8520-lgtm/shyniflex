package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.PlaybackSpec

/** Main-thread ownership: cleanup always names the retired server session, never its reusable client UUID. */
internal class HlsSessionOwnership {
    private val sessions = linkedMapOf<String, PlaybackSpec>()
    private val retired = mutableSetOf<String>()

    fun remember(spec: PlaybackSpec) {
        val id = spec.hlsSessionId?.takeIf { spec.isHlsConversion } ?: return
        if (id !in retired) sessions[id] = spec
    }

    fun retireExcept(vararg retained: PlaybackSpec?): List<PlaybackSpec> {
        val keep = retained.mapNotNull { it?.hlsSessionId }.toSet()
        val removed = sessions.filterKeys { it !in keep }.values.toList()
        removed.forEach { value -> value.hlsSessionId?.let { sessions.remove(it); retired.add(it) } }
        return removed
    }
}
