package io.mirr.shynigsy.player.mpv

/** Codecs supported by the bundled libmpv SPDIF decoder, in a stable option order. */
internal enum class MpvPassthroughCodec(val option: String) {
    AC3("ac3"), EAC3("eac3"), DTS("dts"), DTS_HD("dts-hd"), TRUEHD("truehd"),
}

internal enum class MpvAudioRouteKind { DIGITAL, BUILTIN, OTHER }

internal data class MpvAudioRoute(
    val id: Int,
    val kind: MpvAudioRouteKind,
    val codecs: Set<MpvPassthroughCodec> = emptySet(),
)

internal data class MpvAudioOutputDevices(
    val available: List<MpvAudioRoute> = emptyList(),
    // null means the OS has no public media-routing query; empty means unknown/no route.
    val routedIds: Set<Int>? = emptySet(),
    val legacyTelevision: Boolean = false,
)

internal data class MpvAudioPassthroughPlan(
    val audioSpdif: String = "",
    val deviceIds: Set<Int> = emptySet(),
)

internal object MpvAudioPassthroughPolicy {
    fun plan(requested: Boolean, speed: Float, outputs: MpvAudioOutputDevices): MpvAudioPassthroughPlan {
        if (!requested || speed != 1f) return MpvAudioPassthroughPlan()
        val routes = if (outputs.routedIds != null) {
            if (outputs.routedIds.isEmpty()) return MpvAudioPassthroughPlan()
            val selected = outputs.available.filter { it.id in outputs.routedIds }
            // A stale/removed device or a duplicated speaker/Bluetooth route is not safe.
            if (selected.size != outputs.routedIds.size) return MpvAudioPassthroughPlan()
            selected
        } else {
            // Before API 33 getDevices lists connected devices, not the media route.
            // Only infer a TV's single digital output, with no competing external sink.
            if (!outputs.legacyTelevision || outputs.available.any { it.kind == MpvAudioRouteKind.OTHER }) {
                return MpvAudioPassthroughPlan()
            }
            outputs.available.filter { it.kind == MpvAudioRouteKind.DIGITAL }
                .takeIf { it.size == 1 } ?: return MpvAudioPassthroughPlan()
        }
        if (routes.isEmpty() || routes.any { it.kind != MpvAudioRouteKind.DIGITAL }) return MpvAudioPassthroughPlan()
        val codecs = MpvPassthroughCodec.entries.filter { codec -> routes.all { codec in it.codecs } }
        if (codecs.isEmpty()) return MpvAudioPassthroughPlan()
        return MpvAudioPassthroughPlan(codecs.joinToString(",") { it.option }, routes.map { it.id }.toSet())
    }
}

/** Avoid restarting a failed native passthrough attempt on every capability poll. */
internal class MpvAudioPassthroughOutput(
    private val setAudioSpdif: (String) -> Unit,
    private val reloadAudioOutput: () -> Unit,
) {
    private var configured = MpvAudioPassthroughPlan()

    fun apply(plan: MpvAudioPassthroughPlan, outputActive: Boolean) {
        val previous = configured
        if (previous == plan) return
        if (previous.audioSpdif != plan.audioSpdif) {
            // The pinned runtime marks audio-spdif UPDATE_AD: changing the property
            // reinitializes the decoder and retains its native PCM fallback.
            setAudioSpdif(plan.audioSpdif)
        }
        configured = plan
        if (outputActive && previous.deviceIds != plan.deviceIds &&
            (previous.audioSpdif.isNotEmpty() || plan.audioSpdif.isNotEmpty())) {
            // A new sink may advertise the same codecs. Reopen the old AudioTrack too.
            reloadAudioOutput()
        }
    }
}
