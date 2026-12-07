package io.mirr.shynigsy.player.mpv

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaRouter
import android.os.Build
import android.os.Handler

/** Reads advertised formats without opening a probe AudioTrack or forcing an output device. */
internal class MpvAudioOutputMonitor(
    private val context: Context,
    private val audio: AudioManager,
    private val handler: Handler,
    private val onChanged: () -> Unit,
) : AutoCloseable {
    private val router = try {
        context.getSystemService(Context.MEDIA_ROUTER_SERVICE) as? MediaRouter
    } catch (_: RuntimeException) { null }
    private var devicesRegistered = false
    private var routesRegistered = false
    private var closed = false
    private val settled = Runnable { if (!closed) onChanged() }
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = changed()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = changed()
    }
    private val routeCallback = object : MediaRouter.SimpleCallback() {
        override fun onRouteSelected(router: MediaRouter, type: Int, info: MediaRouter.RouteInfo) = changed()
        override fun onRouteUnselected(router: MediaRouter, type: Int, info: MediaRouter.RouteInfo) = changed()
        override fun onRouteChanged(router: MediaRouter, info: MediaRouter.RouteInfo) = changed()
    }

    fun start() {
        check(!closed)
        if (!devicesRegistered) {
            try {
                audio.registerAudioDeviceCallback(deviceCallback, handler)
                devicesRegistered = true
            } catch (_: RuntimeException) {
                // Capability polling still works if a vendor rejects the callback.
            }
        }
        if (!routesRegistered && router != null) {
            try {
                router.addCallback(MediaRouter.ROUTE_TYPE_LIVE_AUDIO, routeCallback, MediaRouter.CALLBACK_FLAG_UNFILTERED_EVENTS)
                routesRegistered = true
            } catch (_: RuntimeException) {
                // Do not make the optional route monitor a playback requirement.
            }
        }
    }

    fun snapshot(): MpvAudioOutputDevices = try {
        val available = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }.map { device ->
            val kind = when (device.type) {
                AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC,
                AudioDeviceInfo.TYPE_LINE_DIGITAL -> MpvAudioRouteKind.DIGITAL
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> MpvAudioRouteKind.BUILTIN
                else -> MpvAudioRouteKind.OTHER
            }
            MpvAudioRoute(device.id, kind, device.encodings.asSequence().mapNotNull { encoding ->
                when (encoding) {
                    AudioFormat.ENCODING_AC3 -> MpvPassthroughCodec.AC3
                    AudioFormat.ENCODING_E_AC3, AudioFormat.ENCODING_E_AC3_JOC -> MpvPassthroughCodec.EAC3
                    AudioFormat.ENCODING_DTS -> MpvPassthroughCodec.DTS
                    AudioFormat.ENCODING_DTS_HD -> MpvPassthroughCodec.DTS_HD
                    AudioFormat.ENCODING_DOLBY_TRUEHD -> MpvPassthroughCodec.TRUEHD
                    else -> null
                }
            }.toSet())
        }
        val routed = if (Build.VERSION.SDK_INT >= 33) {
            // Query both media roles used by libmpv. If the routes disagree, the
            // policy intersects them and rejects any speaker/headset route.
            val roles = listOf(AudioAttributes.CONTENT_TYPE_MOVIE, AudioAttributes.CONTENT_TYPE_MUSIC).map { content ->
                audio.getAudioDevicesForAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(content).build())
            }
            if (roles.any { it.isEmpty() }) emptySet() else roles.flatten().map { it.id }.toSet()
        } else null
        MpvAudioOutputDevices(available, routed,
            legacyTelevision = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEVISION))
    } catch (_: RuntimeException) {
        // Vendor audio services can reject a capability query; unknown means PCM.
        MpvAudioOutputDevices()
    }

    private fun changed() {
        if (closed) return
        onChanged()
        // Some devices publish their new route just after the connection callback.
        handler.removeCallbacks(settled)
        handler.postDelayed(settled, 500)
    }

    override fun close() {
        closed = true
        handler.removeCallbacks(settled)
        if (devicesRegistered) {
            try { audio.unregisterAudioDeviceCallback(deviceCallback) }
            catch (_: RuntimeException) { /* Closed callbacks already ignore notifications. */ }
            finally { devicesRegistered = false }
        }
        if (routesRegistered) {
            try { router?.removeCallback(routeCallback) }
            catch (_: RuntimeException) { /* Continue player/JNI cleanup after vendor failure. */ }
            finally { routesRegistered = false }
        }
    }
}
