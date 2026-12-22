package io.mirr.shynigsy

import android.app.Activity
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Each window owns a token, never an Activity reference. Late stops cannot clear a newer window. */
internal class PipPlaybackWindows {
    private val owners = mutableSetOf<Any>()
    private val visible = MutableStateFlow(false)
    val active = visible.asStateFlow()

    fun update(owner: Any, inPip: Boolean) {
        if (inPip) owners.add(owner) else owners.remove(owner)
        visible.value = owners.isNotEmpty()
    }
}

/** A launcher can be resumed in its own task while the player remains in the floating window. */
internal object PlaybackPipState {
    private val windows = PipPlaybackWindows()
    val active = windows.active

    fun track(activity: ComponentActivity) {
        val token = Any()
        fun report(inPip: Boolean) {
            windows.update(token, inPip)
            (activity.application as? ShyniflexApplication)?.updateSpoilerLock()
        }
        val listener = Consumer<PictureInPictureModeChangedInfo> { report(it.isInPictureInPictureMode) }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                activity.addOnPictureInPictureModeChangedListener(listener)
                report(activity.isInPictureInPictureMode)
            }

            override fun onStop(owner: LifecycleOwner) {
                activity.removeOnPictureInPictureModeChangedListener(listener)
                windows.update(token, false)
            }
        })
    }

    fun blockSecondPlayer(activity: Activity): Boolean {
        if (!active.value) return false
        Toast.makeText(activity, "다른 영상을 재생하려면 작은 재생 창을 먼저 닫아 주세요.", Toast.LENGTH_SHORT).show()
        return true
    }
}
