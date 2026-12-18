package io.mirr.shynigsy.player

import android.content.Context
import io.mirr.shynigsy.player.mpv.MpvPlaybackProfile
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Overlap one-time library loading with an explicit Play request. The activity
 * retains exclusive ownership of the engine, native handle, surfaces and audio. */
internal fun warmSelectedEngine(scope: CoroutineScope, context: Context) {
    val app = context.applicationContext
    scope.launch(Dispatchers.IO) {
        try {
            val saved = app.getSharedPreferences("gsy_settings", Context.MODE_PRIVATE).getString("playback_engine", null)
            when (PlaybackEnginePreference.fromKey(saved)) {
                PlaybackEnginePreference.MPV -> {
                    MPVLib.preloadLibraries()
                    MpvPlaybackProfile.preloadDecoderCapabilities()
                }
                PlaybackEnginePreference.EXO -> ExoPlaybackHttpTransport.client
            }
        } catch (_: LinkageError) {
            // NativePlayerActivity owns user-facing errors and explicit engine selection.
        } catch (_: RuntimeException) {
            // An unavailable optional warmup must not cancel the request.
        }
    }
}
