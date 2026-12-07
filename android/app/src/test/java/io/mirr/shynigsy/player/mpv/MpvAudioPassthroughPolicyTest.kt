package io.mirr.shynigsy.player.mpv

import org.junit.Assert.*
import org.junit.Test

class MpvAudioPassthroughPolicyTest {
    private val ac3 = MpvPassthroughCodec.AC3
    private val eac3 = MpvPassthroughCodec.EAC3
    private val dts = MpvPassthroughCodec.DTS
    private val speaker = MpvAudioRoute(1, MpvAudioRouteKind.BUILTIN)
    private val hdmi = MpvAudioRoute(2, MpvAudioRouteKind.DIGITAL, setOf(ac3, eac3, dts))
    private val bluetooth = MpvAudioRoute(3, MpvAudioRouteKind.OTHER, setOf(ac3))
    private fun plan(
        available: List<MpvAudioRoute> = listOf(speaker, hdmi),
        routed: Set<Int>? = setOf(hdmi.id),
        requested: Boolean = true,
        speed: Float = 1f,
        legacyTv: Boolean = false,
    ) = MpvAudioPassthroughPolicy.plan(requested, speed, MpvAudioOutputDevices(available, routed, legacyTv))

    @Test fun disabledPreferenceAndUnknownOutputsAlwaysUsePcm() {
        assertEquals("", plan(requested = false).audioSpdif)
        assertEquals("", plan(routed = emptySet()).audioSpdif)
        assertEquals("", plan(available = emptyList()).audioSpdif)
        assertEquals("", plan(available = listOf(speaker), routed = setOf(speaker.id)).audioSpdif)
    }

    @Test fun advertisesOnlyCodecsSupportedByEverySelectedDigitalOutput() {
        assertEquals("ac3,eac3,dts", plan().audioSpdif)
        val arc = MpvAudioRoute(4, MpvAudioRouteKind.DIGITAL, setOf(ac3, eac3))
        assertEquals("ac3,eac3", plan(listOf(speaker, hdmi, arc), setOf(hdmi.id, arc.id)).audioSpdif)
        assertEquals("", plan(listOf(hdmi.copy(codecs = emptySet()))).audioSpdif)
        assertEquals("", plan(listOf(hdmi, arc.copy(codecs = setOf(MpvPassthroughCodec.TRUEHD))), setOf(2, 4)).audioSpdif)
        val earc = hdmi.copy(codecs = MpvPassthroughCodec.entries.toSet())
        assertEquals("ac3,eac3,dts,dts-hd,truehd", plan(listOf(earc)).audioSpdif)
    }

    @Test fun connectedReceiverDoesNotOverrideSelectedSpeakerOrBluetooth() {
        assertEquals("", plan(routed = setOf(speaker.id)).audioSpdif)
        assertEquals("", plan(listOf(speaker, hdmi, bluetooth), setOf(bluetooth.id)).audioSpdif)
        assertEquals("", plan(listOf(speaker, hdmi), setOf(speaker.id, hdmi.id)).audioSpdif)
        assertEquals("", plan(listOf(hdmi, bluetooth), setOf(hdmi.id, bluetooth.id)).audioSpdif)
        // A connected but unselected headset does not disable an explicitly selected HDMI route.
        assertEquals("ac3,eac3,dts", plan(listOf(speaker, hdmi, bluetooth)).audioSpdif)
    }

    @Test fun removedOrUnreportedSelectedDeviceFallsBackBeforeRouteQuerySettles() {
        assertEquals("", plan(listOf(speaker), setOf(hdmi.id)).audioSpdif)
        assertEquals("", plan(routed = setOf(hdmi.id, 99)).audioSpdif)
    }

    @Test fun legacyRoutingRequiresSingleDigitalTvOutputWithoutCompetingExternalSink() {
        assertEquals("ac3,eac3,dts", plan(routed = null, legacyTv = true).audioSpdif)
        assertEquals("", plan(routed = null, legacyTv = false).audioSpdif)
        assertEquals("", plan(listOf(speaker, hdmi, bluetooth), null, legacyTv = true).audioSpdif)
        assertEquals("", plan(listOf(speaker, hdmi, hdmi.copy(id = 4)), null, legacyTv = true).audioSpdif)
        assertEquals("", plan(listOf(speaker), null, legacyTv = true).audioSpdif)
        // API 33 query failure must not silently become the legacy heuristic.
        assertEquals("", plan(routed = emptySet(), legacyTv = true).audioSpdif)
    }

    @Test fun anyNonNormalSpeedRequiresPcmAndReturningToOneRestoresCapability() {
        for (speed in listOf(0.25f, 0.75f, 1.0001f, 1.25f, 2f, 4f, Float.NaN)) {
            assertEquals("speed=$speed", "", plan(speed = speed).audioSpdif)
        }
        assertEquals("ac3,eac3,dts", plan(speed = 1f).audioSpdif)
    }

    @Test fun nativeFallbackIsNotRetriedUntilCapabilityOrRouteChanges() {
        val operations = mutableListOf<String>()
        val output = MpvAudioPassthroughOutput({ operations += "spdif=$it" }, { operations += "reload" })
        output.apply(plan(), outputActive = false)
        assertEquals(listOf("spdif=ac3,eac3,dts"), operations)
        // libmpv may have rejected passthrough and selected PCM. Do not undo that
        // fallback by resetting the option/reloading on every device poll.
        repeat(3) { output.apply(plan(), outputActive = true) }
        assertEquals(1, operations.size)
        output.apply(plan(listOf(hdmi.copy(id = 4)), setOf(4)), outputActive = true)
        assertEquals(listOf("spdif=ac3,eac3,dts", "reload"), operations)
        output.apply(plan(available = listOf(speaker), routed = setOf(1)), outputActive = true)
        assertEquals(listOf("spdif=ac3,eac3,dts", "reload", "spdif=", "reload"), operations)
        output.apply(plan(requested = false), outputActive = true)
        assertEquals(4, operations.size)
    }
}
