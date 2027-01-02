package io.mirr.shynigsy.player.mpv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.SurfaceTexture
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import `is`.xyz.mpv.MPVLib
import io.mirr.shynigsy.data.SubtitleTrack
import io.mirr.shynigsy.player.BundledShaderCatalog
import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.SpatialLoadMode
import io.mirr.shynigsy.player.SpatialLoadPolicy
import io.mirr.shynigsy.player.HdrMidtones
import io.mirr.shynigsy.player.mpvSelectedEmbeddedTextMatches
import io.mirr.shynigsy.player.LiveSubripHandoff
import io.mirr.shynigsy.player.selectedLiveSubrip
import io.mirr.shynigsy.player.subtitles.ManualSubtitleCue
import java.io.File
import java.util.Locale

/** Media3 controls and gestures backed entirely by the bundled libmpv decoder. */
@UnstableApi
class MpvPlayer(
    context: Context,
    headers: Map<String, String> = emptyMap(),
    preferSoftwareDecode: Boolean = false,
    serverConversion: Boolean = false,
    sourceDurationMs: Long = 0,
    hlsStreamStartPositionMs: Long? = null,
    cloudDirect: Boolean = false,
    passthroughEnabled: Boolean = false,
) :
    SimpleBasePlayer(Looper.getMainLooper()), MPVLib.EventObserver,
    SurfaceHolder.Callback, TextureView.SurfaceTextureListener {

    private val app = context.applicationContext
    private val playbackProfile = MpvPlaybackProfile.forDevice(app, preferSoftwareDecode)
    val isServerConverted: Boolean = serverConversion || hlsStreamStartPositionMs != null
    private val conversionTimeline = if (serverConversion && hlsStreamStartPositionMs == null) ServerConversionTimeline(sourceDurationMs) else null
    private val hlsTimeline = hlsStreamStartPositionMs?.let { ServerHlsTimeline(sourceDurationMs, it) }
    var mayRequestHlsSeek: (() -> Boolean)? = null
    var onHlsSeekRequested: ((Long) -> Unit)? = null
    private val originalDuration = MpvSourceDuration(sourceDurationMs)
    private val main = Handler(Looper.getMainLooper())
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioPassthroughRequested = passthroughEnabled
    private val audioPassthroughOutput = MpvAudioPassthroughOutput(
        setAudioSpdif = { MPVLib.setPropertyString("audio-spdif", it) },
        reloadAudioOutput = { MPVLib.command(arrayOf("ao-reload")) },
    )
    private val audioOutputMonitor = MpvAudioOutputMonitor(app, audio, main) { refreshAudioPassthrough() }
    private val requestHeaders = headers.toMap().also { values ->
        values.forEach { (name, value) ->
            require(name.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) && value.none { it == '\r' || it == '\n' || it == '\u0000' }) { "Invalid playback HTTP header" }
        }
    }
    private var alive = false
    private var released = false
    private var loaded = false
    private var loading = false
    private var requestedPlay = false
    private var playReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
    private var status = Player.STATE_IDLE
    private var failure: PlaybackException? = null
    private var item: MediaItem? = null
    private var itemUid = Any()
    private var positionMs = 0L
    private var positionUpdatedAt = SystemClock.elapsedRealtime()
    private var durationMs = C.TIME_UNSET
    private var bufferedMs = 0L
    private var pendingStartMs = 0L
    private var nativePaused = true
    private val readiness = MpvPlaybackReadiness()
    private val rebufferPolicy = MpvRebufferPolicy(playbackProfile.cacheSeconds, playbackProfile.forwardCacheMiB)
    private var seekable = false
    private var playback = PlaybackParameters.DEFAULT
    private var selection = TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT
    private var audioAttributes = AudioAttributes.DEFAULT
    private var gain = 1f
    private var ducked = false
    private var video = VideoSize.UNKNOWN
    private var decodedSdrVideo: MpvSpatialVideo? = null
    private var spatialMode = SpatialLoadMode.FULL
    private val startupBudget by lazy { SpatialLoadPolicy.forDevice(app) }
    private var tracks = Tracks.EMPTY
    private var nativeTracks = emptyList<MpvNativeTrack>()
    private var cues = CueGroup.EMPTY_TIME_ZERO
    private var surfaceSize = Size.ZERO
    private var configuredVideoLayout: Triple<Boolean, Boolean, Float>? = null
    private var configuredPictureSettings = PictureSettings()
    private var configuredHdrSettings = PictureSettings()
    private var pictureSignal = MpvPictureSignal.PENDING
    private var hdrPictureRejected = false
    private var currentMidtoneProfile: HdrMidtones.Profile? = null
    private var nextHdrPreviewMs = 0L
    private var appliedEqualizer: PictureSettings? = null
    private var nextSharpnessPreviewMs = 0L
    private var nextDeviceColorPreviewMs = 0L
    private val previewPicture = Runnable { applyPictureSettings() }
    private val shaderChain = MpvShaderChain(
        directory = File(app.filesDir, MPV_SHADER_CACHE_DIR),
        lookup = { BundledShaderCatalog.from(app).find(it)?.assetPaths.orEmpty() },
        openAsset = { app.assets.open(it) },
        capabilities = { mpvShaderGpu },
        post = { action -> dispatch(action) },
        setPaths = ::setShaderPaths,
        unavailable = { onLibraryShaderUnavailable?.invoke(it) },
        noiseUnavailable = { onDarkNoiseUnavailable?.invoke() },
        deviceColorUnavailable = { onDeviceColorUnavailable?.invoke() },
        midtonesUnavailable = ::rejectMidtones,
        hdrPictureUnavailable = ::rejectHdrPicture,
    )
    private val shaderLogObserver = object : MPVLib.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            if (!prefix.startsWith("vo/gpu") || level !in 1..MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR) return
            mpvShaderFailure(text)?.let(shaderChain::rendererFailed)
        }
    }
    private var firstFrame = false
    private var nativeFirstFrameSeen = false
    private var stopRequested = false
    private var startObserved = false
    private var output: Any? = null
    private var holder: SurfaceHolder? = null
    private var texture: TextureView? = null
    private var surfaceAttached = false
    internal var allowHdrMidtones = true
    internal val activeHdrMidtones get() = shaderChain.activeHdrMidtones
    internal val activeHdrPicture get() = shaderChain.activeHdrPicture

    internal fun supportsHdrPicture(): Boolean = alive && !released && loaded && pictureSignal.hdr
    internal fun blocksPictureControls(): Boolean = item?.localConfiguration?.drmConfiguration != null ||
        supportsHdrPicture() && hdrPictureRejected

    private val hdrPreview = MpvHdrPreview(
        clock = SystemClock::uptimeMillis,
        schedule = { task, at -> main.postAtTime(task, at) },
        cancel = { main.removeCallbacks(it) },
        install = {
            currentMidtoneProfile = it
            updateHdrEffects()
        },
    )
    internal val automaticHdrMidtones: HdrMidtones.Profile? get() = hdrPreview.automatic
    internal val manualSdrBlocked: Boolean
        get() = alive && !released && mpvManualSdrBlocked(loaded,
            item?.localConfiguration?.drmConfiguration != null, MPVLib::getPropertyString)

    /** Only replace the OUTPUT hook. mpv redraws paused video when glsl-shaders changes. */
    internal fun setHdrMidtonePercent(percent: Int?) {
        if (!released) hdrPreview.adjust(percent)
    }

    private var midtonesRejected = false
    private val hdrDropGuard = MpvHdrDropGuard()
    private val hdrDisplayListener = MpvHdrDisplayListener(app, main, ::onHdrDisplayChanged)
    private val onDirectLayout = View.OnLayoutChangeListener { view, l, t, r, b, oldL, oldT, oldR, oldB ->
        if (output === view && alive && !released && loaded && wantsDirectHostFit &&
            (r - l != oldR - oldL || b - t != oldB - oldT)) updateHdrOutput()
    }
    private var redrawPausedDirectSurface = false
    private val hdrOutput = MpvHdrOutput({ MPVLib.getPropertyString(it) }) { name, value ->
        MPVLib.setPropertyString(name, value)
        MPVLib.getPropertyString(name) == value
    }
    private val directHdr = MpvDirectHdrOutput(playbackProfile.hardwareDecoder,
        { name, value -> MPVLib.setPropertyString(name, value) }, { hdrOutput.reset(false) })
    private val hdrTransition = MpvHdrTransition()
    private val verifyHdrWindow: Runnable = Runnable {
        if (alive && !released && surfaceAttached && directHdr.active &&
            (MPVLib.getPropertyString("current-vo") != "mediacodec_embed" ||
                MPVLib.getPropertyString("hwdec-current") != "mediacodec" ||
                MPVLib.getPropertyBoolean("vo-configured") != true)) {
            leaveDirectHdr(attached = true, failed = true)
            updateHdrOutput()
        } else if (alive && !released && surfaceAttached && hdrOutput.active &&
            (MPVLib.getPropertyString("current-vo") != "gpu" ||
                MPVLib.getPropertyBoolean("vo-configured") != true)) {
            clearMidtones()
            hdrOutput.fallback(true)
            rejectMidtones()
        } else if (alive && !released && surfaceAttached && hdrOutput.active && !midtonesRejected) {
            if (mpvMidtoneOutput(MPVLib::getPropertyString)) updateHdrOutput() else rejectMidtones()
        }
    }
    private var ownedSurface: Surface? = null
    private var focused = false
    private var focusSuppressed = false
    private var resumeAfterFocus = false
    private var handleFocus = true
    private var receiverRegistered = false
    private var sourceUrl: String? = null
    @Volatile private var loadGeneration = 0
    private var expectedNativePath: String? = null
    private val eofState = MpvEofState()
    private var cachedHlsSeek: MpvCachedHlsSeek? = null
    private val cachedHlsTimeout = Runnable {
        if (alive && !released && retryCachedHlsSeek()) invalidateState()
    }
    private var stateUpdatePosted = false
    private val stateUpdate = Runnable {
        stateUpdatePosted = false
        if (alive && !released) invalidateState()
    }
    private val eofCheck = object : Runnable {
        override fun run() {
            if (!alive || released || !loaded || stopRequested || status == Player.STATE_ENDED) return
            // A property update may be coalesced or lost on event-queue overflow.
            // MPV's keep-open EOF flag is authoritative; position alone is not.
            if (reconcileNativeEof()) invalidateState()
            if (status == Player.STATE_ENDED || recoverStalledHdrOutput()) return
            if (activeHdrPicture || activeHdrMidtones && !midtonesRejected) monitorHdrDrops()
            updateRebufferWait()
            // Covers routing-policy changes that do not add/remove a device.
            if (audioPassthroughRequested) refreshAudioPassthrough()
            if (loaded && status != Player.STATE_ENDED) main.postDelayed(this, 1_000)
        }
    }

    var onNativeSubtitleText: ((String) -> Unit)? = null
    var onDirectHostFitChanged: ((Boolean) -> Unit)? = null
    var wantsDirectHostFit = false
        private set
    var onLibraryShaderUnavailable: ((String) -> Unit)? = null
    var onDarkNoiseUnavailable: (() -> Unit)? = null
    var onDeviceColorUnavailable: (() -> Unit)? = null
    internal var onHdrPictureUnavailable: (() -> Unit)? = null
    var onNativePosition: ((Long) -> Unit)? = null
    /** Called after the current file's headers/tracks are loaded, before a frame
     * is required. Hosts must post a handoff instead of releasing in this callback. */
    var onNativeHeadersReady: (() -> Unit)? = null

    /** Hides glyphs only; the subtitle decoder and sub-text observation stay active. */
    var nativeSubtitleVisibility: Boolean = true
        set(value) {
            val changed = field != value
            field = value
            if (alive) MPVLib.setPropertyBoolean("sub-visibility", value)
            if (changed && alive && loaded) updateHdrOutput()
        }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        dispatch {
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    focused = true; focusSuppressed = false; ducked = false
                    applyGain()
                    if (resumeAfterFocus && requestedPlay) MPVLib.setPropertyBoolean("pause", false)
                    resumeAfterFocus = false
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> { ducked = true; applyGain() }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    resumeAfterFocus = requestedPlay
                    focusSuppressed = true
                    MPVLib.setPropertyBoolean("pause", true)
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    requestedPlay = false; resumeAfterFocus = false; focusSuppressed = false; focused = false
                    playReason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                    MPVLib.setPropertyBoolean("pause", true)
                }
            }
            updateRebufferWait()
            invalidateState()
        }
    }
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build())
        .setAcceptsDelayedFocusGain(true)
        .setOnAudioFocusChangeListener(focusListener, main).build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && alive) {
                requestedPlay = false
                playReason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
                MPVLib.setPropertyBoolean("pause", true)
                abandonFocus()
                updateRebufferWait()
                invalidateState()
            }
        }
    }

    init {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Create MpvPlayer on the main thread" }
        synchronized(OWNER_LOCK) {
            check(owner == null) { "Release the previous MPV player before creating another" }
            owner = this
        }
        var nativeCreateAttempted = false
        try {
            // Resolve the library first so a load failure can safely release
            // ownership without attempting to use a partially initialized JNI.
            val library = MPVLib
            nativeCreateAttempted = true
            library.create(app)
            val ca = File(app.filesDir, "mpv-cacert.pem")
            if (!ca.exists()) app.assets.open("cacert.pem").use { input -> ca.outputStream().use(input::copyTo) }
            val options = linkedMapOf(
                "config" to "no", "load-scripts" to "no", "ytdl" to "no",
                // JNI itself logs mpv messages. Disable them before opening any signed URL.
                "msg-level" to "all=no", "terminal" to "no", "idle" to "yes",
                "keep-open" to "always", "keep-open-pause" to "yes", "force-window" to "no", "vo" to "null",
                "gpu-context" to "android", "opengl-es" to "yes",
                "ao" to "audiotrack,opensles", "audio-client-name" to "Shyni MPV",
                "audio-spdif" to "",
                "tls-verify" to "yes", "tls-ca-file" to ca.path,
                "rebase-start-time" to "yes",
                "network-timeout" to "20", "sub-auto" to "no", "input-default-bindings" to "no",
                "input-vo-keyboard" to "no", "osc" to "no", "osd-level" to "0",
                "gpu-shader-cache-dir" to File(app.cacheDir, "mpv-shaders").apply { mkdirs() }.path
            )
            options.putAll(playbackProfile.mpvOptions())
            options.putAll(mpvCloudHttpOptions(cloudDirect))
            options.forEach { (key, value) -> MPVLib.setOptionString(key, value) }
            MPVLib.addObserver(this)
            MPVLib.addLogObserver(shaderLogObserver)
            MPVLib.init()
            alive = true
            shaderChain.discardPreviousShaderCache(app.filesDir)
            observe("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            observe("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            observe("demuxer-cache-duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            observe("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            observe("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            observe("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            observe("seeking", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            observe("seekable", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            observe("track-list", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            observe("aid", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            observe("sid", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            observe("sub-text", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            observe("video-params", MPVLib.MpvFormat.MPV_FORMAT_NONE)
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") app.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            receiverRegistered = true
            audioOutputMonitor.start()
            refreshAudioPassthrough()
        } catch (error: Throwable) {
            var safeToReleaseOwner = !nativeCreateAttempted
            try {
                fun cleanup(block: () -> Unit): Boolean {
                    return try { block(); true } catch (_: LinkageError) { false } catch (_: Exception) { false }
                }
                cleanup { audioOutputMonitor.close() }
                if (receiverRegistered) cleanup { app.unregisterReceiver(noisy); receiverRegistered = false }
                if (nativeCreateAttempted) {
                    cleanup { MPVLib.removeLogObserver(shaderLogObserver) }
                    val observerRemoved = cleanup { MPVLib.removeObserver(this) }
                    // The bundled JNI does not expose whether destroy is safe
                    // between create and init. Keep ownership in that state.
                    val destroyed = alive && cleanup { MPVLib.destroy() }
                    safeToReleaseOwner = observerRemoved && destroyed
                }
            } finally {
                alive = false
                if (safeToReleaseOwner) synchronized(OWNER_LOCK) { if (owner === this) owner = null }
            }
            throw error
        }
    }

    override fun getState(): State {
        val playlist = item?.let {
            listOf(MediaItemData.Builder(itemUid).setMediaItem(it).setTracks(tracks)
                .setDurationUs(if (durationMs == C.TIME_UNSET) C.TIME_UNSET else durationMs * 1000)
                .setIsSeekable(seekable).setIsDynamic(durationMs == C.TIME_UNSET).build())
        }.orEmpty()
        val result = State.Builder().setAvailableCommands(COMMANDS)
            .setPlaylist(playlist).setCurrentMediaItemIndex(if (playlist.isEmpty()) C.INDEX_UNSET else 0)
            .setPlaybackState(if (playlist.isEmpty()) Player.STATE_IDLE else status)
            .setPlayWhenReady(requestedPlay, playReason)
            .setPlaybackSuppressionReason(if (focusSuppressed) Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS else Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            .setPlayerError(failure).setIsLoading(loading && status == Player.STATE_BUFFERING)
            .setPlaybackParameters(playback).setTrackSelectionParameters(selection).setAudioAttributes(audioAttributes)
            .setVolume(gain).setVideoSize(video).setSurfaceSize(surfaceSize).setCurrentCues(cues)
            .setContentPositionMs(PositionSupplier { currentPositionValue() })
            .setContentBufferedPositionMs(PositionSupplier { bufferedMs.coerceAtLeast(currentPositionValue()) })
            .setTotalBufferedDurationMs(PositionSupplier { (bufferedMs - currentPositionValue()).coerceAtLeast(0) })
            .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000)
            .setNewlyRenderedFirstFrame(firstFrame).build()
        firstFrame = false
        return result
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        clearCachedHlsSeek()
        appliedEqualizer = null
        loadGeneration++
        main.removeCallbacks(eofCheck); eofState.reset()
        resetRebufferWait()
        stopRequested = true
        MPVLib.command(arrayOf("stop"))
        midtonesRejected = false
        hdrPictureRejected = false
        pictureSignal = MpvPictureSignal.PENDING
        nextHdrPreviewMs = 0L
        main.removeCallbacks(previewPicture)
        clearMidtones()
        main.removeCallbacks(verifyHdrWindow)
        leaveDirectHdr(surfaceAttached)
        directHdr.newSource()
        hdrTransition.newSource()
        redrawPausedDirectSurface = false
        hdrOutput.reset(surfaceAttached)
        item = mediaItems.firstOrNull(); itemUid = Any()
        pendingStartMs = startPositionMs.takeUnless { it == C.TIME_UNSET }?.coerceAtLeast(0) ?: 0
        rewriteConversionSource()
        positionMs = pendingStartMs; positionUpdatedAt = SystemClock.elapsedRealtime()
        originalDuration.reset()
        bufferedMs = positionMs; durationMs = hlsTimeline?.duration() ?: conversionTimeline?.duration(null) ?: originalDuration.durationMs ?: C.TIME_UNSET
        seekable = isServerConverted && durationMs > 0
        loaded = false; loading = false; status = Player.STATE_IDLE; failure = null
        applyPictureSettings()
        shaderChain.setRedTone(0)
        if (item?.localConfiguration?.drmConfiguration != null) shaderChain.select(null)
        startObserved = false; firstFrame = false; nativeFirstFrameSeen = false; readiness.reset()
        tracks = Tracks.EMPTY; nativeTracks = emptyList(); video = VideoSize.UNKNOWN; clearCues()
        return done()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        clearCachedHlsSeek()
        rewriteConversionSource()
        val media = item?.localConfiguration ?: return done()
        loadGeneration++
        clearMidtones()
        hdrTransition.cancel()
        main.removeCallbacks(verifyHdrWindow)
        leaveDirectHdr(surfaceAttached)
        redrawPausedDirectSurface = false
        main.removeCallbacks(eofCheck); eofState.reset()
        resetRebufferWait()
        failure = null; stopRequested = false; startObserved = false; loaded = false; loading = true; status = Player.STATE_BUFFERING
        applyPictureSettings()
        firstFrame = false; nativeFirstFrameSeen = false; readiness.reset(); bufferedMs = pendingStartMs
        nativePaused = !requestedPlay || focusSuppressed
        positionMs = pendingStartMs; positionUpdatedAt = SystemClock.elapsedRealtime()
        if (isServerConverted) {
            durationMs = hlsTimeline?.duration() ?: conversionTimeline?.duration(null) ?: C.TIME_UNSET
            seekable = durationMs > 0
            tracks = Tracks.EMPTY; video = VideoSize.UNKNOWN
        }
        nativeTracks = emptyList()
        clearCues()
        val uri = media.uri
        expectedNativePath = uri.toString()
        if (sourceUrl == null) sourceUrl = uri.toString()
        val scopedHeaders = io.mirr.shynigsy.player.scopedPlaybackHeaders(sourceUrl.orEmpty(), uri.toString(), requestHeaders)
        MPVLib.setOptionString("http-header-fields", scopedHeaders.entries.joinToString(",") { (key, value) -> "$key: $value".replace("\\", "\\\\").replace(",", "\\,") })
        MPVLib.setOptionString("start", MpvPlaybackProfile.initialStartOption(pendingStartMs, isServerConverted))
        // EVENT playlists are complete from their own origin. FFmpeg's default
        // live edge (-3 segments) would silently skip already-produced segments.
        MPVLib.setOptionString("demuxer-lavf-o", if (hlsTimeline != null) "live_start_index=0" else "")
        // A fresh load retries the configured decoder after an earlier fallback.
        // Avoid reinitializing the old decoder when its setting is already right.
        if (MPVLib.getPropertyString("hwdec") != playbackProfile.hardwareDecoder)
            MPVLib.setPropertyString("hwdec", playbackProfile.hardwareDecoder)
        MPVLib.setPropertyBoolean("pause", !requestedPlay || focusSuppressed)
        applyTrackPreferences(selection)
        MPVLib.command(arrayOf("loadfile", uri.toString(), "replace"))
        return done()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (!playWhenReady) hdrDropGuard.reset()
        positionMs = currentPositionValue(); positionUpdatedAt = SystemClock.elapsedRealtime()
        requestedPlay = playWhenReady
        playReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
        if (playWhenReady) {
            if (status == Player.STATE_ENDED) { pendingStartMs = 0; handlePrepare() }
            focusSuppressed = !requestFocus()
            resumeAfterFocus = focusSuppressed
        } else { focusSuppressed = false; resumeAfterFocus = false; abandonFocus() }
        MPVLib.setPropertyBoolean("pause", !playWhenReady || focusSuppressed)
        updateRebufferWait()
        return done()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        hdrDropGuard.reset()
        val requested = positionMs.takeUnless { it == C.TIME_UNSET }?.coerceAtLeast(0) ?: 0
        val target = hlsTimeline?.clamp(requested) ?: conversionTimeline?.clamp(requested) ?: requested
        // A foreign quality/auth/navigation handoff owns this player. Ask before
        // changing the position, clearing subtitles, reporting EOF, or stopping it.
        if (hlsTimeline != null && mayRequestHlsSeek?.invoke() != true) return done()
        clearCachedHlsSeek()
        hdrTransition.cancel()
        this.positionMs = target; pendingStartMs = target; positionUpdatedAt = SystemClock.elapsedRealtime()
        resetRebufferWait()
        clearCues()
        if (isServerConverted && durationMs > 0 && target >= durationMs) {
            loadGeneration++; stopRequested = true; loaded = false; loading = false
            status = Player.STATE_ENDED; bufferedMs = target; firstFrame = false
            MPVLib.setPropertyBoolean("pause", true); abandonFocus()
            return done()
        }
        if (hlsTimeline != null) {
            val cached = if (loaded && !stopRequested && failure == null && readiness.ready &&
                status == Player.STATE_READY && !eofState.awaitingSeekRestart &&
                expectedNativePath != null && expectedNativePath == MPVLib.getPropertyString("path") &&
                MPVLib.getPropertyBoolean("seeking") == false &&
                MPVLib.getPropertyBoolean("eof-reached") == false &&
                MPVLib.getPropertyBoolean("paused-for-cache") == false &&
                // Native seekable=false is valid: mpv then mandates SEEK_CACHED.
                MPVLib.getPropertyBoolean("seekable") != null) {
                MpvCachedHlsSeek.plan(hlsTimeline, target, MPVLib.getPropertyDouble("time-pos"),
                    MPVLib.getPropertyString("demuxer-cache-state"))
            } else null
            if (cached != null) {
                loadGeneration++; eofState.seekStarted()
                readiness.seekStarted(); updatePlaybackReadiness()
                cachedHlsSeek = cached
                main.postDelayed(cachedHlsTimeout, 2_500)
                MPVLib.command(arrayOf("seek", seconds(cached.localMs), "absolute+exact"))
                return done()
            }
            // A playlist is not a progressive endpoint. Never append start_ms or
            // seek outside generated segments: Activity serializes a fresh HLS session.
            suspendHlsForReplacement(target)
            onHlsSeekRequested?.invoke(target)
            return done()
        }
        if (isServerConverted) {
            // The progressive response has no Range support. A source seek is a
            // replacement request, including when the preceding request is opening.
            if (status != Player.STATE_IDLE) return handlePrepare()
            rewriteConversionSource()
            return done()
        }
        if (loaded) {
            // Drop already-posted callbacks for the old position, including EOF.
            loadGeneration++; eofState.seekStarted()
            readiness.seekStarted(); status = Player.STATE_BUFFERING; updatePlaybackReadiness()
            MPVLib.command(arrayOf("seek", seconds(target), "absolute+exact"))
        }
        return done()
    }

    private fun clearCachedHlsSeek() {
        if (cachedHlsSeek == null) return
        main.removeCallbacks(cachedHlsTimeout)
        cachedHlsSeek = null
    }

    /** A rejected native command has no return value. Retry once on the normal server path. */
    private fun retryCachedHlsSeek(): Boolean {
        val pending = cachedHlsSeek ?: return false
        clearCachedHlsSeek()
        if (!loaded || stopRequested || failure != null || status == Player.STATE_ENDED ||
            !isExpectedNativeSource() || mayRequestHlsSeek?.invoke() != true) return false
        suspendHlsForReplacement(pending.sourceMs)
        onHlsSeekRequested?.invoke(pending.sourceMs)
        return true
    }

    /** Stop decoding the retired playlist without turning a pending user's play intent into pause. */
    fun suspendHlsForReplacement(sourcePositionMs: Long) {
        val timeline = hlsTimeline ?: return
        clearCachedHlsSeek()
        positionMs = timeline.clamp(sourcePositionMs); pendingStartMs = positionMs
        positionUpdatedAt = SystemClock.elapsedRealtime()
        loadGeneration++; stopRequested = true; loaded = false; loading = true
        status = Player.STATE_BUFFERING; bufferedMs = positionMs; firstFrame = false
        main.removeCallbacks(eofCheck); eofState.reset(); readiness.reset()
        MPVLib.command(arrayOf("stop"))
        invalidateState()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        positionMs = currentPositionValue(); positionUpdatedAt = SystemClock.elapsedRealtime()
        playback = PlaybackParameters(playbackParameters.speed.coerceIn(0.25f, 4f), 1f)
        // Decode to PCM before enabling a speed filter; restore 1x before trying SPDIF.
        if (playback.speed != 1f) refreshAudioPassthrough()
        MPVLib.setPropertyDouble("speed", playback.speed.toDouble())
        if (playback.speed == 1f) refreshAudioPassthrough()
        return done()
    }

    /** The preference requests passthrough; the output route and decoder decide whether it is active. */
    fun setAudioPassthroughEnabled(enabled: Boolean) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Change MPV audio output on the main thread" }
        if (released) return
        audioPassthroughRequested = enabled
        refreshAudioPassthrough()
    }

    private fun refreshAudioPassthrough() {
        if (!alive || released) return
        val outputs = if (audioPassthroughRequested) audioOutputMonitor.snapshot() else MpvAudioOutputDevices()
        audioPassthroughOutput.apply(MpvAudioPassthroughPolicy.plan(audioPassthroughRequested, playback.speed, outputs), loaded)
    }

    override fun handleSetVolume(volume: Float, volumeOperationType: Int): ListenableFuture<*> {
        gain = volume.coerceIn(0f, 1f); applyGain(); return done()
    }

    override fun handleSetAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean): ListenableFuture<*> {
        this.audioAttributes = audioAttributes; handleFocus = handleAudioFocus
        if (!handleAudioFocus) abandonFocus()
        return done()
    }

    override fun handleSetTrackSelectionParameters(trackSelectionParameters: TrackSelectionParameters): ListenableFuture<*> {
        selection = trackSelectionParameters
        applyTrackPreferences(selection)
        return done()
    }

    override fun handleStop(): ListenableFuture<*> {
        clearCachedHlsSeek()
        loadGeneration++
        clearMidtones()
        main.removeCallbacks(eofCheck); eofState.reset()
        positionMs = currentPositionValue(); pendingStartMs = positionMs
        stopRequested = true; loaded = false; loading = false; status = Player.STATE_IDLE
        leaveDirectHdr(surfaceAttached)
        applyPictureSettings()
        readiness.reset()
        MPVLib.command(arrayOf("stop")); clearCues(); abandonFocus()
        return done()
    }

    override fun handleRelease(): ListenableFuture<*> {
        if (released) return done()
        clearCachedHlsSeek()
        released = true
        hdrDisplayListener.observe(null)
        audioOutputMonitor.close()
        shaderChain.close()
        onLibraryShaderUnavailable = null
        onDarkNoiseUnavailable = null
        onDeviceColorUnavailable = null
        onHdrPictureUnavailable = null
        onNativeHeadersReady = null
        loadGeneration++
        main.removeCallbacksAndMessages(null)
        stateUpdatePosted = false
        abandonFocus()
        if (receiverRegistered) { app.unregisterReceiver(noisy); receiverRegistered = false }
        clearOutput()
        onDirectHostFitChanged = null
        MPVLib.removeObserver(this)
        MPVLib.removeLogObserver(shaderLogObserver)
        if (alive) { alive = false; MPVLib.destroy() }
        synchronized(OWNER_LOCK) { if (owner === this) owner = null }
        status = Player.STATE_IDLE; loading = false; loaded = false; clearCues()
        readiness.reset()
        return done()
    }

    private fun applyTrackPreferences(parameters: TrackSelectionParameters) {
        MPVLib.setPropertyString("alang", parameters.preferredAudioLanguages.joinToString(","))
        MPVLib.setPropertyString("slang", parameters.preferredTextLanguages.joinToString(","))
        for ((type, property) in listOf(C.TRACK_TYPE_AUDIO to "aid", C.TRACK_TYPE_TEXT to "sid")) {
            if (parameters.disabledTrackTypes.contains(type)) {
                MPVLib.setPropertyString(property, "no")
                if (type == C.TRACK_TYPE_TEXT) clearCues()
            } else {
                val override = parameters.overrides.values.firstOrNull { it.type == type && it.trackIndices.isNotEmpty() }
                val format = override?.let { it.mediaTrackGroup.getFormat(it.trackIndices[0]) }
                if (format?.id?.toIntOrNull() != null) MPVLib.setPropertyString(property, format.id!!)
                else if (loaded && !isTypeSelected(type)) MPVLib.setPropertyString(property, "auto")
            }
        }
    }

    private fun isTypeSelected(type: Int) = tracks.groups.any { it.type == type && it.isSelected }

    private fun rewriteConversionSource() {
        val timeline = conversionTimeline ?: return
        val current = item ?: return
        val uri = current.localConfiguration?.uri ?: return
        val load = timeline.reopen(uri.toString(), pendingStartMs)
        pendingStartMs = load.sourcePositionMs
        item = current.buildUpon().setUri(Uri.parse(load.url)).build()
    }

    /** Matroska TrackNumber is shared by MPV and Media3; their public track IDs are not. */
    internal fun matroskaAudioTrackNumber(formatId: String?): Int? {
        val id = formatId?.toIntOrNull() ?: return null
        if (!alive || !loaded || MPVLib.getPropertyString("file-format") != "mkv") return null
        return nativeTracks.singleOrNull { it.type == "audio" && it.id == id }?.containerTrackNumber
    }

    /** FFmpeg's original global stream index, never an audio-track ordinal. */
    fun selectedAudioStreamIndex(): Int? {
        if (!alive || !loaded) return null
        if (C.TRACK_TYPE_AUDIO in selection.disabledTrackTypes) return null
        val override = selection.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.trackIndices.isNotEmpty() }
        val selectedId = override?.let { it.mediaTrackGroup.getFormat(it.trackIndices[0]).id?.toIntOrNull() }
        return (nativeTracks.firstOrNull { it.type == "audio" && it.id == selectedId }
            ?: nativeTracks.firstOrNull { it.type == "audio" && it.selected })?.streamIndex
    }

    /** Shyni's embedded stream_index is FFmpeg's global stream index, not the subtitle ordinal. */
    fun subtitleTrackIdForStreamIndex(streamIndex: Int): String? {
        if (!alive || !loaded || streamIndex < 0) return null
        return nativeTracks.firstOrNull { it.type == "sub" && it.streamIndex == streamIndex }?.id?.toString()
    }

    /** Numeric transport/decoder observations only: no URL, path, account or subtitle text. */
    internal fun spatialVideo(): MpvSpatialVideo? =
        if (alive && loaded && !released && !stopRequested && surfaceAttached &&
            item?.localConfiguration?.drmConfiguration == null) decodedSdrVideo else null

    internal fun spatialDroppedFrames(): Long? =
        if (!alive || !loaded || released || stopRequested) null else
            mpvDroppedFrames(MPVLib.getPropertyInt("decoder-frame-drop-count"),
                MPVLib.getPropertyInt("frame-drop-count"))

    internal fun streamDiagnostics(): MpvStreamDiagnostics? {
        if (!alive || !loaded || released) return null
        fun number(property: String) = readMpvDiagnosticNumber(property,
            MPVLib::getPropertyDouble, MPVLib::getPropertyString)
        return MpvStreamDiagnostics(
            // Pinned MPV exposes the same demuxer bytes_per_second through this
            // top-level property. A zero raw-input-rate node key can be absent.
            inputBytesPerSecond = number("cache-speed"),
            videoBitsPerSecond = number("video-bitrate"),
            audioBitsPerSecond = number("audio-bitrate"),
            cacheSeconds = number("demuxer-cache-duration"),
            cachePaused = MPVLib.getPropertyBoolean("paused-for-cache") == true,
            hardwareDecoder = MPVLib.getPropertyString("hwdec-current"),
            droppedFrames = spatialDroppedFrames(),
            rebufferTargetSeconds = rebufferPolicy.waitSeconds,
        )
    }

    /** A strict native list and decoded color properties are required before trying Exo. */
    internal fun exoProbeEvidence(): MpvExoProbe? {
        if (!alive || !loaded) return null
        val tracks = MpvTrackSnapshot.exoEvidence(MPVLib.getPropertyString("track-list")) ?: return null
        return MpvExoProbe(tracks, MPVLib.getPropertyString("video-dec-params/pixelformat"),
            MPVLib.getPropertyString("video-dec-params/hw-pixelformat"),
            MPVLib.getPropertyString("video-dec-params/primaries"), MPVLib.getPropertyString("video-dec-params/gamma"),
            MPVLib.getPropertyInt("video-dec-params/w"), MPVLib.getPropertyInt("video-dec-params/h"),
            MPVLib.getPropertyDouble("container-fps"))
    }

    /** Compare native track identities before a manually selected Exo handoff. */
    internal fun manualExoEvidence(expected: List<Int>, expectedAudioIndex: Int?,
        expectedAudioOrdinal: Int?, ignoreText: Boolean = false): MpvManualExoEvidence? = if (alive && loaded)
        MpvTrackSnapshot.manualExoEvidence(MPVLib.getPropertyString("track-list"), expected,
            expectedAudioIndex, expectedAudioOrdinal, ignoreText) else null

    internal fun selectedManualEmbeddedMatches(track: SubtitleTrack): Boolean = alive && loaded &&
        mpvSelectedEmbeddedTextMatches(MPVLib.getPropertyString("track-list"), track)

    /** Snapshot only the currently displayed SubRip caption. Media3 can miss its
     * sample when it seeks straight into a later Matroska cluster. */
    internal fun liveSubripHandoff(rejected: (String) -> Unit): LiveSubripHandoff? {
        fun reject(reason: String): LiveSubripHandoff? { rejected(reason); return null }
        if (!hasFixedTrackHeaders()) return reject("source_headers")
        val rows = MPVLib.getPropertyString("track-list")
        val identity = selectedLiveSubrip(rows, nativeMkv = MPVLib.getPropertyString("file-format") == "mkv")
            ?: return reject("native_text_identity")
        val text = MPVLib.getPropertyString("sub-text").orEmpty()
        val cue = if (text.isEmpty()) null else {
            val start = MPVLib.getPropertyDouble("sub-start") ?: return reject("cue_timing")
            val end = MPVLib.getPropertyDouble("sub-end") ?: return reject("cue_timing")
            if (!start.isFinite() || !end.isFinite() || end <= start ||
                MPVLib.getPropertyString("sub-text") != text) return reject("cue_timing")
            ManualSubtitleCue((start * 1000).toLong(), (end * 1000).toLong(), text)
        }
        return LiveSubripHandoff(identity, selectedAudioStreamIndex() != null, cue)
    }

    /** A finite, seekable header-indexed original; never infer this from its URL suffix. */
    internal fun hasFixedTrackHeaders(): Boolean {
        if (!alive || !loaded || released || stopRequested || isServerConverted) return false
        val expected = expectedNativePath ?: return false
        if (MPVLib.getPropertyString("path") != expected) return false
        val supported = MpvTrackSnapshot.fixedHeadersReady(MPVLib.getPropertyString("file-format"),
            MPVLib.getPropertyBoolean("seekable") == true, MPVLib.getPropertyDouble("duration"))
        return supported && MPVLib.getPropertyString("path") == expected
    }

    internal fun exoHeaderEvidence(): MpvExoTrackEvidence? {
        if (!hasFixedTrackHeaders()) return null
        val tracks = MpvTrackSnapshot.exoEvidence(MPVLib.getPropertyString("track-list")) ?: return null
        return tracks.takeIf { MPVLib.getPropertyString("path") == expectedNativePath }
    }

    /** Source chapters are read only from the currently loaded, original MPV file. */
    internal fun nativeChapterCredits(expectedSourceDurationMs: Long,
        allowFixedHeaders: Boolean = false): io.mirr.shynigsy.data.PlaybackMarker? {
        if (!alive || !loaded || released || stopRequested || isServerConverted) return null
        if (!nativeFirstFrameSeen && (!allowFixedHeaders || !hasFixedTrackHeaders())) return null
        val expectedPath = expectedNativePath ?: return null
        if (MPVLib.getPropertyString("path") != expectedPath) return null
        val count = MPVLib.getPropertyInt("chapter-list/count")?.takeIf { it in 1..64 } ?: return null
        val duration = MPVLib.getPropertyDouble("duration") ?: return null
        val chapters = ArrayList<MpvChapter>(count)
        for (index in 0 until count) {
            val time = MPVLib.getPropertyDouble("chapter-list/$index/time") ?: return null
            val title = MPVLib.getPropertyString("chapter-list/$index/title")
            chapters.add(MpvChapter(time, title))
        }
        if (MPVLib.getPropertyString("path") != expectedPath) return null
        return chapterCreditsMarker(chapters, duration, expectedSourceDurationMs, serverConversion = false)
    }

    private fun refreshTracks(snapshot: String? = null) {
        if (!alive || !loaded) return
        // One snapshot replaces hundreds of synchronous core round trips for a
        // film with many subtitle tracks. Subsequent updates arrive via observe.
        val parsed = MpvTrackSnapshot.parse(snapshot ?: MPVLib.getPropertyString("track-list") ?: return) ?: return
        nativeTracks = parsed
        val groups = ArrayList<Tracks.Group>()
        for (track in parsed) {
            val flags = (if (track.default) C.SELECTION_FLAG_DEFAULT else 0) or
                (if (track.forced) C.SELECTION_FLAG_FORCED else 0)
            val format = Format.Builder().setId(track.id.toString()).setLanguage(track.language)
                .setLabel(track.title).setCodecs(track.codec)
                .setSampleMimeType(mime(track.type, track.codec)).setSelectionFlags(flags)
                .setRoleFlags(if (track.hearingImpaired) C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND else 0)
            if (track.type == "audio") {
                track.audioChannels?.let(format::setChannelCount)
                track.sampleRate?.let(format::setSampleRate)
            }
            if (track.type == "video") {
                track.width?.let(format::setWidth)
                track.height?.let(format::setHeight)
            }
            groups.add(Tracks.Group(TrackGroup("mpv-${track.type}-${track.id}", format.build()), false,
                intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(track.selected)))
        }
        tracks = Tracks(groups)
    }

    private fun updateVideoSize() {
        val width = MPVLib.getPropertyInt("dwidth") ?: 0
        val height = MPVLib.getPropertyInt("dheight") ?: 0
        video = if (width > 0 && height > 0) VideoSize(width, height) else VideoSize.UNKNOWN
        decodedSdrVideo = null
        if (item?.localConfiguration?.drmConfiguration != null || sdrDarkNoise(1, MPVLib::getPropertyString) == 0) return
        val track = nativeTracks.firstOrNull { it.type == "video" && it.selected }
        val w = MPVLib.getPropertyInt("video-params/w")?.takeIf { it > 0 } ?: track?.width ?: width
        val h = MPVLib.getPropertyInt("video-params/h")?.takeIf { it > 0 } ?: track?.height ?: height
        if (w > 0 && h > 0) decodedSdrVideo = MpvSpatialVideo(w, h,
            MPVLib.getPropertyDouble("container-fps")?.takeIf { it.isFinite() && it > 0 })
    }

    private fun setText(text: String) {
        cues = if (text.isBlank()) CueGroup.EMPTY_TIME_ZERO else CueGroup(listOf(Cue.Builder().setText(text).build()), positionMs * 1000)
        onNativeSubtitleText?.invoke(text)
    }
    private fun clearCues() = setText("")
    private fun observe(name: String, format: Int) = MPVLib.observeProperty(name, format)

    override fun eventProperty(property: String) = dispatchNative {
        when (property) {
            "track-list" -> { nativeTracks = emptyList(); tracks = Tracks.EMPTY }
            "video-params" -> if (loaded) {
                updateVideoSize()
                updateHdrOutput()
                // Decoded metadata can arrive after FILE_LOADED, including a transition
                // between SDR and HDR. Reapply stored SDR values only when eligible.
                applyPictureSettings()
            }
            "sub-text" -> clearCues()
            "eof-reached" -> reconcileNativeEof()
        }
        invalidateState()
    }
    override fun eventProperty(property: String, value: Long) = dispatchNative { invalidateState() }
    override fun eventProperty(property: String, value: String) = dispatchNative {
        if (!loaded) return@dispatchNative
        when (property) {
            "track-list" -> { refreshTracks(value); updateHdrOutput() }
            "sub-text" -> setText(value)
            "sid" -> clearCues()
        }
        invalidateState()
    }
    override fun eventProperty(property: String, value: Double) = dispatchNative {
        if (!loaded) return@dispatchNative
        when (property) {
            "time-pos" -> {
                if (cachedHlsSeek != null) return@dispatchNative
                val nativePosition = (value * 1000).toLong().coerceAtLeast(0)
                positionMs = hlsTimeline?.sourcePosition(nativePosition) ?: conversionTimeline?.sourcePosition(nativePosition) ?: nativePosition
                positionUpdatedAt = SystemClock.elapsedRealtime(); onNativePosition?.invoke(positionMs)
            }
            "duration" -> durationMs = sourceDuration(value)
            "demuxer-cache-duration" -> {
                val cacheDuration = (value * 1000).toLong().coerceAtLeast(0)
                bufferedMs = hlsTimeline?.let { timeline ->
                    timeline.bufferedPosition((positionMs - timeline.streamStartPositionMs).coerceAtLeast(0), cacheDuration)
                } ?: conversionTimeline?.let { timeline ->
                    timeline.bufferedPosition((positionMs - timeline.streamStartPositionMs).coerceAtLeast(0), cacheDuration)
                } ?: (positionMs + cacheDuration)
            }
        }
        scheduleStateUpdate()
    }
    override fun eventProperty(property: String, value: Boolean) = dispatchNative {
        if (!loaded) return@dispatchNative
        when (property) {
            "pause" -> {
                positionMs = currentPositionValue(); positionUpdatedAt = SystemClock.elapsedRealtime(); nativePaused = value
                if (value) hdrDropGuard.reset()
                if (value) reconcileNativeEof()
                else updateHdrOutput()
            }
            "seekable" -> seekable = if (isServerConverted) durationMs > 0 else value
            "paused-for-cache" -> {
                freezePlaybackClock()
                updateRebufferWait(value)
                readiness.cachePausedChanged(value)
                updatePlaybackReadiness()
                if (!value && readiness.ready) updateHdrOutput()
            }
            "eof-reached" -> if (value) reconcileNativeEof(observedEof = true)
            "seeking" -> {
                val seeking = MPVLib.getPropertyBoolean("seeking") ?: value
                eofState.nativeSeekingChanged(seeking)
                if (seeking) {
                    resetRebufferWait()
                    freezePlaybackClock(); readiness.seekStarted(); updatePlaybackReadiness()
                } else reconcileNativeEof()
            }
        }
        invalidateState()
    }
    override fun event(eventId: Int) = dispatchNative {
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_START_FILE -> {
                if (!isExpectedNativeSource()) return@dispatchNative
                startObserved = true; loaded = false; nativeFirstFrameSeen = false; loading = true; status = Player.STATE_BUFFERING
                decodedSdrVideo = null
                spatialMode = SpatialLoadMode.FULL
                applyPictureSettings()
                readiness.reset(); clearCues()
            }
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                // Queued callbacks from the replaced response must not relabel
                // its old local clock with the new request's source offset.
                if (!isExpectedNativeSource()) return@dispatchNative
                loaded = true
                configuredVideoLayout?.let { setVideoLayout(it.first, it.second, it.third) }
                durationMs = sourceDuration(MPVLib.getPropertyDouble("duration"))
                seekable = if (isServerConverted) durationMs > 0 else MPVLib.getPropertyBoolean("seekable") == true
                nativePaused = MPVLib.getPropertyBoolean("pause") ?: (!requestedPlay || focusSuppressed)
                readiness.fileLoaded(MPVLib.getPropertyBoolean("paused-for-cache") == true)
                updatePlaybackReadiness()
                synchronizeNativePosition()
                refreshTracks(); applyTrackPreferences(selection); updateVideoSize()
                applyPictureSettings()
                MPVLib.setPropertyBoolean("sub-visibility", nativeSubtitleVisibility)
                setText(MPVLib.getPropertyString("sub-text").orEmpty())
                reconcileNativeEof()
                onNativeHeadersReady?.invoke()
                main.removeCallbacks(eofCheck)
                if (status != Player.STATE_ENDED) main.postDelayed(eofCheck, 1_000)
            }
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                // A queued restart from an earlier seek must not complete a newer one.
                if (loaded && !stopRequested && status != Player.STATE_ENDED &&
                    MPVLib.getPropertyBoolean("seeking") != true) {
                    cachedHlsSeek?.let { pending ->
                        if (!pending.landed(MPVLib.getPropertyDouble("time-pos")) ||
                            MPVLib.getPropertyBoolean("eof-reached") != false) {
                            if (retryCachedHlsSeek()) return@dispatchNative
                        }
                        clearCachedHlsSeek()
                    }
                    eofState.playbackRestarted()
                    synchronizeNativePosition()
                    firstFrame = true; nativeFirstFrameSeen = true
                    readiness.playbackRestarted(); updatePlaybackReadiness()
                    updateHdrOutput()
                    // A seek inside one cue may not emit another sub-text change.
                    setText(MPVLib.getPropertyString("sub-text").orEmpty())
                    reconcileNativeEof()
                }
            }
            MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                if (retryCachedHlsSeek()) return@dispatchNative
                reconcileNativeEof()
                if (startObserved && !stopRequested && status != Player.STATE_ENDED) {
                    // A failed direct decoder can unload the original before the
                    // renderer verification timer fires. Reopen it once on the
                    // previous decoder with the same transport and play intent.
                    if (directHdr.active) {
                        pendingStartMs = currentPositionValue()
                        leaveDirectHdr(surfaceAttached, failed = true)
                        handlePrepare()
                        invalidateState()
                        return@dispatchNative
                    }
                    // keep-open makes normal EOF observable; an early unload is a real error.
                    status = Player.STATE_IDLE; loading = false
                    failure = PlaybackException("영상을 재생하지 못했습니다. 서버 연결, 재생 권한 또는 파일을 확인해 주세요.", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
                    abandonFocus()
                }
                main.removeCallbacks(eofCheck)
                startObserved = false
            }
            MPVLib.MpvEvent.MPV_EVENT_SEEK -> {
                if (MPVLib.getPropertyBoolean("seeking") != false) {
                    resetRebufferWait()
                    freezePlaybackClock(); readiness.seekStarted(); updatePlaybackReadiness()
                    eofState.nativeSeekingChanged(true)
                }
                clearCues()
            }
            MPVLib.MpvEvent.MPV_EVENT_QUEUE_OVERFLOW -> reconcileNativeEof()
        }
        invalidateState()
    }

    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> {
        clearOutput(); output = videoOutput
        when (videoOutput) {
            is SurfaceView -> {
                videoOutput.addOnLayoutChangeListener(onDirectLayout)
                attachHolder(videoOutput.holder)
            }
            is SurfaceHolder -> attachHolder(videoOutput)
            is Surface -> attach(videoOutput)
            is TextureView -> {
                texture = videoOutput; videoOutput.surfaceTextureListener = this
                if (videoOutput.isAvailable) videoOutput.surfaceTexture?.let { onSurfaceTextureAvailable(it, videoOutput.width, videoOutput.height) }
            }
        }
        return done()
    }
    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> {
        if (videoOutput == null || videoOutput === output) clearOutput()
        return done()
    }
    private fun attachHolder(value: SurfaceHolder) {
        holder = value; value.addCallback(this)
        if (value.surface.isValid) { surfaceSize = Size(value.surfaceFrame.width(), value.surfaceFrame.height()); attach(value.surface) }
    }
    /** MPV owns aspect correction inside its Surface; resizing the host alone cannot stretch video. */
    fun setVideoLayout(keepAspect: Boolean, crop: Boolean, zoom: Float = 1f) {
        configuredVideoLayout = Triple(keepAspect, crop, zoom)
        if (!alive) return
        MPVLib.setPropertyString("video-unscaled", "no")
        MPVLib.setPropertyBoolean("keepaspect", keepAspect)
        MPVLib.setPropertyDouble("panscan", if (crop) 1.0 else 0.0)
        MPVLib.setPropertyDouble("video-zoom", kotlin.math.ln(zoom.toDouble()) / kotlin.math.ln(2.0))
        if (loaded) updateHdrOutput()
        if (loaded && configuredPictureSettings.libraryShaderId != null) applyLibraryShader()
    }

    /** Native GPU color controls affect video pixels without CPU filters or source reloads. */
    internal fun setPictureSettings(settings: PictureSettings, hdrSettings: PictureSettings = PictureSettings()) {
        val normalized = settings.normalized()
        val hdr = hdrSettings.hdrControls()
        val previous = configuredPictureSettings
        val previousHdr = configuredHdrSettings
        if (released || previous == normalized && previousHdr == hdr) return
        configuredPictureSettings = normalized
        configuredHdrSettings = hdr
        main.removeCallbacks(previewPicture)
        if (alive && loaded) {
            val now = SystemClock.uptimeMillis()
            val deadline = when {
                pictureSignal.hdr -> nextHdrPreviewMs.takeIf {
                    !hdr.isNeutral && !previousHdr.isNeutral && now < it
                }
                deferMpvSharpness(previous, normalized, now, nextSharpnessPreviewMs) -> nextSharpnessPreviewMs
                deferMpvDeviceColor(previous, normalized, now, nextDeviceColorPreviewMs) -> nextDeviceColorPreviewMs
                else -> null
            }
            if (deadline != null) {
                main.postAtTime(previewPicture, deadline)
                return
            }
            if (pictureSignal.hdr && previousHdr != hdr) nextHdrPreviewMs = now + 100L
        }
        if (alive && loaded) updateHdrOutput()
        applyPictureSettings()
    }

    internal fun colorMatchingSupportNote(): String? = mpvColorMatchingSupportNote(
        alive && !released && loaded && surfaceAttached,
        item?.localConfiguration?.drmConfiguration != null, MPVLib::getPropertyString)

    internal fun colorMatchingReady(): Boolean = colorMatchingSupportNote() == null &&
        nativeFirstFrameSeen && status == Player.STATE_READY && !nativePaused &&
        shaderChain.deviceColorReady(configuredPictureSettings.deviceColor) &&
        MPVLib.getPropertyBoolean("seeking") != true

    private fun applyPictureSettings() {
        if (!alive || released) return
        refreshPictureSignal()
        val eligible = loaded && surfaceAttached && item?.localConfiguration?.drmConfiguration == null &&
            pictureSignal == MpvPictureSignal.SDR
        val effective = effectiveMpvPictureSettings(configuredPictureSettings, eligible, MPVLib::getPropertyString)
        if (effective.sharpness != appliedEqualizer?.sharpness && effective.sharpness > 0)
            nextSharpnessPreviewMs = SystemClock.uptimeMillis() + 100L
        if (effective.deviceColor != appliedEqualizer?.deviceColor && !effective.deviceColor.isNeutral)
            nextDeviceColorPreviewMs = SystemClock.uptimeMillis() + 100L
        if (appliedEqualizer?.brightness != effective.brightness)
            MPVLib.setPropertyDouble("brightness", effective.brightness.toDouble())
        if (appliedEqualizer?.contrast != effective.contrast)
            MPVLib.setPropertyDouble("contrast", effective.contrast.toDouble())
        if (appliedEqualizer?.saturation != effective.saturation)
            MPVLib.setPropertyDouble("saturation", effective.saturation.toDouble())
        appliedEqualizer = effective
        applyLibraryShader()
        updateHdrEffects()
    }

    private fun refreshPictureSignal() {
        if (loaded && !stopRequested && item?.localConfiguration?.drmConfiguration == null) {
            pictureSignal = mpvPictureSignal(pictureSignal, MPVLib::getPropertyString)
        }
    }

    private fun updateHdrEffects() {
        val eligible = loaded && !stopRequested && surfaceAttached && !released && pictureSignal.hdr &&
            item?.localConfiguration?.drmConfiguration == null && !directHdr.active
        val controls = mpvHdrAdjustment(pictureSignal, configuredHdrSettings, eligible && !hdrPictureRejected)
        val lift = currentMidtoneProfile.takeIf { eligible && pictureSignal == MpvPictureSignal.PQ }
        shaderChain.setHdrMidtones(lift, controls)
        if (lift == null && controls == null) hdrDropGuard.reset()
    }

    private fun rejectHdrPicture() {
        if (released || hdrPictureRejected) return
        hdrPictureRejected = true
        updateHdrEffects()
        if (alive && loaded && surfaceAttached) updateHdrOutput()
        onHdrPictureUnavailable?.invoke()
    }

    private fun applyLibraryShader() {
        val eligible = loaded && surfaceAttached && item?.localConfiguration?.drmConfiguration == null &&
            pictureSignal == MpvPictureSignal.SDR && !mpvHdrVideo(MPVLib::getPropertyString)
        if (!loaded || !surfaceAttached || eligible || item?.localConfiguration?.drmConfiguration != null) clearMidtones()
        val requested = configuredPictureSettings.libraryShaderId.takeIf { eligible }
        val id = effectivePlezyShader(requested, MPVLib::getPropertyString)
        val size = if (id == null) ShaderFrameSize(0, 0, 0, 0) else ShaderFrameSize(
            MPVLib.getPropertyInt("video-params/w") ?: 0, MPVLib.getPropertyInt("video-params/h") ?: 0,
            surfaceSize.width.takeIf { it > 0 } ?: MPVLib.getPropertyInt("osd-dimensions/w") ?: 0,
            surfaceSize.height.takeIf { it > 0 } ?: MPVLib.getPropertyInt("osd-dimensions/h") ?: 0)
        val zoomed = configuredVideoLayout?.let { it.second || it.third > 1f } == true
        // Raw decoded dimensions are not the rotated NATIVE geometry used by the shader.
        // Let its OUTPUT predicate decide when rotation makes this early check ambiguous.
        val rotatedQuality = id == "plezy/quality_upscale" &&
            (MPVLib.getPropertyInt("video-params/rotate") ?: 0) % 360 != 0
        val effective = id?.takeIf { minOf(size.width, size.height, size.outputWidth, size.outputHeight) > 0 &&
            !size.allPassesInactive(it, zoomed || rotatedQuality) }
        shaderChain.select(effective)
        // Legacy redTone remains in preferences but is no longer applied.
        shaderChain.setRedTone(0)
        applySpatialEffects(eligible)
        shaderChain.setDeviceColor(effectiveMpvDeviceColor(configuredPictureSettings.deviceColor,
            eligible, item?.localConfiguration?.drmConfiguration != null, MPVLib::getPropertyString))
    }

    /** Switch the existing MAIN hook only. Never replace the source, surface or user settings. */
    internal fun setSpatialLoadMode(mode: SpatialLoadMode) {
        if (released || spatialMode == mode) return
        spatialMode = mode
        if (alive) applySpatialEffects(spatialVideo() != null)
    }

    private fun applySpatialEffects(eligible: Boolean) {
        // Select the first hook before MPV compiles it. Switching immediately after
        // the first frame can stall UHD playback on the SHIELD.
        if (eligible && !nativeFirstFrameSeen && configuredPictureSettings.hasSpatialEffects) {
            val video = decodedSdrVideo ?: return
            spatialMode = startupBudget.initialMode(video.width, video.height, video.fps, playback.speed)
        }
        if (!eligible || spatialMode == SpatialLoadMode.BYPASS) {
            shaderChain.setSpatialEffects(0, mode = SpatialLoadMode.BYPASS)
            return
        }
        val noise = sdrDarkNoise(configuredPictureSettings.darkNoise, MPVLib::getPropertyString)
        val balanced = mpvBalancedSdrApplies(configuredPictureSettings.balanced, eligible, MPVLib::getPropertyString)
        val sharpness = mpvSdrSharpness(configuredPictureSettings.sharpness, eligible, MPVLib::getPropertyString)
        shaderChain.setSpatialEffects(noise, balanced, sharpness, mode = spatialMode)
    }

    private fun setShaderPaths(paths: List<File>) {
        if (activeHdrMidtones || activeHdrPicture) hdrDropGuard.installed(SystemClock.elapsedRealtime())
        // Only GPU errors are needed for shader fallback. Keep streams, demuxers and all other logs disabled.
        val shadersEnabled = paths.isNotEmpty()
        MPVLib.setPropertyString("msg-level", if (shadersEnabled) "all=no,vo/gpu=error" else "all=no")
        val value = paths.joinToString(":") { it.absolutePath }
        MPVLib.setPropertyString("glsl-shaders", value)
        if (shadersEnabled && MPVLib.getPropertyString("glsl-shaders") != value) shaderChain.rendererFailed()
    }

    private fun setDirectHostFit(fit: Boolean) {
        if (wantsDirectHostFit == fit) return
        wantsDirectHostFit = fit
        onDirectHostFitChanged?.invoke(fit)
    }

    private fun leaveDirectHdr(attached: Boolean, failed: Boolean = false, keepHostFit: Boolean = false) {
        if (!keepHostFit) setDirectHostFit(false)
        if (!directHdr.active) return
        redrawPausedDirectSurface = loaded && !stopRequested && nativePaused && status != Player.STATE_ENDED
        main.removeCallbacks(verifyHdrWindow)
        directHdr.leave(attached, failed)
        if (attached) restorePausedDirectSurface()
    }

    private fun restorePausedDirectSurface() {
        if (!redrawPausedDirectSurface) return
        val generation = loadGeneration
        main.post {
            if (!redrawPausedDirectSurface || generation != loadGeneration) return@post
            redrawPausedDirectSurface = false
            if (!alive || released || !loaded || stopRequested || !surfaceAttached || directHdr.active || !nativePaused ||
                MPVLib.getPropertyBoolean("pause") != true || MPVLib.getPropertyBoolean("seeking") == true) return@post
            val position = MPVLib.getPropertyDouble("time-pos")?.takeIf { it.isFinite() && it >= 0 } ?: return@post
            MPVLib.command(arrayOf("seek", position.toString(), "absolute+exact"))
        }
    }

    private fun directHdrEligible(view: SurfaceView): Boolean {
        if (!view.holder.surface.isValid ||
            configuredVideoLayout != Triple(true, false, 1f) || playbackProfile.hardwareDecoder == "no") return false
        val videoTrack = nativeTracks.singleOrNull { it.type == "video" && it.selected } ?: return false
        if (videoTrack.codec !in playbackProfile.hardwareCodecs ||
            !MpvDirectHdr.allowsCaption(nativeTracks.filter { it.type == "sub" && it.selected }.map { it.codec },
                nativeSubtitleVisibility)) return false
        if (MPVLib.getPropertyInt("video-params/rotate") != 0) return false
        @Suppress("DEPRECATION")
        return view.display?.takeIf { it.isValid }?.hdrCapabilities?.supportedHdrTypes
            ?.contains(android.view.Display.HdrCapabilities.HDR_TYPE_HDR10) == true
    }

    private fun recoverStalledHdrOutput(): Boolean {
        if (!hdrTransition.pending) return false
        // The UI clock also advances when frozen for pause or buffering. Only
        // use mpv's own clock here. HDR transitions are direct-file only.
        val nativeMs = MPVLib.getPropertyDouble("time-pos")?.takeIf { it.isFinite() && it >= 0 }
            ?.let { (it * 1_000).toLong() }
        val resumeMs = hdrTransition.recoveryPosition(SystemClock.elapsedRealtime(), nativeMs,
            readiness.restartPending, requestedPlay && !nativePaused && !focusSuppressed &&
                surfaceAttached && !readiness.cachePaused && failure == null,
            bufferedMs - positionMs) ?: return false
        // Retry this item once on the original GPU/copy path using the same tracks,
        // credentials and play intent. A later movie can negotiate HDR again.
        android.util.Log.w("ShyniflexPlayback", "stage=hdr_restart_recovery engine=mpv")
        pendingStartMs = resumeMs
        if (hdrOutput.active && !midtonesRejected && !directHdr.active && allowHdrMidtones) {
            // The new GPU path stalled. Preserve one chance for the embedded
            // hardware path, but never apply the midtone shader to this source again.
            midtonesRejected = true
            clearMidtones()
            hdrOutput.fallback(surfaceAttached)
            hdrTransition.newSource()
        }
        leaveDirectHdr(surfaceAttached, failed = true)
        hdrOutput.reset(surfaceAttached)
        handlePrepare()
        invalidateState()
        return true
    }

    private fun updateHdrOutput() {
        refreshPictureSignal()
        // A decoder can report new metadata during a seek. Do not keep a PQ
        // transform installed until PLAYBACK_RESTART on an incompatible frame.
        if (shaderChain.hdrMidtonesRequested && (!loaded || stopRequested || !surfaceAttached ||
                item?.localConfiguration?.drmConfiguration != null || !supportsMidtoneVideo())) clearMidtones()
        if (!loaded || !surfaceAttached || stopRequested || !seekable || isServerConverted ||
            hdrTransition.rejected || item?.localConfiguration?.drmConfiguration != null) return
        // video-params, track-list and surface changes arrive during the initial
        // seek. Replacing the VO then can interrupt the very first native restart.
        // PLAYBACK_RESTART (or cache recovery) re-evaluates the current metadata.
        if (!nativeFirstFrameSeen || !readiness.ready || status != Player.STATE_READY ||
            MPVLib.getPropertyBoolean("seeking") == true) return
        val uri = item?.localConfiguration?.uri ?: return
        val path = MPVLib.getPropertyString("path") ?: return
        if (path != expectedNativePath && !(uri.scheme == "file" && path == uri.path)) return
        val view = output as? SurfaceView ?: return
        val gamma = MPVLib.getPropertyString("video-params/gamma")
        val primaries = MPVLib.getPropertyString("video-params/primaries")
        // mediacodec_embed bypasses shaders. Leave it only on a real HDR edit.
        // Further slider movements must not reopen a UHD decoder or window.
        val manual = pictureSignal.hdr && !configuredHdrSettings.isNeutral && !hdrPictureRejected
        if (manual && directHdr.active) {
            leaveDirectHdr(true)
            updateHdrEffects()
        }
        // An existing direct display path stays stable. Prefer a PQ GPU surface
        // only when both the stream and display support the single-pass lift.
        if (!directHdr.active && tryMidtones(view)) {
            setDirectHostFit(false)
            return
        }
        clearMidtones()
        val layoutAllowed = configuredVideoLayout == Triple(true, false, 1f)
        if (!layoutAllowed) leaveDirectHdr(true)
        if (gamma.isNullOrBlank() || (gamma == "pq" && primaries.isNullOrBlank())) return
        val eligible = !manual && gamma == "pq" && primaries == "bt.2020" &&
            !directHdr.rejected && directHdrEligible(view)
        val playing = requestedPlay && !nativePaused && !focusSuppressed
        val hardwareGpu = eligible && !directHdr.active && when (MPVLib.getPropertyString("hwdec-current")) {
            "mediacodec-copy", "mediacodec" -> true
            else -> false
        }
        val mayFit = eligible && (directHdr.active || playing && (hardwareGpu || wantsDirectHostFit))
        val layout = MpvDirectHdr.layout(mayFit, video.width, video.height, view.width, view.height)
        setDirectHostFit(layout != MpvDirectHdr.Layout.GPU)
        if (directHdr.active) {
            if (layout == MpvDirectHdr.Layout.DIRECT) return
            // The same video-params can be described differently by copy and
            // direct decoders. A mismatch must not cause a per-frame VO loop.
            // A SurfaceView awaiting layout during rotation is retriable.
            val waiting = layout == MpvDirectHdr.Layout.WAIT_FOR_FIT
            leaveDirectHdr(true, failed = !waiting, keepHostFit = waiting)
        } else if (layout == MpvDirectHdr.Layout.DIRECT && hardwareGpu && playing) {
            updateHdrEffects()
            // Only enter on a playing frame. After a paused surface reattach
            // the original GPU path redraws the retained position first.
            main.removeCallbacks(verifyHdrWindow)
            hdrTransition.begin(positionMs)
            directHdr.enter()
            main.postDelayed(verifyHdrWindow, 3_000)
            return
        }
        val wasActive = hdrOutput.active
        hdrOutput.update(gamma, primaries,
            { MpvHdrDisplay.format(view.display) }, true)
        if (!wasActive && hdrOutput.active) {
            hdrTransition.begin(positionMs)
            main.removeCallbacks(verifyHdrWindow)
            main.postDelayed(verifyHdrWindow, 3_000)
        }
    }

    private fun monitorHdrDrops() {
        if ((!hdrOutput.active && !activeHdrPicture) || !surfaceAttached || !requestedPlay || nativePaused || focusSuppressed ||
            !readiness.ready || status != Player.STATE_READY || failure != null) {
            hdrDropGuard.reset()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!hdrDropGuard.due(now)) return
        if (MPVLib.getPropertyBoolean("seeking") == true) {
            hdrDropGuard.reset()
            return
        }
        if (hdrDropGuard.observe(now, spatialDroppedFrames(),
                MPVLib.getPropertyDouble("container-fps"), playback.speed)) {
            if (activeHdrPicture) rejectHdrPicture() else rejectMidtones()
        }
    }

    private fun clearMidtones() {
        if (!activeHdrPicture) hdrDropGuard.reset()
        hdrDisplayListener.observe(null)
        hdrPreview.output(null)
    }

    private fun supportsMidtoneVideo(): Boolean = mpvMidtoneVideo(
        allowHdrMidtones && !midtonesRejected && playbackProfile.hardwareDecoder != "no",
        playbackProfile.hardwareCodecs, MPVLib::getPropertyString)

    private fun rejectMidtones() {
        midtonesRejected = true
        clearMidtones()
        if (alive && !released && surfaceAttached) updateHdrOutput()
    }

    private fun onHdrDisplayChanged() {
        if (!alive || released || !surfaceAttached) return
        val display = (output as? SurfaceView)?.display
        if (HdrMidtones.forDisplay(display) == null) {
            clearMidtones()
            hdrTransition.cancel()
            main.removeCallbacks(verifyHdrWindow)
            hdrOutput.reset(true)
        }
        updateHdrOutput()
    }

    /** Never replace the decoder. The output hook can only run with a verified
     * HDR10 GPU window. Failed or unavailable windows retain the ordinary route. */
    private fun tryMidtones(view: SurfaceView): Boolean {
        if (!view.holder.surface.isValid || !supportsMidtoneVideo()) return false
        val display = view.display ?: return false
        val profile = HdrMidtones.forDisplay(display) ?: return false
        val format = try { MpvHdrDisplay.format(display) } catch (_: RuntimeException) { null } ?: return false
        val wasActive = hdrOutput.active
        hdrOutput.update("pq", "bt.2020", { format }, true)
        if (!hdrOutput.active) return false
        if (!wasActive) {
            hdrTransition.begin(positionMs)
            main.removeCallbacks(verifyHdrWindow)
            main.postDelayed(verifyHdrWindow, 3_000)
        }
        hdrDisplayListener.observe(display)
        if (mpvMidtoneOutput(MPVLib::getPropertyString)) {
            hdrPreview.output(profile)
        } else {
            hdrPreview.output(null)
        }
        return true
    }

    private fun attach(surface: Surface) {
        if (!alive || !surface.isValid) return
        MPVLib.attachSurface(surface); surfaceAttached = true
        MPVLib.setPropertyString("vo", "gpu")
        MPVLib.setPropertyBoolean("force-window", true)
        if (surfaceSize.width > 0 && surfaceSize.height > 0) MPVLib.setPropertyString("android-surface-size", "${surfaceSize.width}x${surfaceSize.height}")
        configuredVideoLayout?.let { setVideoLayout(it.first, it.second, it.third) }
        updateHdrOutput()
        applyPictureSettings()
        restorePausedDirectSurface()
    }
    private fun detach() {
        clearMidtones()
        hdrTransition.cancel()
        if (alive && surfaceAttached) {
            leaveDirectHdr(false)
            MPVLib.setPropertyString("vo", "null")
            main.removeCallbacks(verifyHdrWindow)
            hdrOutput.reset(false)
            MPVLib.setPropertyBoolean("force-window", false)
            MPVLib.detachSurface()
        }
        surfaceAttached = false
        applyPictureSettings()
        ownedSurface?.release(); ownedSurface = null
    }
    private fun clearOutput() {
        (output as? SurfaceView)?.removeOnLayoutChangeListener(onDirectLayout)
        holder?.removeCallback(this); holder = null
        if (texture?.surfaceTextureListener === this) texture?.surfaceTextureListener = null
        texture = null; detach(); output = null; surfaceSize = Size.ZERO
    }
    override fun surfaceCreated(holder: SurfaceHolder) { if (this.holder === holder) attach(holder.surface) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (this.holder !== holder || !alive) return
        surfaceSize = Size(width, height); MPVLib.setPropertyString("android-surface-size", "${width}x$height"); invalidateState()
        if (loaded) updateHdrOutput()
        if (loaded && configuredPictureSettings.libraryShaderId != null) applyLibraryShader()
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { if (this.holder === holder) { detach(); surfaceSize = Size.ZERO; invalidateState() } }
    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceSize = Size(width, height); ownedSurface = Surface(surface); attach(ownedSurface!!); invalidateState()
    }
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceSize = Size(width, height); if (alive) MPVLib.setPropertyString("android-surface-size", "${width}x$height"); invalidateState()
        if (alive && loaded && configuredPictureSettings.libraryShaderId != null) applyLibraryShader()
    }
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean { detach(); surfaceSize = Size.ZERO; return true }
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun currentPositionValue(): Long {
        val elapsed = if (loaded && readiness.ready && requestedPlay && !nativePaused && !focusSuppressed && status == Player.STATE_READY) SystemClock.elapsedRealtime() - positionUpdatedAt else 0
        val value = positionMs + (elapsed * playback.speed).toLong()
        return if (durationMs > 0) value.coerceIn(0, durationMs) else value.coerceAtLeast(0)
    }
    private fun freezePlaybackClock() {
        positionMs = currentPositionValue()
        positionUpdatedAt = SystemClock.elapsedRealtime()
    }
    private fun synchronizeNativePosition() {
        MPVLib.getPropertyDouble("time-pos")?.takeIf { it.isFinite() && it >= 0 }?.let { nativeTime ->
            val nativePosition = (nativeTime * 1000).toLong()
            positionMs = hlsTimeline?.sourcePosition(nativePosition) ?: conversionTimeline?.sourcePosition(nativePosition) ?: nativePosition
        }
        positionUpdatedAt = SystemClock.elapsedRealtime()
    }
    private fun updatePlaybackReadiness() {
        if (!readiness.ready) hdrDropGuard.reset()
        if (!loaded || stopRequested || failure != null || status == Player.STATE_ENDED || status == Player.STATE_IDLE) return
        status = if (readiness.ready) Player.STATE_READY else Player.STATE_BUFFERING
        loading = !readiness.ready
    }
    private fun resetRebufferWait() {
        rebufferPolicy.reset()?.let { MPVLib.setPropertyDouble("cache-pause-wait", it.toDouble()) }
    }

    private fun updateRebufferWait(cachePaused: Boolean = readiness.cachePaused) {
        val scheme = item?.localConfiguration?.uri?.scheme
        val eligible = loaded && nativeFirstFrameSeen && requestedPlay && !focusSuppressed &&
            !readiness.restartPending && !stopRequested && failure == null && status != Player.STATE_ENDED &&
            (!isServerConverted || hlsTimeline != null) && (scheme == "https" || scheme == "http") &&
            MPVLib.getPropertyBoolean("seeking") == false && MPVLib.getPropertyBoolean("eof-reached") == false
        rebufferPolicy.observe(SystemClock.elapsedRealtime(), cachePaused, eligible,
            progressing = eligible && readiness.ready && !nativePaused)?.let {
            MPVLib.setPropertyDouble("cache-pause-wait", it.toDouble())
        }
    }
    private fun requestFocus(): Boolean {
        if (!handleFocus || gain == 0f) return true
        if (focused) return true
        focused = audio.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return focused
    }
    private fun abandonFocus() { if (focused || focusSuppressed) audio.abandonAudioFocusRequest(focusRequest); focused = false; ducked = false }
    private fun applyGain() { if (alive) MPVLib.setPropertyDouble("volume", (gain * if (ducked) 20 else 100).toDouble()) }
    private fun sourceDuration(nativeDurationSeconds: Double?): Long =
        if (hlsTimeline != null) hlsTimeline.duration() ?: C.TIME_UNSET
        else if (isServerConverted) conversionTimeline?.duration(MpvSourceDuration.nativeMilliseconds(nativeDurationSeconds)) ?: C.TIME_UNSET
        else originalDuration.observe(nativeDurationSeconds) ?: C.TIME_UNSET

    /** Main-thread reconciliation for hosts; never infers EOF from the progress clock. */
    fun reconcilePlaybackCompletion(): Boolean {
        if (!alive || released) return false
        if (reconcileNativeEof()) invalidateState()
        return status == Player.STATE_ENDED
    }

    private fun reconcileNativeEof(observedEof: Boolean? = null): Boolean {
        if (cachedHlsSeek != null) return false
        if (!loaded || stopRequested || status == Player.STATE_ENDED || !isExpectedNativeSource()) return false
        val eof = MPVLib.getPropertyBoolean("eof-reached") ?: observedEof
        if (eof != true) return false
        val seeking = MPVLib.getPropertyBoolean("seeking") == true
        eofState.nativeSeekingChanged(seeking)
        if (!eofState.confirm(loaded, stopRequested, eof, seeking)) return false
        if (hlsTimeline != null) {
            synchronizeNativePosition()
            if (!hlsTimeline.acceptsEof(positionMs)) {
                status = Player.STATE_IDLE; loading = false; stopRequested = true
                failure = PlaybackException("변환 영상 연결이 끝났습니다. 같은 위치에서 다시 연결해 주세요.", null,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
                main.removeCallbacks(eofCheck); abandonFocus()
                return true
            }
        }
        status = Player.STATE_ENDED; loading = false
        if (durationMs > 0) positionMs = durationMs
        positionUpdatedAt = SystemClock.elapsedRealtime()
        main.removeCallbacks(eofCheck)
        abandonFocus()
        return true
    }

    private fun isExpectedNativeSource(): Boolean {
        if (!isServerConverted) return true
        val path = MPVLib.getPropertyString("path")
        return path == null || expectedNativePath == null || path == expectedNativePath
    }

    private fun dispatch(action: () -> Unit) { main.post { if (alive && !released) action() } }
    private fun scheduleStateUpdate() {
        if (stateUpdatePosted) return
        stateUpdatePosted = true
        // Position/cache observations often arrive together. Controls and EOF
        // still publish immediately; these numeric updates share one UI frame.
        main.postDelayed(stateUpdate, 16)
    }
    private fun dispatchNative(action: () -> Unit) {
        val generation = loadGeneration
        main.post { if (alive && !released && generation == loadGeneration) action() }
    }
    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()

    companion object {
        private val OWNER_LOCK = Any()
        private var owner: MpvPlayer? = null
        private fun seconds(milliseconds: Long) = String.format(Locale.ROOT, "%.3f", milliseconds / 1000.0)
        private val COMMANDS = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SET_SPEED_AND_PITCH,
            Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS, Player.COMMAND_SET_VOLUME, Player.COMMAND_GET_VOLUME,
            Player.COMMAND_GET_AUDIO_ATTRIBUTES, Player.COMMAND_SET_AUDIO_ATTRIBUTES, Player.COMMAND_SET_VIDEO_SURFACE,
            Player.COMMAND_GET_TEXT, Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_MEDIA_ITEMS_METADATA, Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_GET_TRACKS
        ).build()
        private fun mime(type: String, codec: String): String = when (type) {
            "video" -> when (codec) { "h264" -> MimeTypes.VIDEO_H264; "hevc" -> MimeTypes.VIDEO_H265; "av1" -> MimeTypes.VIDEO_AV1; "vp9" -> MimeTypes.VIDEO_VP9; else -> "video/x-$codec" }
            "audio" -> when (codec) {
                "aac" -> MimeTypes.AUDIO_AAC; "ac3" -> MimeTypes.AUDIO_AC3; "eac3" -> MimeTypes.AUDIO_E_AC3
                "dts" -> MimeTypes.AUDIO_DTS; "truehd" -> MimeTypes.AUDIO_TRUEHD; "flac" -> MimeTypes.AUDIO_FLAC
                "opus" -> MimeTypes.AUDIO_OPUS; "vorbis" -> MimeTypes.AUDIO_VORBIS; "mp3" -> MimeTypes.AUDIO_MPEG
                else -> if (codec.startsWith("pcm_")) MimeTypes.AUDIO_RAW else "audio/x-$codec"
            }
            else -> when (codec) {
                "ass", "ssa" -> MimeTypes.TEXT_SSA; "subrip", "srt" -> MimeTypes.APPLICATION_SUBRIP
                "webvtt", "webvtt-webm" -> MimeTypes.TEXT_VTT; "hdmv_pgs_subtitle" -> MimeTypes.APPLICATION_PGS
                "dvd_subtitle" -> MimeTypes.APPLICATION_VOBSUB; "dvb_subtitle" -> MimeTypes.APPLICATION_DVBSUBS
                "eia_608" -> MimeTypes.APPLICATION_CEA608; "eia_708" -> MimeTypes.APPLICATION_CEA708
                else -> MimeTypes.APPLICATION_SUBRIP
            }
        }
    }
}
