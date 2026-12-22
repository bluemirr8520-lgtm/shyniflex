package io.mirr.shynigsy.player

import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import io.mirr.shynigsy.R

/** The same Player and video surface stay attached to the Activity in both window sizes. */
internal class MobilePipController(
    private val host: ComponentActivity,
    private val video: View,
    television: Boolean,
    private val player: () -> Player?,
    private val privateVideo: () -> Boolean,
    private val playbackReady: () -> Boolean,
    private val onTransport: (Boolean) -> Unit,
) {
    private val supported = !television && host.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    private val settings = host.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE)
    var automatic = settings.getBoolean("automatic_picture_in_picture", true)
        private set
    private val button = video.findViewById<View>(R.id.player_pip)
    private val command = host.packageName + ".pip." + java.util.UUID.randomUUID()
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != command || !host.isInPictureInPictureMode || !state().canEnter) return
            onTransport(intent.getBooleanExtra("play", false))
            refresh()
        }
    }
    private var receiverRegistered = false
    private var pendingEntry = false
    private var leavingForPicker = false
    private var dialogShowing = false
    // A dialog takes input focus while the Activity stays resumed. Wait for
    // the normal focus change of a Home gesture to become a pause first.
    private val checkDialog = Runnable {
        if (!closed && !pendingEntry && !host.hasWindowFocus() && !host.isInPictureInPictureMode &&
            host.lifecycle.currentState == Lifecycle.State.RESUMED) {
            dialogShowing = true
            refresh()
        }
    }
    private var closed = false
    private var last: Params? = null
    private var bounds: Rect? = null
    private data class Params(val auto: Boolean, val playing: Boolean, val controls: Boolean,
        val aspect: Int, val source: Rect?)

    val available get() = supported && !privateVideo() &&
        host.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0
    val keepPlayingOnPause get() = supported && (host.isInPictureInPictureMode || pendingEntry ||
        (Build.VERSION.SDK_INT >= 31 && last?.auto == true && state().autoEnter))

    init {
        if (supported) {
            button.setOnClickListener { enter(manual = true) }
            video.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateBounds() }
            updateBounds()
        }
    }

    private fun state(): MobilePipState {
        val active = player()
        return MobilePipState(supported, !available, !closed && !host.isFinishing && !host.isDestroyed &&
            playbackReady() && active != null && active.playerError == null &&
            (active.playbackState == Player.STATE_READY || active.playbackState == Player.STATE_BUFFERING),
            active?.playWhenReady == true, automatic && !dialogShowing, leavingForPicker)
    }

    fun toggleAutomatic() {
        automatic = !automatic
        settings.edit().putBoolean("automatic_picture_in_picture", automatic).apply()
        refresh()
    }

    private fun updateBounds() {
        if (closed || host.isInPictureInPictureMode) return
        bounds = Rect().takeIf { video.getGlobalVisibleRect(it) && !it.isEmpty }
        refresh()
    }

    private fun transport(playing: Boolean): RemoteAction {
        val label = if (playing) "일시정지" else "재생"
        val icon = if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play
        val intent = Intent(command).setPackage(host.packageName).putExtra("play", !playing)
        val action = PendingIntent.getBroadcast(host, if (playing) 1 else 2, intent, PendingIntent.FLAG_IMMUTABLE)
        return RemoteAction(Icon.createWithResource(host, icon), label, label, action)
    }

    private fun params(s: MobilePipState): Params {
        val active = player()
        val size = active?.videoSize
        val fallback = if (active != null && (size == null || size.width <= 0 || size.height <= 0))
            exoPictureAspectRatio(active.currentTracks) else null
        val aspect = pipAspectThousandths(size?.width ?: 0, size?.height ?: 0,
            size?.pixelWidthHeightRatio ?: 1f, fallback)
        val source = bounds?.let { rect ->
            // Fit the transition to the video, excluding the black bars on wide phones.
            val w = minOf(rect.width(), (rect.height() * (aspect / 1000f)).toInt()).coerceAtLeast(1)
            val h = minOf(rect.height(), (rect.width() * (1000f / aspect)).toInt()).coerceAtLeast(1)
            val x = rect.left + (rect.width() - w) / 2
            val y = rect.top + (rect.height() - h) / 2
            Rect(x, y, x + w, y + h)
        }
        return Params(s.autoEnter, s.playRequested, s.canEnter, aspect, source)
    }

    private fun build(p: Params) = PictureInPictureParams.Builder().apply {
        setAspectRatio(Rational(p.aspect, 1000))
        p.source?.let { setSourceRectHint(it) }
        setActions(if (p.controls) listOf(transport(p.playing)) else emptyList())
        if (Build.VERSION.SDK_INT >= 31) setAutoEnterEnabled(p.auto)
    }.build()

    fun refresh() {
        if (!supported || closed || host.isDestroyed || host.isFinishing) return
        val s = state()
        button.visibility = if (s.available) View.VISIBLE else View.GONE
        button.isEnabled = s.canEnter
        if (!s.canEnter && last == null) return
        val p = params(s)
        if (p == last) return
        try {
            host.setPictureInPictureParams(build(p))
            last = p
        } catch (_: RuntimeException) {
            // OEMs can report PiP support even when their window manager refuses it.
            last = null
        }
    }

    private fun enter(manual: Boolean) {
        if (closed || pendingEntry || host.isInPictureInPictureMode) return
        val s = state()
        if (!s.canEnter || !manual && !s.autoEnter) return
        pendingEntry = true
        val entered = try { host.enterPictureInPictureMode(build(params(s))) }
            catch (_: RuntimeException) { false }
        if (!entered) {
            pendingEntry = false
            if (manual) Toast.makeText(host, "작은 창을 열 수 없습니다. 앱 정보에서 화면 속 화면 허용을 확인해 주세요.",
                Toast.LENGTH_LONG).show()
        }
    }

    fun onFocusChanged(hasFocus: Boolean) {
        if (!supported || closed) return
        video.removeCallbacks(checkDialog)
        if (hasFocus) {
            dialogShowing = false
            refresh()
        } else if (!host.isInPictureInPictureMode) video.postDelayed(checkDialog, 350)
    }

    fun onLeaveHint() {
        if (supported && Build.VERSION.SDK_INT < 31) enter(manual = false)
    }

    fun onModeChanged(inPip: Boolean) {
        pendingEntry = false
        if (inPip && !receiverRegistered && supported && !closed) {
            ContextCompat.registerReceiver(host, receiver, IntentFilter(command), ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        } else if (!inPip) {
            unregister()
            updateBounds()
        }
        refresh()
    }

    /** Opening an Android subtitle/font picker is not the user leaving to watch in PiP. */
    fun openPicker(launch: () -> Unit) {
        leavingForPicker = true
        refresh()
        try { launch() } catch (failure: Exception) {
            onResume()
            throw failure
        }
    }

    fun onResume() {
        pendingEntry = false
        leavingForPicker = false
        refresh()
    }

    private fun unregister() {
        if (receiverRegistered) {
            host.unregisterReceiver(receiver)
            receiverRegistered = false
        }
    }

    fun close() {
        closed = true
        video.removeCallbacks(checkDialog)
        unregister()
    }
}
