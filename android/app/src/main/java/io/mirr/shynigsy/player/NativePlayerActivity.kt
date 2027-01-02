package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.sourceNeedsNativeEngine

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import io.mirr.shynigsy.player.mpv.ServerConversionTimeline
import io.mirr.shynigsy.player.mpv.MpvPlayer
import io.mirr.shynigsy.player.mpv.exoNativeSubtitleKind
import androidx.media3.ui.PlayerView
import androidx.media3.ui.AspectRatioFrameLayout
import io.mirr.shynigsy.R
import io.mirr.shynigsy.BuildConfig
import io.mirr.shynigsy.deviceDisplayName
import io.mirr.shynigsy.isTelevision
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.applyPlaybackNetworkQuality
import io.mirr.shynigsy.data.currentPlaybackNetwork
import io.mirr.shynigsy.data.cloudAuthenticationError
import io.mirr.shynigsy.data.PlaybackCodecInfo
import io.mirr.shynigsy.data.PlaybackNeighbors
import io.mirr.shynigsy.data.PlaybackMarker
import io.mirr.shynigsy.data.VerifiedMovieParts
import io.mirr.shynigsy.data.MultipartResumeStore
import io.mirr.shynigsy.data.movieProgressLocalOnly
import io.mirr.shynigsy.data.SpoilerAccessRegistry
import io.mirr.shynigsy.data.ApiException
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.data.ShyniClient
import io.mirr.shynigsy.data.SubtitleTrack
import io.mirr.shynigsy.data.hasKnownMediaOrigin
import io.mirr.shynigsy.ui.CinemaAppearancePreferences
import io.mirr.shynigsy.ui.cinemaColorScheme
import io.mirr.shynigsy.player.subtitles.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private fun Player.reconcilePlaybackCompletion(): Boolean =
    (this as? MpvPlayer)?.reconcilePlaybackCompletion() ?: (playbackState == Player.STATE_ENDED)

private fun Player.selectedAudioStreamIndex(): Int? = (this as? MpvPlayer)?.selectedAudioStreamIndex()
private fun Player.subtitleTrackIdForStreamIndex(index: Int): String? =
    (this as? MpvPlayer)?.subtitleTrackIdForStreamIndex(index)

/** MPV decodes media while the original Shyni controls and subtitle Canvas remain native. */
class NativePlayerActivity : AppCompatActivity() {
    private val television by lazy { isTelevision() }
    private var pip: MobilePipController? = null
    // Android may call onPause before it reports automatic PiP entry. A transient
    // pause must not retire the HLS session, the media surface or the progress ticker.
    private val pauseWithoutPip = Runnable {
        if (visible && !isInPictureInPictureMode) suspendBackgroundPlayback()
    }
    private var diagnosticDialog: AlertDialog? = null
    private var lastDiagnosticAt = 0L
    private var diagnosticStartedAt = 0L
    private lateinit var spec: PlaybackSpec
    private lateinit var client: ShyniClient
    private lateinit var playerView: PlayerView
    private lateinit var gestures: Media3GestureView
    private lateinit var lockButton: Button
    private lateinit var segmentSkipButton: Button
    private lateinit var segmentActions: LinearLayout
    private lateinit var creditsNextButton: Button
    private val tvSegmentFocusGate = TvSegmentFocusGate()
    private var remoteSeek: RemoteSeekTimeline? = null
    private var remoteSeekKey = KeyEvent.KEYCODE_UNKNOWN
    private var remoteSeekLastEventAt = 0L
    private val remoteSeekFrame = object : Runnable {
        override fun run() {
            val timeline = remoteSeek ?: return
            val now = SystemClock.elapsedRealtime()
            if (!visible || exiting || !gestures.isSeekGestureActive || now - remoteSeekLastEventAt > 1500) {
                finishRemoteSeeking()
                return
            }
            gestures.previewRemoteSeek(timeline.targetAt(now))
            handler.postDelayed(this, 16)
        }
    }
    private var activeSkipMarker: PlaybackMarker? = null
    private var playerGestureActive = false
    private lateinit var errorPanel: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var subtitleOverlay: PlexSubtitleOverlayView
    private var subtitleTimeline: SubtitleTimeline? = null
    private val convertedSubtitleLoad = ConvertedSubtitleLoad()
    private var subtitleOverlayOwner: SubtitleOverlayOwner? = null
    private data class PreparedEmbeddedOverlay(val track: SubtitleTrack, val timeline: SubtitleTimeline,
        val owner: SubtitleOverlayOwner)
    private var manualEmbeddedOverlay: PreparedEmbeddedOverlay? = null
    private var carriedSubripCue: ManualSubtitleCue? = null
    private var liveSubripIdentity: LiveSubripIdentity? = null
    private var matroskaSubripSeek: MatroskaSubripSeek? = null
    private var recoveringSubripAfterSeek = false
    private val localSubtitleStore by lazy { LocalSubtitleStore(applicationContext) }
    private var localSubtitleOwnerKey: String? = null
    private var localSubtitleRecord: LocalSubtitleRecord? = null
    private var localSubtitleActiveId: String? = null
    private var localSubtitleTimeline: SubtitleTimeline? = null
    private var localSubtitleReadJob: Job? = null
    private var localSubtitleLaunchOwner: String? = null
    private var localSubtitleLaunchRevision = 0
    private var localSubtitleChoiceRevision = 0
    private var restoredLocalSubtitleId: String? = null
    private var subtitlePolicyContentKey: String? = null
    private var subtitleOriginJob: Job? = null
    private var subtitleDefaultAudioLanguage: String? = null
    private var subtitleAudioDefaultOff = false
    private var subtitleAutomaticRestoreRevision: Int? = null
    private var subtitleOriginAttemptedKey: String? = null
    private var subtitleJob: Job? = null
    private var subtitleListJob: Job? = null
    private var subtitleListFailed = false
    private var subtitleManuallySelected = false
    private lateinit var seriesSubtitles: SeriesSubtitlePreferences
    private var deferredSubtitlePreference: SubtitleTrack? = null
    private var deferredConvertedText: PlaybackTrackPreference? = null
    private var deferredSamePart = false
    private var playbackFirstFrameReported = false
    private var subtitleDialog: AlertDialog? = null
    private var pendingTrackDialog: AlertDialog? = null
    private var tvSubtitlePositionDialog: TvSubtitlePositionDialog? = null
    private var subtitleSelectionRevision = 0
    private var externalSubtitleId: Int? = null
    private var embeddedServerSubtitleId: Int? = null
    private var pendingEmbeddedSubtitle: SubtitleTrack? = null
    private var subtitlesEnabled = true
    private var awaitingEmbeddedSubtitle = false
    private var subtitleOffsetMs = 0L
    private var subtitleFont = "system"
    private var subtitleAppearance = PlexSubtitleAppearance()
    private lateinit var subtitleLoader: SubtitleLoader
    private var resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
    private var resizeScale = 1f
    private var resizeNotice: Toast? = null
    private val pictureStore by lazy { PictureSettingsStore(getSharedPreferences("gsy_settings", MODE_PRIVATE)) }
    private var pictureSettings = PictureSettings()
    private var spatialLoad: SpatialLoadPolicy? = null
    private val colorStore by lazy { ColorConsistencyStore(getSharedPreferences("gsy_settings", MODE_PRIVATE)) }
    private var colorSettings = ColorConsistencySettings()
    private var colorDialog: ColorConsistencyDialog? = null
    private var colorSampler: VideoColorSampler? = null
    private var colorSamplerOwner: Player? = null
    private var colorContentKey: String? = null
    private var colorDeviceBypassedKey: String? = null
    private var colorProgress: VideoColorMatchProgress? = null
    private var videoColorAdjustment = VideoColorAdjustment()
    private var pictureDialog: PictureSettingsDialog? = null
    private var hdrPictureSettings = PictureSettings()
    private var hdrMidtonePercent: Int? = null
    private var pendingSdrSave = false
    private var pendingHdrSave = false
    private var pendingColorSave = false
    private val savePictureEdits = Runnable {
        if (pendingColorSave) colorStore.write(colorSettings)
        pendingColorSave = false
        if (pendingSdrSave) pictureStore.writeCurrent(pictureSettings)
        if (pendingHdrSave) {
            pictureStore.writeHdrPicture(hdrPictureSettings)
            pictureStore.writeMidtonePercent(hdrMidtonePercent)
        }
        pendingSdrSave = false
        pendingHdrSave = false
    }
    private var exoPictureEffect: ExoPictureEffect? = null
    private var exoNoiseEffect: ExoDarkNoiseEffect? = null
    private var exoQualityEffect: ExoAndroidQualityEffect? = null
    private var exoQualityOutputSurface: android.view.SurfaceView? = null
    private val exoQualitySurfaceCallback = object : android.view.SurfaceHolder.Callback {
        override fun surfaceCreated(holder: android.view.SurfaceHolder) = Unit
        override fun surfaceDestroyed(holder: android.view.SurfaceHolder) = Unit
        override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {
            handler.post {
                if (exoQualityOutputSurface?.holder === holder) refreshExoQualityTarget()
            }
        }
    }
    private var exoPictureOwner: ExoPlayer? = null
    private var exoMidtones: ExoHdrMidtoneRoute? = null
    private var exoPicturePlan = ExoPictureGraphPlan.NONE
    private var exoPictureSurfaceRebinder: CorrectedExoSurfaceRebinder? = null
    private var exoPictureRestartPending: ExoPlayer? = null
    private var exoPictureRestart: Runnable? = null
    private var hdrSliderRestart: Runnable? = null
    private var exoPictureTextRestore: Pair<String, String>? = null
    private var exoPictureRedraw: Runnable? = null
    private var exoPictureFrameTimeout: Runnable? = null
    private var exoPictureBypassContent: String? = null
    private var player: Player? = null
    // Kept outside PlaybackSpec: it is neither a server marker nor reusable across files.
    private var chapterCreditsOwner: Player? = null
    private var chapterCreditsEvidence: OriginalChapterCredits? = null
    private val chapterCreditsCaptureGate = OriginalChapterCaptureGate()
    private var chapterCreditsRetry: Runnable? = null
    private val mpvSubtitleController = MpvSubtitleController { native -> (player as? MpvPlayer)?.nativeSubtitleVisibility = native }
    private var engineSelectionJob: Job? = null
    private var engineGeneration = 0L
    private var manualExoSelectionPending = false
    private var manualExoProbePending = false
    private var exoSubtitleUnavailable: String? = null
    private var exoNativeDefaultChecked = false
    private var manualNativeTextProbePending = false
    private var manualExoInUse = false
    private var manualExoSourceHasAudio = false
    private var manualExoIgnoreText = false
    private var headerExoInUse = false
    private var mpvHeaderHandoffPending = false
    private var enginePreferenceContentKey: String? = null
    private var enginePreferenceForContent = PlaybackEnginePreference.MPV
    private var exoValidated = false
    private var exoAudioNoticeDialog: AlertDialog? = null
    private var engineChoiceDialog: AlertDialog? = null
    private var pendingAudioNotice: ExoPlayer? = null
    private var engineAudioTrackNumber: Pair<String, Int>? = null
    private val exoNetworkRecoveryPolicy = ExoNetworkRecoveryPolicy()
    private var exoNetworkRecoveryContentKey: String? = null
    private var pendingExoNetworkRecovery: Runnable? = null
    private var exoNetworkRecoveryOwner: ExoPlayer? = null
    private var exoNetworkRecoveryError: PlaybackException? = null
    private var pendingExoTextSeekTarget: Long? = null
    private var pendingExoTextSeekIntent: Boolean? = null
    private var committedExoTextSeekIntent: Boolean? = null
    private var forceMpvSession: String? = null
    private var mpvProbePending = false
    private var mpvProbeJob: Job? = null
    private var finishMpvProbe: (() -> Unit)? = null
    private var exoRestoreSubtitlePending = false
    private data class EngineCandidate(val info: PlaybackCodecInfo, val subtitles: List<SubtitleTrack>)
    private var speed = 1f
    private var exoAudioPassthroughBypassContent: String? = null
    private val studyRepeat = LanguageStudyRepeat()
    private var studyContentKey: String? = null
    private var studyAutoOpenedContent: String? = null
    private var studySentenceSourceKey: String? = null
    private var studySentenceOffsetMs = 0L
    private var studyDialog: LanguageStudyDialog? = null
    private lateinit var studySecondaryOverlay: PlexSubtitleOverlayView
    private var studySecondaryOffsetMs = 0L
    private var studySecondaryAtTop = true
    private val studySecondary by lazy {
        LanguageStudySecondary(this, scope, ::updateStudySecondaryText, ::toast) {
            val owner = localSubtitleOwnerKey
            owner != null && ::client.isInitialized && localSubtitleCurrent(owner, client.token)
        }
    }
    private var conversionLoading = false
    private var conversionJob: Job? = null
    private var conversionResumeWhenVisible: Boolean? = null
    private var conversionRestore: ConversionRestore? = null
    private val continuousPlaybackGate = ContinuousPlaybackGate()
    // Kept until the replacement renders, so a failure returns to the completed series.
    private var continuousPrevious: ConversionRestore? = null
    private var continuousLoadingOverlay: View? = null
    private var playbackNeighbors: PlaybackNeighbors? = null
    private var neighborVideoSize: Pair<Int, Int>? = null
    private var retryEpisodeStart: (() -> Unit)? = null
    private var neighborsJob: Job? = null
    private var navigationLoading = false
    private var playbackMetadataJob: Job? = null
    private var moviePartsJob: Job? = null
    private var moviePartsKey: String? = null
    private var moviePartsResolved = false
    private var movieParts: VerifiedMovieParts? = null
    private var waitingForMoviePartsAtEnd = false
    private var movieRevisionJob: Job? = null
    private var movieRevisionKey: String? = null
    private var waitingForMovieRevisionAtEnd = false
    private var movieRevisionFirstPassComplete = false
    private var movieServerConflict = false
    private var movieAutomaticResumeConfirmed = false
    // An empty value means the latest successful server write returned no verifiable revision.
    private val movieServerRevisions = ConcurrentHashMap<String, String>()
    private val multipartResumeStore by lazy { MultipartResumeStore(this) }
    private val playbackMetadataGate = PlaybackMetadataGate()
    private var pendingAudioPreference: PlaybackTrackPreference? = null
    private var pendingTextPreference: PlaybackTrackPreference? = null
    private var unlockKeyPending = false
    private var lastPosition = 0L
    private var lastDuration = 0L
    private var prepared = false
    private var completed = false
    private var endingAfterCompletion = false
    private val watchedReached = ConcurrentHashMap.newKeySet<String>()
    private val watchedConfirmed = ConcurrentHashMap.newKeySet<String>()
    private val watchedQueued = ConcurrentHashMap.newKeySet<String>()
    private val localCompletionReceipts = ConcurrentHashMap.newKeySet<Long>()
    private val watchedAttemptAt = mutableMapOf<String, Long>()
    private val progressChoiceRevisions = mutableMapOf<String, Long>()
    private val completionGates = mutableMapOf<String, PlaybackCompletionGate>()
    private var visible = false
    private var activityStarted = false
    private var spoilerReauthenticationJob: Job? = null
    private var spoilerRotationJob: Job? = null
    private var spoilerRecovery: ConversionRestore? = null
    private var spoilerPreparing = false
    private val playbackAuthentication = PlaybackAuthenticationEpoch()
    private val presenceLifecycle: PlaybackPresenceLifecycle by lazy {
        PlaybackPresenceLifecycle(open = { source, onForceStop ->
            val label = deviceDisplayName(android.os.Build.MANUFACTURER, android.os.Build.MODEL, television)
                .removeSuffix(if (television) " (shyniflex TV)" else " (shyniflex)")
            client.createPlaybackPresence(source, label, if (television) "tv" else "mobile", onForceStop)?.let { connection ->
                object : PlaybackPresenceConnection {
                    override fun update(positionMs: Long, durationMs: Long, state: String) =
                        connection.update(positionMs, durationMs, state)
                    override fun close(endSession: Boolean) = connection.close(endSession)
                }
            }
        }, onForceStop = { source, revision, _ ->
            handler.post {
                if (!isDestroyed && !exiting && ::spec.isInitialized &&
                    samePlaybackPresenceSource(source, spec) && presenceLifecycle.isCurrent(source, revision)) {
                    toast("서버에서 재생을 중지했습니다.")
                    leavePlayer()
                }
            }
        })
    }
    @Volatile private var progressDeliveryJob: Job? = null
    private var exiting = false
    private var refreshing = false
    private var resumeWhenVisible = true
    private var suspendPlaybackCandidate: PlaybackSpec? = null
    private var needsForegroundReconnect = false
    private var foregroundReconnectJob: Job? = null
    private var foregroundReconnectRevision = 0L
    private var foregroundReconnectAuthentication: Long? = null
    private var suspendedAudioStreamIndex: Int? = null
    private var watchedMs = 0L
    private var watchingSince: Long? = null
    private var lastSyncAt = 0L
    private var syncErrorShown: String? = null
    private var pendingSeek: Long? = null
    private var subtitleDragOrigin: PlexSubtitleAppearance? = null
    private var subtitleDragBounds: SubtitleDragBounds? = null
    private var subtitleDragOffset: SubtitleDragOffset? = null
    private val handler = Handler(Looper.getMainLooper())
    private val engineSelectionTimeout = Runnable {
        engineSelectionJob?.cancel(); engineSelectionJob = null
        manualExoSelectionPending = false
        if (player == null && !exiting && !isDestroyed && ::spec.isInitialized && ::client.isInitialized &&
            !closeLockedSpoilerPlayback()) {
            val exo = enginePreferenceForContent == PlaybackEnginePreference.EXO
            startPreparedPlayer(null, exo, manualExo = exo)
        }
    }
    private val engineProbeTimeout = Runnable { finishMpvProbe?.invoke() }
    private val hideUnlock = Runnable { if (::gestures.isInitialized && gestures.locked) hideLockControl() }
    private val conversionTimeout = Runnable { restoreConversion("영상 응답 시간이 초과되었습니다.") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val progressScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hlsSessions = HlsSessionOwnership()
    private val hlsSeekQueue = HlsSeekQueue()
    private var hlsSeekJob: Job? = null
    private var hlsKeepaliveJob: Job? = null
    private var playerTransportSpec: PlaybackSpec? = null
    private var hlsInternalPause = false
    private var hlsBackgroundAt: Long? = null
    private var hlsRecoveryClientSession: String? = null
    private var cloudSourceJob: Job? = null
    private var cloudRefreshJob: Job? = null
    private var cloudActiveJob: Job? = null
    private var cloudSourceEpoch = 0L
    private var cloudRefreshInFlight = false
    private var cloudAuthRefreshPending = false
    private var cloudActiveGeneration: String? = null
    private var cloudAuthContentKey: String? = null
    private var cloudAuthRecoveryGeneration: String? = null
    private var cloudAuthRecoveryAttempts = 0
    private val updates = PlaybackProgressQueue<ProgressUpdate>()
    private val fontPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                val font = withContext(Dispatchers.IO) { SubtitleFontStore(this@NativePlayerActivity).importFont(uri) }
                subtitleFont = font.key
                applySubtitleStyle()
                toast("${font.label} 글꼴을 적용했습니다.")
            } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (error: Exception) {
                toast(error.message ?: "글꼴을 불러오지 못했습니다. TTF 또는 OTF 파일을 선택하세요.")
            }
        }
    }
    private val localSubtitlePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        receiveLocalSubtitleResult(result.resultCode, result.data)
    }
    private val studySubtitlePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val owner = result.data?.getStringExtra(SubtitleImportActivity.EXTRA_OWNER_KEY)
            val id = result.data?.getStringExtra(SubtitleImportActivity.EXTRA_SUBTITLE_ID)
            if (owner != null && id != null) studySecondary.acceptImported(owner, id)
        }
    }
    private val onlineSubtitlePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        receiveLocalSubtitleResult(result.resultCode, result.data)
    }

    private data class ProgressUpdate(val spec: PlaybackSpec, val position: Long, val duration: Long,
        val state: String, val watched: Long, val acknowledgement: CompletableDeferred<Boolean>? = null,
        val thresholdAttempt: Boolean = false, val completionEligible: Boolean = false,
        val localOnly: Boolean = false,
        val writeLocalFirst: Boolean = false,
        val clearLocalOnServerSuccess: Boolean = false,
        val authenticationEpoch: Long = 0, val accountScope: String? = null,
        val privateGrantRevision: Long? = null, val choiceRevision: Long = 0,
        val localCompletionSequence: Long? = null)

    private data class ConversionRestore(val spec: PlaybackSpec, val position: Long, val playing: Boolean,
        val subtitle: SubtitleTrack?, val audio: PlaybackTrackPreference?, val text: PlaybackTrackPreference?,
        val audioIndex: Int?, val duration: Long, val subtitleEnabled: Boolean, val subtitleManual: Boolean,
        val localSubtitle: String?)

    private val ticker = object : Runnable {
        override fun run() {
            if (exiting || !visible) return
            if (closeLockedSpoilerPlayback()) return
            pip?.refresh()
            ensureSpoilerPlaybackReauthentication()
            val active = player
            if (active != null) samplePlaybackDiagnostics(active)
            if (active != null && pictureSettings.hasSpatialEffects) updateSpatialLoad(active)
            pictureDialog?.refreshOutput()
            colorDialog?.refreshOutput()
            val hdrRoute = exoMidtones
            if (active is ExoPlayer && hdrRoute?.active == true && exoPictureOwner === active &&
                playbackFirstFrameReported && prepared && visible && playerView.isAttachedToWindow &&
                !exiting && !refreshing && !navigationLoading && !conversionLoading &&
                !gestures.isSeekGestureActive && exoPictureRestartPending == null &&
                hdrRoute.displayChanged(SystemClock.elapsedRealtime()) { HdrMidtones.forDisplay(playerView.display) }) {
                // Reopen once with the new output capabilities and preserve position and tracks.
                scheduleExoPictureRestart(active)
            }
            syncColorMatching()
            exoNetworkRecoveryPolicy.observePlayback(SystemClock.elapsedRealtime(), active?.currentPosition ?: 0,
                active is ExoPlayer && playbackFirstFrameReported && active.isPlaying &&
                    !refreshing && !navigationLoading && !conversionLoading && !gestures.isSeekGestureActive)
            if (active != null && maybeRepeatStudy(active)) {
                updateStudySecondaryText()
                handler.postDelayed(this, 50)
                return
            }
            if (active != null && playbackEngineSettled(mpvProbePending, active is ExoPlayer && !exoValidated) &&
                !refreshing && !gestures.isSeekGestureActive && !isExoEmbeddedSeekPending(active) && active.reconcilePlaybackCompletion()) {
                finishCompletedPlayback()
                return
            }
            // Use one clock sample for both visibility and its next deadline.
            // Resampling after crossing the boundary could hide the action until the next 500 ms tick.
            val segmentPosition = active?.currentPosition ?: lastPosition
            if (active != null && prepared) {
                capturePosition()
                updateSubtitleText()
                updateStudySecondaryText()
                updateSegmentSkipButton(segmentPosition)
                settleWatchTime(visible && active.isPlaying)
                if (!gestures.isSeekGestureActive && active.playbackState == Player.STATE_READY &&
                    completionGate().eligible) {
                    val key = watchedKey(spec)
                    val now = SystemClock.elapsedRealtime()
                    if (key !in watchedConfirmed && key !in watchedQueued && now - (watchedAttemptAt[key] ?: Long.MIN_VALUE / 2) >= 5_000) {
                        watchedAttemptAt[key] = now
                        enqueueProgress(if (active.isPlaying) "playing" else "paused")
                    }
                }
                if (SystemClock.elapsedRealtime() - lastSyncAt >= 10_000 && !gestures.isSeekGestureActive) {
                    enqueueProgress(if (active.isPlaying) "playing" else "paused")
                    lastSyncAt = SystemClock.elapsedRealtime()
                }
            }
            val needsSubtitleUpdates = (((externalSubtitleId != null || manualEmbeddedOverlayActive()) && subtitleTimeline != null) ||
                (localSubtitleActiveId != null && localSubtitleTimeline != null)) &&
                (active?.isPlaying == true || gestures.isSeekGestureActive)
            val markerDelay = if (active != null && prepared && !refreshing && !navigationLoading && !conversionLoading &&
                !playerGestureActive && !gestures.isSeekGestureActive && !gestures.locked)
                playbackMarkerRefreshDelayMs(effectiveSegmentMarkers(), segmentPosition, lastDuration,
                    active.playbackParameters.speed, active.isPlaying) else 500L
            handler.postDelayed(this, minOf(if (needsSubtitleUpdates || studyRepeat.range != null || studySecondary.timeline != null) 50L else 500L, markerDelay))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        io.mirr.shynigsy.PlaybackPipState.track(this)
        if (savedInstanceState?.getBoolean("endingAfterCompletion") == true ||
            savedInstanceState?.getBoolean("endingToHome") == true) {
            endingAfterCompletion = true; exiting = true; completed = true
            val source = savedInstanceState.getString("spec")?.let { runCatching { PlaybackSpec.fromJson(it) }.getOrNull() }
                ?.sourceItem?.takeIf { it.type == "episode" }
            returnToCaller(source?.toJson())
            return
        }
        val server = intent.getStringExtra("server").orEmpty()
        val payload = savedInstanceState?.getString("spec") ?: intent.getStringExtra("spec")
        val session = SessionStore(this).load(server)
        if (payload.isNullOrBlank() || server.isBlank() || session == null) {
            toast("서버에 다시 로그인한 뒤 재생해 주세요."); finish(); return
        }
        spec = runCatching { PlaybackSpec.fromJson(payload) }.getOrElse {
            toast("재생 정보를 읽을 수 없습니다."); finish(); return
        }
        savedInstanceState?.getStringArrayList("watchedReached")?.let { watchedReached.addAll(it) }
        val settings = getSharedPreferences("gsy_settings", MODE_PRIVATE)
        pictureStore.applyPlezyDefaultsOnce()
        pictureSettings = pictureStore.readCurrent()
        hdrPictureSettings = pictureStore.readHdrPicture()
        hdrMidtonePercent = pictureStore.readMidtonePercent()
        colorSettings = colorStore.read()
        if (pictureSettings.libraryShaderId?.let { BundledShaderCatalog.from(this).find(it) == null } == true) {
            pictureSettings = pictureSettings.copy(libraryShaderId = null)
            pictureStore.writeCurrent(pictureSettings)
        }
        val deviceId = settings.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            settings.edit().putString("device_id", it).apply()
        }
        client = ShyniClient(server, session.token, deviceId = deviceId)
        if (spec.sourceItem?.isSpoiler == true) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        subtitleLoader = SubtitleLoader(headersFor = client::headersFor)
        lastPosition = savedInstanceState?.getLong("position", spec.resumeMs) ?: spec.resumeMs
        lastDuration = maxOf(0L, spec.durationMs, savedInstanceState?.getLong("duration", spec.durationMs) ?: 0L)
        speed = (savedInstanceState?.getFloat("speed", settings.getFloat("playback_speed", 1f)) ?: settings.getFloat("playback_speed", 1f))
            .takeIf { it.isFinite() }?.coerceIn(.25f, 4f) ?: 1f
        resizeMode = settings.getInt("resize_mode", AspectRatioFrameLayout.RESIZE_MODE_FIT)
            .takeIf { it in resizeModes } ?: AspectRatioFrameLayout.RESIZE_MODE_FIT
        resizeScale = settings.getFloat("resize_scale", 1f).takeIf { it in setOf(1f, 1.1f, 1.25f, 1.5f) } ?: 1f
        subtitlePolicyContentKey = subtitlePlaybackContentKey(spec)
        subtitleDefaultAudioLanguage = savedInstanceState?.getString("subtitleDefaultAudioLanguage")
        subtitleAudioDefaultOff = savedInstanceState?.getBoolean("subtitleAudioDefaultOff", false) ?: false
        seriesSubtitles = SeriesSubtitlePreferences(getSharedPreferences("series_subtitles", MODE_PRIVATE),
            subtitleAccountScope(server, session.userName, session.token))
        val initialSubtitles = seriesSubtitles.enabled(spec, subtitleDefaultAudioLanguage)
        subtitlesEnabled = savedInstanceState?.getBoolean("subtitles", initialSubtitles) ?: initialSubtitles
        subtitleManuallySelected = savedInstanceState?.getBoolean("subtitleManuallySelected", false) ?: false
        restoredLocalSubtitleId = savedInstanceState?.getString("localSubtitle")
        externalSubtitleId = if (!subtitlesEnabled) null else if (savedInstanceState != null)
            savedInstanceState.getInt("externalSubtitle", -1).takeIf { it >= 0 } else preferredSubtitle(spec)?.id
        embeddedServerSubtitleId = savedInstanceState?.getInt("embeddedSubtitle", -1)?.takeIf { subtitlesEnabled && it >= 0 }
        subtitleOffsetMs = savedInstanceState?.getLong("subtitleOffset", 0) ?: 0
        subtitleFont = settings.getString("subtitle_font", "system") ?: "system"
        subtitleAppearance = PlexSubtitleAppearance(sizePercent = settings.getInt("subtitle_size", 100),
            horizontalOffsetPercent = settings.getInt("subtitle_x", 0), verticalOffsetPercent = settings.getInt("subtitle_y", 0),
            verticalWriting = settings.getBoolean("subtitle_vertical", false),
            verticalSpacingPercent = normalizedVerticalSubtitleSpacingPercent(settings.getInt("subtitle_vertical_spacing", 100)),
            horizontalAlignment = SubtitleHorizontalAlignment.values().firstOrNull {
                it.name == settings.getString("subtitle_horizontal_alignment", null)
            } ?: SubtitleHorizontalAlignment.DEFAULT,
            verticalAlignment = SubtitleVerticalAlignment.values().firstOrNull {
                it.name == settings.getString("subtitle_vertical_alignment", null)
            } ?: SubtitleVerticalAlignment.DEFAULT)
        watchedMs = savedInstanceState?.getLong("watched", 0) ?: 0
        resumeWhenVisible = savedInstanceState?.getBoolean("playing", true) ?: true
        savedInstanceState?.getString("suspendedEngine")?.let { name ->
            PlaybackEnginePreference.values().firstOrNull { it.name == name }?.let { choice ->
                enginePreferenceForContent = choice
                enginePreferenceContentKey = "${spec.libraryId}:${spec.itemId}:${spec.partId}:${spec.viewItemId}"
            }
        }
        fun restoredTrack(key: String): PlaybackTrackPreference? = savedInstanceState?.getBundle(key)?.let {
            PlaybackTrackPreference(it.getString("language"), it.getString("label"))
        }
        pendingAudioPreference = restoredTrack("suspendedAudioPreference")
        pendingTextPreference = restoredTrack("suspendedTextPreference")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        buildViews()
        if (closeLockedSpoilerPlayback()) return
        scope.launch {
            SpoilerAccessRegistry.changes.collect { closeLockedSpoilerPlayback() }
        }
        hideSystemBars()
        PlaybackCompletionSignals.progressWriterStarted()
        progressScope.launch {
            try {
                while (true) {
                    val update = updates.next() ?: break
                    val key = watchedKey(update.spec)
                    if (!playbackAuthentication.isCurrent(update.authenticationEpoch) || !isProgressChoiceCurrent(update)) {
                        update.acknowledgement?.complete(false)
                        if (update.thresholdAttempt) watchedQueued.remove(key)
                        discardLocalCompletion(update)
                        continue
                    }
                    var positionFailed = false
                    var completionFailed = false
                    fun logProgressFailure(stage: PlaybackProgressFailureStage, error: Exception) {
                        val failure = playbackProgressFailure(stage, error)
                        Log.w("ShyniFlixProgress", "stage=${failure.stage.name} status=${failure.httpStatus ?: "none"} type=${failure.exceptionType}")
                    }
                    val delivery = progressScope.async(start = CoroutineStart.LAZY) {
                        deliverPlaybackProgress(update.acknowledgement, onSaved = {
                            if (playbackAuthentication.isCurrent(update.authenticationEpoch) &&
                                update.state in setOf("paused", "stopped", "completed")) PlaybackCompletionSignals.notifyChanged()
                        }) {
                            var committed = true
                            if (update.writeLocalFirst) {
                                val source = update.spec.sourceItem
                                val viewId = update.spec.viewItemId
                                val token = client.token
                                val savedLocally = if (source != null && viewId != null && token != null) {
                                    ensureProgressAuthentication(update)
                                    val localPosition = update.position.coerceAtLeast(0).let { value ->
                                        if (update.duration > 0) value.coerceAtMost(update.duration - 1) else value
                                    }
                                    val writtenRevision = update.spec.sessionId?.let(movieServerRevisions::get)
                                    val localRevision = if (writtenRevision != null) writtenRevision.takeIf { it.isNotBlank() }
                                        else update.spec.multipartServerRevision
                                    val saved = multipartResumeStore.save(client.server, token, update.spec.libraryId, viewId,
                                        update.spec.itemId, source.isSpoiler, !source.isSpoiler || client.spoilerUnlocked,
                                        update.spec.partId, localPosition, update.duration.coerceAtLeast(0),
                                        localRevision, update.spec.sessionId)
                                    if (saved && (!playbackAuthentication.isCurrent(update.authenticationEpoch) ||
                                            !isProgressChoiceCurrent(update) || (source.isSpoiler && !client.spoilerUnlocked))) {
                                        multipartResumeStore.clearIfOwned(client.server, token, update.spec.libraryId, viewId,
                                            update.spec.itemId, source.isSpoiler, update.spec.sessionId)
                                        false
                                    } else saved
                                } else false
                                if (update.localOnly) {
                                    if (!savedLocally) positionFailed = true
                                    return@deliverPlaybackProgress savedLocally && playbackAuthentication.isCurrent(update.authenticationEpoch)
                                }
                            }
                            try {
                                val serverRevision = commitPlaybackProgress {
                                    ensureProgressAuthentication(update)
                                    val revision = client.saveProgress(update.spec, update.position, update.duration, update.state, update.watched,
                                        completionEligible = update.completionEligible)
                                    if (update.spec.sourceItem?.type == "movie" && playbackAuthentication.isCurrent(update.authenticationEpoch))
                                        update.spec.sessionId?.let { movieServerRevisions[it] = revision.orEmpty() }
                                    revision
                                }
                                if (update.spec.sourceItem?.type == "movie" && playbackAuthentication.isCurrent(update.authenticationEpoch)) {
                                    withContext(Dispatchers.Main.immediate) {
                                        if (::spec.isInitialized && samePlaybackPresenceSource(update.spec, spec) &&
                                            playbackAuthentication.isCurrent(update.authenticationEpoch) &&
                                            update.spec.sessionId?.let(movieServerRevisions::get) == serverRevision.orEmpty()) {
                                            spec = spec.copy(multipartServerRevision = serverRevision,
                                                multipartServerPartId = if (serverRevision != null) update.spec.partId else null)
                                            movieAutomaticResumeConfirmed = true
                                            if (serverRevision == null) beginMovieRevisionLookup(spec, client.token)
                                        }
                                    }
                                }
                                if (update.state == "completed" && playbackAuthentication.isCurrent(update.authenticationEpoch))
                                    PlaybackCompletionSignals.notifyChanged()
                                if (update.clearLocalOnServerSuccess) {
                                    val source = update.spec.sourceItem
                                    val viewId = update.spec.viewItemId
                                    val token = client.token
                                    if (source != null && viewId != null && token != null && playbackAuthentication.isCurrent(update.authenticationEpoch))
                                        multipartResumeStore.clearIfOwned(client.server, token, update.spec.libraryId, viewId,
                                            update.spec.itemId, source.isSpoiler, update.spec.sessionId)
                                }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                positionFailed = true
                                logProgressFailure(PlaybackProgressFailureStage.POSITION, error)
                                committed = false
                            }
                            if (update.completionEligible) {
                                try {
                                    // Keep sending the position, but do not repeat the part lookup
                                    // and watched mutation after this playback already confirmed it.
                                    if (key !in watchedConfirmed) {
                                        commitPlaybackProgress {
                                            ensureProgressAuthentication(update)
                                            client.markPlaybackWatched(update.spec.copy(durationMs = update.duration))
                                        }
                                    }
                                    if (playbackAuthentication.isCurrent(update.authenticationEpoch) && isProgressChoiceCurrent(update)) {
                                        // The watch write can succeed even when the position write failed.
                                        // Resolve every receipt, including repeated EOF snapshots.
                                        PlaybackCompletionSignals.acknowledgeLocal(update.localCompletionSequence)
                                        if (watchedConfirmed.add(key)) {
                                            val item = update.spec.sourceItem?.takeIf { it.id == update.spec.itemId &&
                                                it.libraryId == update.spec.libraryId && it.viewItemId == update.spec.viewItemId }
                                            PlaybackCompletionSignals.confirm(update.accountScope, item,
                                                update.privateGrantRevision, update.choiceRevision)
                                            PlaybackCompletionSignals.notifyChanged()
                                        }
                                    }
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (error: Exception) {
                                    completionFailed = true
                                    logProgressFailure(PlaybackProgressFailureStage.COMPLETION, error)
                                    if (playbackAuthentication.isCurrent(update.authenticationEpoch)) watchedConfirmed.remove(key)
                                    PlaybackCompletionSignals.failLocal(update.localCompletionSequence,
                                        showFailure = playbackAuthentication.isCurrent(update.authenticationEpoch) && isProgressChoiceCurrent(update))
                                    committed = false
                                }
                            }
                            committed && playbackAuthentication.isCurrent(update.authenticationEpoch)
                        }
                    }
                    progressDeliveryJob = delivery
                    if (!playbackAuthentication.isCurrent(update.authenticationEpoch)) delivery.cancel()
                    delivery.start()
                    val saved = try {
                        delivery.await()
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        if (playbackAuthentication.isCurrent(update.authenticationEpoch) && isProgressChoiceCurrent(update)) throw cancel
                        update.acknowledgement?.complete(false)
                        false
                    } finally {
                        if (progressDeliveryJob === delivery) progressDeliveryJob = null
                        if (update.thresholdAttempt) watchedQueued.remove(key)
                        discardLocalCompletion(update)
                    }
                    if (!playbackAuthentication.isCurrent(update.authenticationEpoch) || !isProgressChoiceCurrent(update)) continue
                    if (saved) syncErrorShown = null
                    else {
                        val message = playbackProgressFailureMessage(positionFailed, completionFailed)
                        if (syncErrorShown != message) {
                            syncErrorShown = message
                            runOnUiThread {
                                if (!isDestroyed && !exiting && playbackAuthentication.isCurrent(update.authenticationEpoch))
                                    toast(message)
                            }
                        }
                    }
                }
            } finally {
                updates.close()
                // Normal activity destruction lets this writer drain. Only a finished
                // or cancelled writer withdraws any receipts it could not deliver.
                PlaybackCompletionSignals.discardLocals(localCompletionReceipts.toList())
                localCompletionReceipts.clear()
                progressScope.cancel()
            }
        }.invokeOnCompletion { PlaybackCompletionSignals.progressWriterFinished() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (continuousPrevious != null) leavePlayer()
                else if (television && ::segmentActions.isInitialized && segmentActions.hasFocus()) {
                    playerView.hideController()
                    restoreSegmentPlaybackFocus()
                } else if (television && playerView.isControllerFullyVisible) playerView.hideController()
                else leavePlayer()
            }
        })
        val restoredError = savedInstanceState?.getString("suspendedPlaybackError")
        if (restoredError != null) showError(restoredError)
        else if (savedInstanceState != null) {
            // A saved transport can outlive its HTTP connection, ticket or HLS session.
            // Wait for onResume before obtaining a new connection at the saved position.
            needsForegroundReconnect = true
            suspendedAudioStreamIndex = savedInstanceState.getInt("suspendedAudioStreamIndex", -1).takeIf { it >= 0 }
        } else preparePlayback(resumeWhenVisible)
    }

    private fun updatePlaybackHeading(currentEpisode: io.mirr.shynigsy.data.MediaItem? = null) {
        val heading = spec.playbackHeading(currentEpisode)
        playerView.findViewById<TextView>(R.id.player_title).text = heading.title
        playerView.findViewById<TextView>(R.id.player_episode).apply {
            text = heading.episode
            visibility = if (heading.episode.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun buildViews() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        playerView = layoutInflater.inflate(R.layout.shyniflix_player, root, false) as PlayerView
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        subtitleOverlay = PlexSubtitleOverlayView(this)
        root.addView(subtitleOverlay, FrameLayout.LayoutParams(-1, -1))
        studySecondaryOverlay = PlexSubtitleOverlayView(this).apply { visibility = View.GONE }
        root.addView(studySecondaryOverlay, FrameLayout.LayoutParams(-1, -1))
        applySubtitleStyle()
        playerView.controllerShowTimeoutMs = 3500
        playerView.setControllerAnimationEnabled(false)
        playerView.setControllerAutoShow(false)
        playerView.setControllerHideOnTouch(false)
        playerView.hideController()
        updatePlaybackHeading()
        playerView.findViewById<ImageButton>(R.id.player_back).setOnClickListener { leavePlayer() }
        playerView.findViewById<ImageButton>(R.id.player_settings).setOnClickListener { showSettings() }
        playerView.findViewById<ImageButton>(R.id.player_resize).setOnClickListener { cycleResizeMode() }
        playerView.findViewById<Button>(R.id.player_speed).setOnClickListener { showSpeed() }
        playerView.findViewById<Button>(R.id.player_conversion).setOnClickListener { showConversion() }
        playerView.findViewById<ImageButton>(R.id.player_subtitles).setOnClickListener {
            if (it.isEnabled && it.isShown) showTracks(C.TRACK_TYPE_TEXT)
        }
        playerView.findViewById<ImageButton>(R.id.player_previous).setOnClickListener { switchNeighbor(false) }
        playerView.findViewById<ImageButton>(R.id.player_next).setOnClickListener { switchNeighbor(true) }
        val continuousSettings = getSharedPreferences("gsy_settings", MODE_PRIVATE)
        val continuousButton = playerView.findViewById<Button>(R.id.player_continuous)
        fun updateContinuousButton() {
            val enabled = continuousSettings.getBoolean("continuous_playback", false)
            continuousButton.text = if (enabled) "연속재생\n켜짐" else "연속재생\n꺼짐"
            continuousButton.contentDescription = if (enabled) "연속 재생 켜짐" else "연속 재생 꺼짐"
            continuousButton.isSelected = enabled
        }
        continuousButton.setOnClickListener {
            val enabled = !continuousSettings.getBoolean("continuous_playback", false)
            continuousSettings.edit().putBoolean("continuous_playback", enabled).apply()
            updateContinuousButton()
        }
        updateContinuousButton()
        updatePlaybackButtons()
        applyResizeMode()
        val touchControls = listOf(R.id.player_back, R.id.player_bottom_controls,
            androidx.media3.ui.R.id.exo_rew, androidx.media3.ui.R.id.exo_play_pause,
            androidx.media3.ui.R.id.exo_ffwd).map { playerView.findViewById<View>(it) }
        val controlBounds = android.graphics.Rect()
        gestures = Media3GestureView(this).apply {
            // This transparent layer fills the root, including when the controls have cutout padding.
            hitsController = { x, y ->
                touchControls.any { control ->
                    control.getDrawingRect(controlBounds)
                    root.offsetDescendantRectToMyCoords(control, controlBounds)
                    control.isShown && controlBounds.contains(x.toInt(), y.toInt())
                }
            }
            onControllerToggle = { if (playerView.isControllerFullyVisible) playerView.hideController() else playerView.showController() }
            onLockedTap = ::showUnlockControl
            onSeekCommitted = { target ->
                completionGate().seek(target); pendingSeek = target; lastPosition = target; updateSubtitleText(); refreshSegmentActions()
                if (player is ExoPlayer && currentTextRequiresMpv(1))
                    committedExoTextSeekIntent = gestures.playWhenReadyBeforeSeek
            }
            onSeekSettled = { target ->
                pendingSeek = null; lastPosition = target; updateSubtitleText(); refreshSegmentActions()
                enqueueProgress(if (player?.isPlaying == true) "playing" else "paused")
                (player as? ExoPlayer)?.let { scheduleEmbeddedTextMpvAfterSeek(it, target) }
                committedExoTextSeekIntent = null
            }
            onGestureActive = { active ->
                playerGestureActive = active
                if (active) {
                    subtitleDialog?.dismiss()
                    dismissTvSubtitlePosition()
                    hideSegmentActions()
                    playerView.hideController()
                    hideLockControl()
                    settleWatchTime(visible && player?.isPlaying == true)
                    handler.removeCallbacks(ticker); handler.post(ticker)
                } else refreshSegmentActions()
            }
            onSubtitleDragStart = ::startSubtitleDrag
            onSubtitleDragged = ::moveSubtitleDrag
            onSubtitleDragEnd = ::finishSubtitleDrag
            onSeekFailed = { target ->
                lastPosition = target; pendingSeek = target
                val active = player as? ExoPlayer
                if (active != null && currentTextRequiresMpv(1))
                    scheduleEmbeddedTextMpvAfterSeek(active, target, committedExoTextSeekIntent)
                else if (!spoilerPreparing) showError("이동한 위치를 불러오지 못했습니다. 이 위치에서 다시 재생해 주세요.")
                committedExoTextSeekIntent = null
            }
        }
        root.addView(gestures, FrameLayout.LayoutParams(-1, -1))
        lockButton = Button(this).apply {
            id = R.id.player_lock
            text = "잠금"; textSize = 12f; setTextColor(Color.WHITE); applyControlHighlight(this)
            visibility = View.GONE
            contentDescription = "화면 잠금"
            setOnClickListener {
                handler.removeCallbacks(hideUnlock)
                unlockKeyPending = false
                gestures.locked = !gestures.locked
                text = if (gestures.locked) "해제" else "잠금"
                contentDescription = if (gestures.locked) "화면 잠금 해제" else "화면 잠금"
                playerView.useController = !gestures.locked
                if (gestures.locked) {
                    subtitleDialog?.dismiss()
                    dismissTvSubtitlePosition()
                    playerView.hideController()
                    showUnlockControl()
                } else playerView.showController()
                refreshSegmentActions()
            }
        }
        root.addView(lockButton, FrameLayout.LayoutParams(dp(62), dp(48), Gravity.TOP or Gravity.END))
        segmentSkipButton = segmentActionButton().apply {
            id = R.id.player_segment_skip
            setOnClickListener { skipCurrentSegment() }
        }
        creditsNextButton = segmentActionButton().apply {
            id = R.id.player_credits_next
            text = "다음 화"
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_player_next_episode, 0, 0, 0)
            compoundDrawablePadding = dp(6)
            contentDescription = "다음 화 재생"
            setOnClickListener { switchNeighbor(forward = true, creditsEpisode = true) }
        }
        segmentActions = LinearLayout(this).apply {
            id = R.id.player_segment_actions
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            descendantFocusability = if (television) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
            visibility = View.GONE
            val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
            addView(segmentSkipButton, LinearLayout.LayoutParams(wrap, wrap))
            addView(creditsNextButton, LinearLayout.LayoutParams(wrap, wrap).apply { marginStart = dp(8) })
        }
        root.addView(segmentActions, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.RIGHT))
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            playerView.findViewById<View>(R.id.player_overlay_controls).setPadding(safe.left, safe.top, safe.right, safe.bottom)
            (lockButton.layoutParams as FrameLayout.LayoutParams).let { layout ->
                layout.topMargin = safe.top + dp(9)
                layout.marginEnd = dp(16) + if (root.layoutDirection == View.LAYOUT_DIRECTION_RTL) safe.left else safe.right
                lockButton.layoutParams = layout
            }
            updateSegmentActionInsets(insets)
            insets
        }
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            gestures.controllerVisible = visibility == View.VISIBLE && !gestures.locked
            if (gestures.locked) {
                if (visibility == View.VISIBLE) playerView.hideController()
            } else lockButton.visibility = if (!television && visibility == View.VISIBLE) View.VISIBLE else View.GONE
            updateSegmentSkipButton()
            updateSegmentActionInsets(ViewCompat.getRootWindowInsets(root))
            updateSubtitleButton()
        })
        gestures.controllerVisible = playerView.isControllerFullyVisible
        errorText = TextView(this).apply { textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        errorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(0xED14202D.toInt()); visibility = View.GONE
            addView(errorText, LinearLayout.LayoutParams(-1, -2))
            addView(Button(this@NativePlayerActivity).apply { text = "이 위치에서 다시 재생"; setTextColor(Color.WHITE); applyControlHighlight(this); setOnClickListener { refreshTicketAndRestart() } })
            addView(Button(this@NativePlayerActivity).apply { text = "라이브러리로 돌아가기"; setTextColor(Color.WHITE); applyControlHighlight(this); setOnClickListener { leavePlayer() } })
            addView(Button(this@NativePlayerActivity).apply { text = "재생 엔진 선택"; setTextColor(Color.WHITE); applyControlHighlight(this); setOnClickListener { showPlaybackEnginePreference() } })
        }
        root.addView(errorPanel, FrameLayout.LayoutParams(dp(410), -2, Gravity.CENTER))
        if (television) {
            playerView.isFocusable = true
            playerView.isFocusableInTouchMode = true
            // The screen lock is a touch control; a TV must always retain remote navigation.
            lockButton.visibility = View.GONE
            playerView.controllerShowTimeoutMs = 6000
            listOf(R.id.player_back, R.id.player_resize, R.id.player_settings, R.id.player_speed,
                R.id.player_conversion, R.id.player_subtitles, R.id.player_previous, R.id.player_next, R.id.player_continuous,
                androidx.media3.ui.R.id.exo_rew, androidx.media3.ui.R.id.exo_play_pause,
                androidx.media3.ui.R.id.exo_ffwd).forEach { id ->
                playerView.findViewById<View>(id)?.apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
            }
            segmentSkipButton.isFocusableInTouchMode = true
            creditsNextButton.isFocusableInTouchMode = true
            listOf(segmentSkipButton, creditsNextButton).forEach { button ->
                button.setOnFocusChangeListener { _, focused -> if (focused) tvSegmentFocusGate.focused() }
            }
            segmentSkipButton.setOnKeyListener { _, key, event -> handleSegmentDirectionKey(false, key, event) }
            creditsNextButton.setOnKeyListener { _, key, event -> handleSegmentDirectionKey(true, key, event) }
        }
        setContentView(root)
        pip = MobilePipController(this, playerView, television, { player },
            privateVideo = { spec.sourceItem?.isSpoiler == true },
            playbackReady = {
                visible && prepared && playbackFirstFrameReported && !exiting && !endingAfterCompletion &&
                    !refreshing && !conversionLoading && !navigationLoading && !mpvProbePending &&
                    !gestures.isSeekGestureActive && errorPanel.visibility != View.VISIBLE
            },
            onTransport = { play ->
                resumeWhenVisible = play
                player?.playWhenReady = play
            })
        addOnPictureInPictureModeChangedListener { setPipMode(it.isInPictureInPictureMode) }
        if (isInPictureInPictureMode) setPipMode(true)
        playerView.subtitleView?.addOnLayoutChangeListener { view, l, t, r, b, _, _, _, _ ->
            view.translationX = (r - l) * subtitleAppearance.horizontalOffsetPercent.coerceIn(-100, 100) / 100f
            view.translationY = (b - t) * subtitleAppearance.verticalOffsetPercent.coerceIn(-100, 100) / 100f
        }
        playerView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) refreshExoQualityTarget()
        }
        ViewCompat.requestApplyInsets(root)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        pip?.onLeaveHint()
    }

    private fun setPipMode(inPip: Boolean) {
        if (isDestroyed || isFinishing) return
        handler.removeCallbacks(pauseWithoutPip)
        pip?.onModeChanged(inPip)
        subtitleOverlay.smallWindow = inPip
        studySecondaryOverlay.smallWindow = inPip
        playerView.useController = !inPip && !gestures.locked
        gestures.visibility = if (inPip) View.INVISIBLE else View.VISIBLE
        if (inPip) {
            playerView.hideController()
            hideLockControl()
            hideSegmentActions()
            if (activityStarted && !visible) resumeVisiblePlayback()
        } else if (visible) {
            hideSystemBars()
            updateSegmentSkipButton()
        }
    }

    private fun hideLockControl() {
        handler.removeCallbacks(hideUnlock)
        if (::lockButton.isInitialized) lockButton.visibility = View.GONE
    }

    private fun showUnlockControl() {
        if (!::lockButton.isInitialized || !gestures.locked) return
        playerView.hideController()
        lockButton.visibility = View.VISIBLE
        handler.removeCallbacks(hideUnlock)
        handler.postDelayed(hideUnlock, 3500)
    }

    private fun currentSegmentMarker(active: Player?, positionMs: Long? = null): PlaybackMarker? =
        if (!visible || !prepared || exiting || refreshing || navigationLoading || conversionLoading ||
            playerGestureActive || gestures.isSeekGestureActive || pendingSeek != null || gestures.locked ||
            active == null || !active.isCurrentMediaItemSeekable ||
            active.playbackState != Player.STATE_READY ||
            !active.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) ||
            active.playerError != null || (::errorPanel.isInitialized && errorPanel.visibility == View.VISIBLE)) null
        else currentSkipMarker(effectiveSegmentMarkers(), positionMs ?: active.currentPosition, lastDuration)

    private fun effectiveSegmentMarkers(): List<PlaybackMarker> =
        markersWithOriginalChapter(spec, chapterCreditsEvidence.takeIf { chapterCreditsOwner === player })

    private fun captureOriginalChapterCredits(created: Player, allowFixedHeaders: Boolean = false) {
        if (player !== created || created !is MpvPlayer || exiting || isDestroyed || closeLockedSpoilerPlayback()) return
        val source = originalChapterSource(spec) ?: return
        if (!chapterCreditsCaptureGate.begin(created, source)) return
        chapterCreditsRetry?.let(handler::removeCallbacks)
        chapterCreditsRetry = null
        val marker = runCatching { created.nativeChapterCredits(lastDuration, allowFixedHeaders) }.getOrNull()
        if (player !== created || !sameOriginalChapterSource(spec, source) || exiting || isDestroyed) return
        if (marker != null) {
            chapterCreditsCaptureGate.finish(created, source)
            chapterCreditsOwner = created
            chapterCreditsEvidence = OriginalChapterCredits(source, marker)
            refreshSegmentActions()
        } else if (chapterCreditsCaptureGate.canRetry(created, source)) {
            val retry = Runnable {
                chapterCreditsRetry = null
                if (player === created && !exiting && !isDestroyed && sameOriginalChapterSource(spec, source))
                    captureOriginalChapterCredits(created)
            }
            chapterCreditsRetry = retry
            handler.postDelayed(retry, 1_500)
        }
    }

    private fun creditsNextEpisodeTarget() = verifiedCreditsNextEpisode(spec, playbackNeighbors)

    private fun updateSegmentSkipButton(positionMs: Long? = null) {
        if (!::segmentActions.isInitialized) return
        if (isInPictureInPictureMode || livePictureEditorOpen()) {
            if (segmentActions.visibility == View.VISIBLE) hideSegmentActions()
            return
        }
        val candidate = currentSegmentMarker(player, positionMs)
        if (television && activeSkipMarker != candidate) {
            // An UP belonging to the old interval must not activate a reused
            // button after its label/action has changed to another interval.
            segmentSkipButton.isPressed = false; segmentSkipButton.cancelLongPress()
            creditsNextButton.isPressed = false; creditsNextButton.cancelLongPress()
        }
        activeSkipMarker = candidate
        val marker = activeSkipMarker
        val nextHadFocus = creditsNextButton.hasFocus()
        if (television && marker == null && segmentActions.hasFocus()) restoreSegmentPlaybackFocus()
        segmentSkipButton.visibility = if (marker == null) View.GONE else View.VISIBLE
        if (marker != null) {
            segmentSkipButton.text = if (marker.type == "intro") "인트로 건너뛰기" else "크레딧 건너뛰기"
            segmentSkipButton.contentDescription = segmentSkipButton.text
        }
        val next = if (marker?.type == "credits") creditsNextEpisodeTarget() else null
        creditsNextButton.visibility = if (next == null) View.GONE else View.VISIBLE
        creditsNextButton.isEnabled = next != null
        creditsNextButton.contentDescription = next?.let {
            "다음 화 재생, 시즌 ${it.seasonNumber} ${it.episodeNumber}화, ${it.title}"
        } ?: "다음 화 재생"
        creditsNextButton.tooltipText = creditsNextButton.contentDescription
        segmentActions.visibility = if (marker == null) View.GONE else View.VISIBLE
        if (television) {
            segmentActions.descendantFocusability = if (marker != null) ViewGroup.FOCUS_AFTER_DESCENDANTS
                else ViewGroup.FOCUS_BLOCK_DESCENDANTS
            // Timeline identity survives temporary loading/seek hides; only a genuine
            // interval exit or another physical file rearms automatic focus.
            val timelineMarker = currentSkipMarker(effectiveSegmentMarkers(), positionMs ?: player?.currentPosition ?: lastPosition, lastDuration)
            val key = timelineMarker?.let { TvSegmentMarkerKey(spec.partId, it.type, it.startMs, it.endMs) }
            if (marker != null && next == null && nextHadFocus) focusSegmentSkip()
            tvSegmentFocusGate.offer(key, marker != null,
                visible && hasWindowFocus() && !playerView.isControllerFullyVisible && remoteSeek == null) {
                focusSegmentSkip()
            }
        }
    }

    private fun hideSegmentActions() {
        activeSkipMarker = null
        if (television && ::segmentActions.isInitialized && segmentActions.hasFocus()) restoreSegmentPlaybackFocus()
        if (::segmentSkipButton.isInitialized) segmentSkipButton.visibility = View.GONE
        if (::creditsNextButton.isInitialized) creditsNextButton.visibility = View.GONE
        if (::segmentActions.isInitialized) segmentActions.visibility = View.GONE
    }

    private fun focusSegmentSkip(): Boolean {
        if (!::segmentActions.isInitialized || !segmentActions.isShown || !segmentSkipButton.isShown || !segmentSkipButton.isEnabled) return false
        segmentActions.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        return segmentSkipButton.requestFocus().also { if (it) tvSegmentFocusGate.focused() }
    }

    private fun restoreSegmentPlaybackFocus(showControls: Boolean = false) {
        if (!::playerView.isInitialized) return
        if (showControls) playerView.showController()
        val target = if (playerView.isControllerFullyVisible)
            playerView.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause) else playerView
        if (target?.requestFocus() != true) {
            if (::segmentActions.isInitialized) segmentActions.clearFocus()
            playerView.requestFocus()
        }
    }

    private fun handleSegmentDirectionKey(fromNext: Boolean, key: Int, event: KeyEvent): Boolean {
        if (key !in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) return false
        // Move only on release, so a held key cannot escape into seeking or click
        // a different newly focused control with the remainder of the same press.
        if (event.action == KeyEvent.ACTION_UP) {
            when {
                fromNext && key == KeyEvent.KEYCODE_DPAD_LEFT -> focusSegmentSkip()
                !fromNext && key == KeyEvent.KEYCODE_DPAD_RIGHT && creditsNextButton.isShown -> creditsNextButton.requestFocus()
                else -> restoreSegmentPlaybackFocus(showControls = true)
            }
        }
        return true
    }

    private fun refreshSegmentActions() {
        if (!::gestures.isInitialized) return
        updateSegmentSkipButton()
        if (visible && !exiting) {
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        }
    }

    private fun updateSegmentActionInsets(insets: WindowInsetsCompat?) {
        if (!::segmentActions.isInitialized) return
        val safe = insets?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        (segmentActions.layoutParams as? FrameLayout.LayoutParams)?.let { layout ->
            // Keep the complete label inside the visible area on TVs with overscan.
            val sideMargin = if (television) maxOf(dp(24), dp(resources.configuration.screenWidthDp) / 20) else dp(24)
            layout.leftMargin = sideMargin + (safe?.left ?: 0)
            layout.rightMargin = sideMargin + (safe?.right ?: 0)
            layout.bottomMargin = dp(if (playerView.isControllerFullyVisible) 148 else 124) + (safe?.bottom ?: 0)
            segmentActions.layoutParams = layout
        }
    }

    private fun skipCurrentSegment() {
        val active = player ?: return
        if (closeLockedSpoilerPlayback() || gestures.locked || playerGestureActive || refreshing || navigationLoading || conversionLoading ||
            active.playbackState != Player.STATE_READY ||
            !active.isCurrentMediaItemSeekable || !active.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) return
        val marker = currentSegmentMarker(active) ?: return
        hideSegmentActions()
        playerView.hideController(); hideLockControl()
        lastPosition = marker.endMs; pendingSeek = marker.endMs
        completionGate().seek(marker.endMs)
        subtitleOverlay.subtitleText = ""
        active.seekTo(marker.endMs)
        updateSubtitleText()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (continuousLoadingOverlay?.isShown == true) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) abandonEnginePreflightForInteraction()
        if (television && event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            if (event.action == KeyEvent.ACTION_DOWN) tvSegmentFocusGate.keyDown(event.keyCode)
            else if (event.action == KeyEvent.ACTION_UP) {
                tvSegmentFocusGate.keyUp(event.keyCode)
                // A deferred automatic focus runs after this UP has reached its
                // original target, never during the old confirm press.
                handler.post { if (visible && !exiting) updateSegmentSkipButton() }
            }
        }
        if (television && event.keyCode == KeyEvent.KEYCODE_MENU && ::errorPanel.isInitialized &&
            (!prepared || !playbackFirstFrameReported || player == null || errorPanel.isShown)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showPlaybackEnginePreference()
            return true
        }
        if (television && ::playerView.isInitialized && ::errorPanel.isInitialized && errorPanel.isShown)
            return super.dispatchKeyEvent(event)
        if (television && ::gestures.isInitialized && !gestures.locked && handleTvKey(event)) return true
        if (::gestures.isInitialized && !gestures.locked && event.keyCode in
            listOf(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                switchNeighbor(event.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT)
            return true
        }
        if (::gestures.isInitialized && gestures.locked) {
            if (event.keyCode in listOf(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS)) return true
            if (event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                if (event.action == KeyEvent.ACTION_DOWN && !lockButton.isShown) {
                    showUnlockControl(); lockButton.requestFocus(); unlockKeyPending = true
                    return true
                }
                if (unlockKeyPending) {
                    if (event.action == KeyEvent.ACTION_UP) unlockKeyPending = false
                    return true
                }
            } else if (event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (continuousLoadingOverlay?.isShown == true) return super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) abandonEnginePreflightForInteraction()
        return super.dispatchTouchEvent(event)
    }

    private fun manualEnginePreparing(): Boolean = manualExoSelectionPending || manualExoProbePending ||
        (manualExoInUse && !exoValidated)

    /** The already loaded overlay belongs to this exact playback; never infer one from a list. */
    private fun manualTextStillSafe(): Boolean {
        if (!subtitlesEnabled) return true
        manualEmbeddedOverlay?.let { prepared ->
            return embeddedServerSubtitleId == prepared.track.id && prepared.owner == currentSubtitleOverlayOwner() &&
                (player !is ExoPlayer || subtitleTimeline === prepared.timeline) &&
                spec.subtitles.count { it.id == prepared.track.id && it.isEmbedded &&
                    it.streamIndex == prepared.track.streamIndex } == 1
        }
        if (localSubtitleActiveId != null) return localSubtitleTimeline != null &&
            localSubtitleOwnerKey == localSubtitleOwner(client.server, client.token, spec)
        val id = externalSubtitleId ?: return false
        return subtitleTimeline != null && subtitleOverlayOwner == currentSubtitleOverlayOwner() &&
            spec.subtitles.count { it.id == id && !it.isEmbedded } == 1
    }

    private fun currentSubtitleOverlayOwner() = SubtitleOverlayOwner(client.server, client.token,
        spec.libraryId, spec.itemId, spec.partId, spec.viewItemId, spec.sessionId)

    private fun manualEmbeddedOverlayActive(): Boolean = player is ExoPlayer && manualExoIgnoreText &&
        manualEmbeddedOverlay != null && manualTextStillSafe()

    private fun manualTextCanUseOverlay(): Boolean = manualExoMayIgnoreInBandText(
        subtitlesEnabled, manualTextStillSafe())

    // Native text recovery must not replace an explicitly chosen engine.
    private fun currentTextRequiresMpv(positionMs: Long): Boolean = false

    /** There is no cross-engine preflight to cancel. Pause/seek acts on the chosen player. */
    private fun abandonEnginePreflightForInteraction() = Unit

    private fun handleTvKey(event: KeyEvent): Boolean {
        val active = player ?: return false
        val down = event.action == KeyEvent.ACTION_DOWN
        val firstDown = down && event.repeatCount == 0
        val ready = prepared && !exiting && !refreshing && !navigationLoading && !conversionLoading
        val canSetPlaybackIntent = prepared && !exiting && !navigationLoading && !conversionLoading &&
            (!refreshing || spoilerPreparing)
        if (playerView.isControllerFullyVisible && segmentSkipButton.isShown &&
            currentFocus?.id == androidx.media3.ui.R.id.exo_play_pause && event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (event.action == KeyEvent.ACTION_UP) focusSegmentSkip()
            return true
        }
        if (::segmentActions.isInitialized && segmentActions.isShown && segmentActions.hasFocus() &&
            event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) return false
        if (remoteSeek != null && event.keyCode == remoteSeekKey) {
            remoteSeekLastEventAt = SystemClock.elapsedRealtime()
            if (event.action == KeyEvent.ACTION_UP) finishRemoteSeeking()
            return true
        }
        if (remoteSeek != null && firstDown && event.keyCode != KeyEvent.KEYCODE_DPAD_LEFT &&
            event.keyCode != KeyEvent.KEYCODE_DPAD_RIGHT && event.keyCode != KeyEvent.KEYCODE_MEDIA_REWIND &&
            event.keyCode != KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) finishRemoteSeeking()
        when (val action = tvRemoteAction(event.keyCode, playerView.isControllerFullyVisible)) {
            TvRemoteAction.PLAY, TvRemoteAction.PAUSE, TvRemoteAction.TOGGLE_PLAY -> if (firstDown && canSetPlaybackIntent) {
                val play = when (action) {
                    TvRemoteAction.PLAY -> true
                    TvRemoteAction.PAUSE -> false
                    else -> !(gestures.playWhenReadyBeforeSeek ?: active.playWhenReady)
                }
                if (!gestures.updateSeekPlaybackIntent(play)) active.playWhenReady = play
            }
            TvRemoteAction.SEEK_BACK, TvRemoteAction.SEEK_FORWARD -> if (down && ready && active.isCurrentMediaItemSeekable) {
                val forward = action == TvRemoteAction.SEEK_FORWARD
                val now = SystemClock.elapsedRealtime()
                val origin = remoteSeek?.targetAt(now) ?: gestures.pendingSeekPositionMs ?: active.currentPosition
                if (remoteSeek != null || gestures.beginRemoteSeek(forward)) {
                    remoteSeek = RemoteSeekTimeline(origin, active.duration, forward, now)
                    remoteSeekKey = event.keyCode
                    remoteSeekLastEventAt = now
                    gestures.previewRemoteSeek(remoteSeek!!.targetAt(now))
                    handler.removeCallbacks(remoteSeekFrame)
                    handler.postDelayed(remoteSeekFrame, 16)
                }
            }
            TvRemoteAction.SETTINGS -> if (firstDown && ready) showSettings()
            TvRemoteAction.SHOW_CONTROLS -> {
                // Opening on release prevents the same press activating a newly focused button.
                if (event.action == KeyEvent.ACTION_UP) {
                    playerView.showController()
                    segmentActions.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                    if (!focusSegmentSkip()) restoreSegmentPlaybackFocus()
                }
            }
            null -> return false
        }
        return true
    }

    private fun finishRemoteSeeking() {
        if (remoteSeek == null) return
        remoteSeek = null
        remoteSeekKey = KeyEvent.KEYCODE_UNKNOWN
        handler.removeCallbacks(remoteSeekFrame)
        gestures.finishRemoteSeek()
    }

    private fun rememberHlsTransport(value: PlaybackSpec) {
        hlsSessions.remember(value)
        if (exiting || isDestroyed) retireUnusedHlsTransports()
    }

    private fun retireUnusedHlsTransports(keepActive: Boolean = (!exiting && !isDestroyed) || isChangingConfigurations) {
        val retained = if (keepActive) arrayOf(if (::spec.isInitialized) spec else null, playerTransportSpec)
            else emptyArray()
        val retired = hlsSessions.retireExcept(*retained)
        if (retired.isEmpty() || !::client.isInitialized) return
        val transportClient = client
        // Activity cancellation must not abandon a known encoder. This bounded
        // worker retains only the client/spec snapshots, never an Activity or view.
        val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cleanup.launch {
            try {
                retired.forEach { old -> withTimeoutOrNull(5_000) { transportClient.closeHlsPlayback(old) } }
            } finally { cleanup.cancel() }
        }
    }

    private fun pauseForHlsReplacement() {
        hlsInternalPause = true
        try { player?.pause() } finally { hlsInternalPause = false }
    }

    private fun hlsSnapshot(position: Long, playing: Boolean): ConversionRestore = ConversionRestore(
        specWithCurrentSourceAudioCodec(), position, playing,
        spec.subtitles.firstOrNull { it.id == (embeddedServerSubtitleId ?: externalSubtitleId) }
            ?: deferredSubtitlePreference.takeIf { spec.subtitlesPending && deferredSamePart },
        selectedTrackPreference(C.TRACK_TYPE_AUDIO),
        if (subtitlesEnabled && externalSubtitleId == null && embeddedServerSubtitleId == null && localSubtitleActiveId == null)
            deferredConvertedText ?: selectedTrackPreference(C.TRACK_TYPE_TEXT) else null,
        spec.selectedAudioStreamIndex, lastDuration, subtitlesEnabled, subtitleManuallySelected, localSubtitleActiveId)

    private fun requestHlsPosition(position: Long, playing: Boolean, recovery: Boolean = false) {
        if (!spec.isHlsConversion || exiting || isDestroyed) return
        val target = if (lastDuration > 0) position.coerceIn(0, lastDuration) else position.coerceAtLeast(0)
        hlsSeekQueue.request(target, if (hlsSeekJob?.isActive == true) hlsSeekQueue.playing else playing)
        lastPosition = target; pendingSeek = target
        if (hlsSeekJob?.isActive == true) return
        if (!recovery) hlsRecoveryClientSession = null
        val previous = hlsSnapshot(target, playing)
        val account = client.token
        val sourceKey = subtitlePlaybackContentKey(previous.spec)
        val clientSession = previous.spec.sessionId
        settleWatchTime(false)
        val watchedBeforeSeek = watchedMs
        refreshing = true; conversionResumeWhenVisible = playing; resumeWhenVisible = playing
        (player as? MpvPlayer)?.suspendHlsForReplacement(target)
        (player as? ExoServerHlsPlayer)?.suspendHlsForReplacement(target)
        updatePlaybackButtons()
        hlsSeekJob = scope.launch {
            var adopted = false
            try {
                val refreshed = resolveLatestHlsSeek(previous.spec, hlsSeekQueue,
                    create = { source, target ->
                        client.seekHlsPlayback(source, target, previous.audioIndex).also(::rememberHlsTransport)
                    },
                    stillCurrent = {
                        !exiting && !isDestroyed && client.token == account &&
                            spec.sessionId == clientSession && subtitlePlaybackContentKey(spec) == sourceKey
                    },
                    discard = { retireUnusedHlsTransports() }) ?: return@launch
                val playIntent = hlsSeekQueue.playing
                hlsSeekJob = null
                refreshing = false; pendingSeek = null
                adopted = true
                applyConversionPlayback(refreshed, previous.copy(position = refreshed.resumeMs, playing = playIntent))
                if (refreshed.sessionId == clientSession) watchedMs = watchedBeforeSeek
                if (visible && !exiting) { handler.removeCallbacks(ticker); handler.post(ticker) }
            } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (_: Exception) {
                // Creating the replacement may already have destroyed the old
                // playlist. Keep the target and show retry; never resume a stale URL.
                if (!exiting && !isDestroyed) {
                    lastPosition = hlsSeekQueue.take() ?: lastPosition
                    pendingSeek = null
                    showError("변환 영상을 다시 연결하지 못했습니다. 같은 위치에서 다시 시도해 주세요.")
                }
            } finally {
                if (hlsSeekJob === currentCoroutineContext()[Job]) hlsSeekJob = null
                hlsSeekQueue.clear()
                if (!adopted) {
                    refreshing = false; conversionResumeWhenVisible = null
                    if (!exiting && !isDestroyed) updatePlaybackButtons()
                }
                retireUnusedHlsTransports()
            }
        }
    }

    private fun keepHlsSessionAlive() {
        hlsKeepaliveJob?.cancel()
        if (!visible || !::spec.isInitialized || !spec.isHlsConversion || exiting) return
        hlsKeepaliveJob = scope.launch {
            while (visible && !exiting && !isDestroyed && spec.isHlsConversion) {
                delay(HlsLeaseTiming(spec.hlsIdleTtlSeconds).keepaliveMs)
                if (!visible || refreshing || hlsSeekJob?.isActive == true) continue
                val source = spec
                try { withTimeoutOrNull(5_000) { client.touchHlsPlayback(source) } }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { /* Playback errors trigger one bounded fresh session below. */ }
            }
        }
    }

    private fun cancelCloudSourceLifecycle(showFailure: Boolean = false) {
        if (showFailure && cloudAuthRefreshPending && visible && !exiting && !isDestroyed)
            showError("원본 재생 인증 갱신이 중단됐습니다. 같은 위치에서 다시 시도해 주세요.")
        cloudSourceEpoch++
        cloudSourceJob?.cancel(); cloudSourceJob = null
        cloudRefreshJob?.cancel(); cloudRefreshJob = null
        cloudActiveJob?.cancel(); cloudActiveJob = null
        cloudRefreshInFlight = false
        cloudAuthRefreshPending = false
    }

    private fun cloudSourceCurrent(owner: Player, source: PlaybackSpec, account: String?,
        generation: Long, authentication: Long): Boolean =
        player === owner && generation == cloudSourceEpoch && visible && activityStarted &&
            !exiting && !isDestroyed && client.token == account && playbackAuthentication.isCurrent(authentication) &&
            samePlaybackPresenceSource(source, spec) && !closeLockedSpoilerPlayback()

    private fun startCloudSourceLifecycle() {
        cancelCloudSourceLifecycle()
        val owner = player ?: return
        val cloud = spec.cloudSource ?: return
        if (!visible || !activityStarted || exiting || isDestroyed || spec.isServerConversion ||
            spec.sourceItem?.isSpoiler == true || refreshing || navigationLoading || conversionLoading) return
        val source = spec
        val account = client.token
        val authentication = playbackAuthentication.captureProgress() ?: return
        val generation = cloudSourceEpoch
        val contentKey = "${source.sessionId}:${source.libraryId}:${source.viewItemId}:${source.partId}"
        if (cloudAuthContentKey != contentKey) {
            cloudAuthContentKey = contentKey; cloudAuthRecoveryAttempts = 0; cloudAuthRecoveryGeneration = null
        }
        if (cloud.status == "preparing") {
            cloudSourceJob = scope.launch {
                try {
                    val ready = client.awaitCloudPlayback(source)
                    if (!cloudSourceCurrent(owner, source, account, generation, authentication)) return@launch
                    if (ready == null) {
                        // Unavailable is terminal for this negotiated source; never poll copy creation.
                        spec = spec.copy(cloudSource = null)
                        return@launch
                    }
                    while (gestures.isSeekGestureActive && cloudSourceCurrent(owner, source, account, generation, authentication)) delay(100)
                    if (!cloudSourceCurrent(owner, source, account, generation, authentication)) return@launch
                    cloudSourceJob = null
                    adoptCloudSource(owner, source, ready)
                } catch (_: kotlinx.coroutines.CancellationException) {
                } catch (_: Exception) {
                    // The authorized proxy remains usable; reconnect the subscription on foreground entry.
                } finally {
                    if (cloudSourceJob === currentCoroutineContext()[Job]) cloudSourceJob = null
                }
            }
        } else if (cloud.status == "ready") {
            launchCloudRefresh(owner, "scheduled")
            if (playbackFirstFrameReported) markCloudSourceActive(owner)
        }
    }

    private fun launchCloudRefresh(owner: Player, reason: String, upstreamStatus: Int? = null, upstreamError: String? = null) {
        val source = spec
        val cloud = source.cloudSource?.takeIf { it.status == "ready" } ?: return
        val account = client.token
        val generation = cloudSourceEpoch
        val authentication = playbackAuthentication.captureProgress() ?: return
        cloudRefreshJob?.cancel()
        cloudRefreshJob = scope.launch {
            try {
                if (reason == "scheduled") delay((cloud.refreshAtMs - System.currentTimeMillis()).coerceIn(0, 86_400_000))
                if (!cloudSourceCurrent(owner, source, account, generation, authentication)) return@launch
                cloudRefreshInFlight = true
                val ready = withTimeout(30_000) { client.refreshCloudPlayback(source, reason, upstreamStatus, upstreamError) }
                while (gestures.isSeekGestureActive && cloudSourceCurrent(owner, source, account, generation, authentication)) delay(100)
                if (!cloudSourceCurrent(owner, source, account, generation, authentication)) return@launch
                cloudRefreshJob = null; cloudRefreshInFlight = false
                adoptCloudSource(owner, source, ready)
            } catch (_: TimeoutCancellationException) {
                if (cloudSourceCurrent(owner, source, account, generation, authentication) &&
                    (reason == "auth_error" || cloudAuthRefreshPending))
                    showError("원본 재생 인증 응답이 늦어 중단했습니다. 같은 위치에서 다시 시도해 주세요.")
            } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (_: Exception) {
                if (cloudSourceCurrent(owner, source, account, generation, authentication) &&
                    (reason == "auth_error" || cloudAuthRefreshPending))
                    showError("원본 재생 인증을 갱신하지 못했습니다. 같은 위치에서 다시 시도해 주세요.")
            } finally {
                if (cloudRefreshJob === currentCoroutineContext()[Job]) {
                    cloudRefreshJob = null; cloudRefreshInFlight = false; cloudAuthRefreshPending = false
                }
            }
        }
    }

    /** Commit a complete source snapshot; never graft one provider's headers onto another URL. */
    private fun adoptCloudSource(owner: Player, previousSource: PlaybackSpec, negotiated: PlaybackSpec) {
        if (player !== owner || !visible || exiting || isDestroyed || refreshing || navigationLoading || conversionLoading ||
            spoilerPreparing || gestures.isSeekGestureActive || !negotiated.isCloudDirect ||
            negotiated.partId != previousSource.partId || negotiated.itemId != previousSource.itemId ||
            negotiated.libraryId != previousSource.libraryId || negotiated.viewItemId != previousSource.viewItemId ||
            negotiated.sessionId != previousSource.sessionId || closeLockedSpoilerPlayback()) return
        // Metadata, quality and subtitle choices may have changed while the credentials were fetched.
        val ready = client.mergeCurrentCloudPlayback(spec, negotiated)
        capturePosition()
        val playing = gestures.playWhenReadyBeforeSeek ?: if (owner is ExoPlayer && !exoValidated) resumeWhenVisible else owner.playWhenReady
        if (ready.url == previousSource.url && ready.headers == previousSource.headers && owner.playerError == null) {
            // Only the server context/subtitle ticket changed; keep the decoder and byte connection.
            spec = ready.copy(resumeMs = lastPosition)
            playerTransportSpec = spec
            startCloudSourceLifecycle()
            enqueueProgress(if (owner.isPlaying) "playing" else "paused")
            return
        }
        val previous = hlsSnapshot(lastPosition, playing)
        settleWatchTime(false)
        val watchedBefore = watchedMs
        enqueueProgress(if (owner.isPlaying) "playing" else "paused")
        // applyConversionPlayback restores explicit native/local/server subtitle choices and the
        // current position. The stored engine, speed and picture settings remain unchanged.
        applyConversionPlayback(ready, previous)
        watchedMs = watchedBefore
    }

    private fun markCloudSourceActive(owner: Player) {
        if (player !== owner || !spec.isCloudDirect || !playbackFirstFrameReported || !visible || exiting || isDestroyed) return
        val source = spec
        val key = "${source.sessionId}:${source.partId}:${source.cloudSource?.credentialGeneration}"
        if (cloudActiveGeneration == key || cloudActiveJob?.isActive == true) return
        val account = client.token
        val generation = cloudSourceEpoch
        val authentication = playbackAuthentication.captureProgress() ?: return
        cloudActiveJob = scope.launch {
            try {
                withTimeout(8_000) { client.markCloudPlaybackActive(source) }
                if (cloudSourceCurrent(owner, source, account, generation, authentication)) cloudActiveGeneration = key
            } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (_: Exception) {
                // Presence acknowledgement must never delay or interrupt decoded video.
            } finally {
                if (cloudActiveJob === currentCoroutineContext()[Job]) cloudActiveJob = null
            }
        }
    }

    private fun recoverCloudAuthentication(owner: Player, error: PlaybackException): Boolean {
        val cloud = spec.cloudSource?.takeIf { it.status == "ready" && it.provider == "gdrive" } ?: return false
        if (player !== owner || !visible || !activityStarted || exiting || isDestroyed || refreshing || navigationLoading ||
            conversionLoading || spoilerPreparing || closeLockedSpoilerPlayback()) return false
        var cause: Throwable? = error.cause
        var response: HttpDataSource.InvalidResponseCodeException? = null
        repeat(12) {
            if (response == null && cause is HttpDataSource.InvalidResponseCodeException)
                response = cause as HttpDataSource.InvalidResponseCodeException
            cause = cause?.cause
        }
        val failure = response ?: return false
        if (failure.responseCode !in setOf(401, 403)) return false
        val reason = if (failure.responseCode == 403) cloudAuthenticationError(failure.responseBody) ?: return false else null
        if (cloudRefreshInFlight) {
            cloudAuthRefreshPending = true
            showError("원본 재생 인증을 갱신하고 있습니다…")
            return true
        }
        if (cloudAuthRecoveryAttempts >= 2 || cloudAuthRecoveryGeneration == cloud.credentialGeneration) return false
        cloudAuthRecoveryGeneration = cloud.credentialGeneration; cloudAuthRecoveryAttempts++
        cloudAuthRefreshPending = true
        showError("원본 재생 인증을 갱신하고 있습니다…")
        launchCloudRefresh(owner, "auth_error", failure.responseCode, reason)
        return true
    }

    private fun preparePlayback(autoStart: Boolean, liveSubrip: LiveSubripHandoff? = null) {
        cancelForegroundReconnect()
        needsForegroundReconnect = false
        suspendPlaybackCandidate = null
        rememberHlsTransport(spec)
        // Resume may be changed after playback/decision (verified progress,
        // next episode, or Activity recreation). A fixed HLS origin cannot be rewritten.
        if (spec.isHlsConversion && lastPosition.coerceAtLeast(0) != spec.streamStartPositionMs) {
            requestHlsPosition(lastPosition, autoStart)
            return
        }
        val previousAudioTracks = player?.currentTracks?.groups.orEmpty().filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { group -> (0 until group.length).map { index ->
                group.getTrackFormat(index).let { PlaybackTrackPreference(it.language, it.label) }
            } }
        val restoreSubrip = liveSubripIdentity?.streamIndex?.takeIf {
            subtitlesEnabled && externalSubtitleId == null && localSubtitleActiveId == null &&
                embeddedServerSubtitleId == null && playerTransportSpec?.let { previous ->
                    previous.url == spec.url && previous.partId == spec.partId && previous.sessionId == spec.sessionId &&
                        previous.libraryId == spec.libraryId && previous.itemId == spec.itemId && previous.viewItemId == spec.viewItemId
                } == true
        }
        ensureSubtitleDefaults()
        ensureLocalSubtitleSource()
        ensureStudySource()
        prepared = false
        releasePlayer()
        diagnosticStartedAt = SystemClock.elapsedRealtime()
        lastDiagnosticAt = 0L
        playbackFirstFrameReported = false
        playerView.visibility = View.VISIBLE
        errorPanel.getChildAt(1).apply { visibility = View.VISIBLE; isEnabled = true }
        completionGate().seek(lastPosition)
        completed = false; prepared = false; errorPanel.visibility = View.GONE
        resumeWhenVisible = autoStart
        val current = spec
        val account = client.token
        beginMoviePartsLookup(current, account)
        beginMovieRevisionLookup(current, account)
        val generation = engineGeneration
        val key = "${current.sessionId}:${current.partId}"
        // Keep the current choice across transport retries/conversion. An explicit
        // engine menu selection updates it immediately for this item as well.
        val contentKey = "${current.libraryId}:${current.itemId}:${current.partId}:${current.viewItemId}"
        if (enginePreferenceContentKey != contentKey) {
            enginePreferenceContentKey = contentKey
            enginePreferenceForContent = playbackEnginePreference()
        }
        // No metadata preflight or temporary MPV probe: the selected engine opens
        // this file itself. The same stored choice applies to following episodes.
        exoSubtitleUnavailable = null
        exoNativeDefaultChecked = false
        val useExo = engineStart(enginePreferenceForContent) == EngineStart.MANUAL_EXO
        if (liveSubrip != null && useExo) pendingTextPreference = null
        startPreparedPlayer(null, useExo, manualExo = useExo,
            sourceHasAudio = current.selectedAudioCodec != null, liveSubrip = liveSubrip.takeIf { useExo })
        if (!useExo && restoreSubrip != null) (player as? MpvPlayer)?.let { restoreLiveSubrip(it, restoreSubrip) }
    }

    /** A background lookup must never delay starting playback or cross an account change. */
    private fun beginMoviePartsLookup(source: PlaybackSpec, account: String?) {
        val key = "${source.sessionId}:${source.libraryId}:${source.viewItemId}:${source.itemId}:${source.partId}"
        if (moviePartsKey == key && moviePartsJob?.isActive == true) return
        if (moviePartsKey == key && moviePartsResolved) return
        moviePartsJob?.cancel()
        moviePartsKey = key
        moviePartsResolved = false
        movieParts = null
        movieServerConflict = false
        waitingForMoviePartsAtEnd = false
        if (source.sourceItem?.type != "movie") {
            moviePartsResolved = true
            return
        }
        moviePartsJob = scope.launch {
            var notified = false
            while (moviePartsKey == key && client.token == account && !exiting && !isDestroyed) {
                var resolved: VerifiedMovieParts? = null
                for (retryDelay in listOf(0L, 1_000L, 3_000L)) {
                    if (retryDelay > 0) delay(retryDelay)
                    resolved = try { withTimeout(5_000) { client.movieParts(source) } }
                        catch (cancelled: kotlinx.coroutines.CancellationException) {
                            if (cancelled is TimeoutCancellationException) null else throw cancelled
                        } catch (_: Exception) { null }
                    if (resolved != null) break
                }
                if (moviePartsKey != key || client.token != account || exiting || isDestroyed) return@launch
                movieParts = resolved
                moviePartsResolved = true
                if (waitingForMoviePartsAtEnd) {
                    waitingForMoviePartsAtEnd = false
                    finishCompletedPlayback()
                } else if (resolved != null && prepared && player != null && !refreshing) {
                    // Flush a normal single-file position after a temporary lookup failure.
                    enqueueProgress(if (player?.isPlaying == true) "playing" else "paused")
                }
                if (resolved != null || exiting || isDestroyed) return@launch
                if (!notified) {
                    notified = true
                    toast("영상 파일 정보를 확인하지 못해 시청 기록을 서버에 저장하지 못할 수 있습니다.")
                }
                delay(30_000)
            }
        }
    }

    /** Initial progress is optional for fast playback; retry before relying on local resume. */
    private fun beginMovieRevisionLookup(source: PlaybackSpec, account: String?) {
        val key = "${source.sessionId}:${source.libraryId}:${source.viewItemId}:${source.itemId}:${source.partId}"
        if (movieRevisionKey == key && movieRevisionJob?.isActive == true) return
        if (movieRevisionKey != key)
            movieAutomaticResumeConfirmed = !source.multipartAutoResume || source.multipartServerRevision != null
        movieRevisionJob?.cancel()
        movieRevisionKey = key
        movieRevisionFirstPassComplete = false
        waitingForMovieRevisionAtEnd = false
        if (source.sourceItem?.type != "movie" || source.multipartServerRevision != null) {
            movieRevisionFirstPassComplete = true
            return
        }
        movieRevisionJob = scope.launch {
            while (movieRevisionKey == key && client.token == account && !exiting && !isDestroyed) {
                var result: io.mirr.shynigsy.data.VerifiedMovieProgress? = null
                for (retryDelay in listOf(0L, 1_000L, 3_000L)) {
                    if (retryDelay > 0) delay(retryDelay)
                    result = try {
                        withTimeout(5_000) {
                            PlaybackCompletionSignals.withWatchMutation {
                                client.movieProgress(source)?.also { observed ->
                                    source.sessionId?.let { movieServerRevisions[it] = observed.revision }
                                }
                            }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        if (cancelled is TimeoutCancellationException) null else throw cancelled
                    } catch (_: Exception) { null }
                    if (result != null) break
                }
                if (movieRevisionKey != key || client.token != account || exiting || isDestroyed) return@launch
                movieRevisionFirstPassComplete = true
                val observed = result
                if (observed != null && samePlaybackPresenceSource(source, spec) &&
                    source.sessionId?.let(movieServerRevisions::get) == observed.revision) {
                    if (source.multipartAutoResume && !movieAutomaticResumeConfirmed &&
                        ((observed.partId != null && observed.partId != source.partId) ||
                            (observed.watched == true && source.sourceItem?.watched != true))) {
                        // The initial progress request timed out and defaulted to a
                        // different file. Do not overwrite another device's resume.
                        movieServerConflict = true; waitingForMoviePartsAtEnd = false; waitingForMovieRevisionAtEnd = false
                        resumeWhenVisible = false; player?.pause(); dismissContinuousLoading()
                        showError("서버의 이어보기 파일이 변경되었습니다.\n목록으로 돌아간 뒤 다시 재생해 주세요.")
                        errorPanel.getChildAt(1).apply { visibility = View.GONE; isEnabled = false }
                        if (television) errorPanel.getChildAt(2).requestFocus()
                        return@launch
                    }
                    movieAutomaticResumeConfirmed = true
                    spec = spec.copy(multipartServerRevision = observed.revision, multipartServerPartId = observed.partId,
                        sourceItem = spec.sourceItem?.copy(watched = observed.watched ?: spec.sourceItem?.watched ?: false))
                    if (prepared && player != null && !refreshing)
                        enqueueProgress(if (player?.isPlaying == true) "playing" else "paused")
                }
                if (waitingForMovieRevisionAtEnd) {
                    waitingForMovieRevisionAtEnd = false
                    finishCompletedPlayback()
                }
                if (observed != null || exiting || isDestroyed) return@launch
                delay(30_000)
            }
        }
    }

    private fun startPreparedPlayer(candidate: PlaybackCodecInfo?, useExo: Boolean,
        chapterCarry: OriginalChapterCredits? = null, manualExo: Boolean = false, manualProbe: Boolean = false,
        sourceHasAudio: Boolean = false, headerExo: Boolean = false, manualIgnoreText: Boolean = false,
        preparedEmbedded: PreparedEmbeddedOverlay? = null, liveSubrip: LiveSubripHandoff? = null,
        nativeTextProbe: Boolean = false) {
        // A stale retry/legacy callback must also obey the saved explicit choice.
        val selectedExo = enginePreferenceForContent == PlaybackEnginePreference.EXO
        if (useExo != selectedExo) {
            startPreparedPlayer(null, selectedExo, chapterCarry, manualExo = selectedExo,
                sourceHasAudio = sourceHasAudio, liveSubrip = liveSubrip.takeIf { selectedExo })
            return
        }
        val recoveryKey = "${spec.libraryId}:${spec.itemId}:${spec.partId}:${spec.viewItemId}"
        if (exoNetworkRecoveryContentKey != recoveryKey) {
            cancelPendingExoNetworkRecovery()
            exoNetworkRecoveryContentKey = recoveryKey
            exoNetworkRecoveryPolicy.reset()
        }
        // Validate the account/asset binding before either engine opens the byte URL.
        // ShyniClient returns provider-only headers for cloud sources; it never mixes session/PIN headers.
        val headers = try { client.playbackHeaders(spec) } catch (_: Exception) {
            cancelCloudSourceLifecycle()
            showError("현재 계정의 재생 권한을 확인하지 못했습니다. 영상을 다시 열어 주세요.")
            return
        }
        val exoEffectContentKey = subtitlePlaybackContentKey(spec)
        val attemptingExoPassthrough = useExo && exoAudioPassthroughEnabled(audioPassthroughEnabled(), speed) &&
            exoAudioPassthroughBypassContent != exoEffectContentKey
        val picturePlan = exoPictureGraphPlan(renderPictureSettings(),
            exoPictureEffectsBypassed(exoEffectContentKey, exoPictureBypassContent))
        val attemptingExoEffects = useExo && picturePlan != ExoPictureGraphPlan.NONE
        val hdrProfile = if (useExo && android.os.Build.VERSION.SDK_INT >= 33 &&
            !exoPictureEffectsBypassed(exoEffectContentKey, exoPictureBypassContent) &&
            exoHdrSourceAllowed(spec.sourceVideoCodec)) HdrMidtones.forDisplay(window.decorView.display) else null
        val midtones = if (attemptingExoEffects || hdrProfile != null) ExoHdrMidtoneRoute(hdrProfile, spec.sourceVideoCodec) else null
        midtones?.setPictureSettings(hdrPictureSettings)
        midtones?.setHdrMidtonePercent(hdrMidtonePercent)
        exoMidtones = midtones
        var initializingExo: ExoPlayer? = null
        val created: Player = try {
            if (useExo) try {
                // Media3 normally logs exception stack traces that can include signed URLs.
                // Keep its logs off; this activity reports only sanitized error codes.
                androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF)
                val data = DefaultDataSource.Factory(this, ExoPlaybackHttpTransport.scopedFactory(spec.url, headers))
                // The source may contain SRT even if the server omitted its row.
                val subripSeek = if (!spec.isServerConversion) MatroskaSubripSeek() else null
                matroskaSubripSeek = subripSeek
                val mediaSource = if (subripSeek == null) DefaultMediaSourceFactory(data)
                    else DefaultMediaSourceFactory(data, subripSeek.extractors())
                ExoPlayer.Builder(this).apply {
                    setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
                    val passthrough = attemptingExoPassthrough
                    val renderers = if (picturePlan != ExoPictureGraphPlan.NONE || hdrProfile != null)
                        ExoPictureRenderersFactory(this@NativePlayerActivity, passthrough)
                    else ExoAudioRenderersFactory(this@NativePlayerActivity, passthrough)
                    setRenderersFactory(midtones?.wrap(renderers) ?: renderers)
                }.setMediaSourceFactory(mediaSource)
                    .setLoadControl(exoPlaybackLoadControl(fastOriginalNetwork(this@NativePlayerActivity, spec.isServerConversion)))
                    .setHandleAudioBecomingNoisy(true).build().apply {
                        initializingExo = this
                        setAudioAttributes(AudioAttributes.DEFAULT, true)
                        // The renderer defers these manual SDR effects until it knows the selected formats.
                        if (picturePlan != ExoPictureGraphPlan.NONE) {
                            val pipeline = ExoPicturePipeline(renderPictureSettings(), picturePlan, exoQualityTargetSize())
                            setVideoEffects(pipeline.effects)
                            exoPictureEffect = pipeline.color; exoPictureOwner = this
                            exoNoiseEffect = pipeline.noise; exoPicturePlan = pipeline.plan
                            exoQualityEffect = pipeline.quality
                        }
                    }.let { raw ->
                        if (!spec.isServerConversion) raw else {
                            var owner: ExoServerHlsPlayer? = null
                            ExoServerHlsPlayer(raw, lastDuration, if (spec.isHlsConversion) spec.streamStartPositionMs else lastPosition,
                                allowBufferedHlsSeek = spec.isHlsConversion,
                                maySeek = {
                                    owner != null && player === owner && mayAcceptHlsSeek(
                                        currentPlayer = true, closing = exiting || isDestroyed,
                                        ownSeekRunning = hlsSeekJob?.isActive == true,
                                        refreshing = refreshing, conversionLoading = conversionLoading,
                                        navigationLoading = navigationLoading,
                                        spoilerRotating = spoilerPreparing || spoilerRotationJob?.isActive == true)
                                },
                                onSeekSourcePosition = { target ->
                                    if (owner != null && player === owner && !exiting) {
                                        val playing = gestures.playWhenReadyBeforeSeek ?: raw.playWhenReady
                                        if (spec.isHlsConversion) requestHlsPosition(target, playing)
                                        else refreshTicketAndRestart(playing)
                                    }
                                }).also { wrapped ->
                                owner = wrapped
                                if (exoPictureOwner === raw) exoPictureOwner = wrapped
                            }
                        }
                    }
            } catch (_: Exception) {
                initializingExo?.release()
                initializingExo = null
                exoPictureEffect = null; exoNoiseEffect = null; exoQualityEffect = null
                exoPictureOwner = null; exoPicturePlan = ExoPictureGraphPlan.NONE
                if (mayRetryExoWithoutPictureEffects(attemptingExoEffects, exoEffectContentKey, exoPictureBypassContent)) {
                    exoPictureBypassContent = exoEffectContentKey
                    toast("이 영상은 보정 없이 재생합니다.")
                    startPreparedPlayer(candidate, true, chapterCarry, manualExo, manualProbe, sourceHasAudio, headerExo, manualIgnoreText, preparedEmbedded, liveSubrip)
                    return
                }
                if (exoRestoreSubtitlePending) spec = spec.copy(subtitlesPending = true)
                exoRestoreSubtitlePending = false
                onPlayerInitializationFailure()
                return
            } else MpvPlayer(this, headers, preferSoftwareDecode = spec.preferSoftwareDecode,
                serverConversion = spec.isServerConversion, sourceDurationMs = lastDuration,
                    passthroughEnabled = audioPassthroughEnabled(),
                    cloudDirect = spec.isCloudDirect,
                    hlsStreamStartPositionMs = spec.streamStartPositionMs.takeIf { spec.isHlsConversion })
        } catch (_: LinkageError) {
            initializingExo?.release()
            exoPictureEffect = null; exoNoiseEffect = null; exoQualityEffect = null
            exoPictureOwner = null; exoPicturePlan = ExoPictureGraphPlan.NONE
            if (mayRetryExoWithoutPictureEffects(attemptingExoEffects, exoEffectContentKey, exoPictureBypassContent)) {
                exoPictureBypassContent = exoEffectContentKey
                toast("이 영상은 보정 없이 재생합니다.")
                startPreparedPlayer(candidate, true, chapterCarry, manualExo, manualProbe, sourceHasAudio, headerExo, manualIgnoreText, preparedEmbedded, liveSubrip)
                return
            }
            onPlayerInitializationFailure()
            return
        } catch (_: Exception) {
            initializingExo?.release()
            exoPictureEffect = null; exoNoiseEffect = null; exoQualityEffect = null
            exoPictureOwner = null; exoPicturePlan = ExoPictureGraphPlan.NONE
            onPlayerInitializationFailure()
            return
        }
        manualExoProbePending = false
        manualNativeTextProbePending = false
        mpvProbePending = false
        manualExoInUse = manualExo && created is ExoPlayer
        liveSubripIdentity = liveSubrip?.identity.takeIf { manualExoInUse }
        manualExoSourceHasAudio = manualExoInUse && sourceHasAudio
        manualExoIgnoreText = manualIgnoreText && (manualExoProbePending || manualExoInUse)
        manualEmbeddedOverlay = preparedEmbedded.takeIf { manualExoIgnoreText }
        if (manualExoInUse && manualEmbeddedOverlay != null) {
            subtitleTimeline = manualEmbeddedOverlay?.timeline
            subtitleOverlayOwner = manualEmbeddedOverlay?.owner
            pendingEmbeddedSubtitle = null
        }
        headerExoInUse = headerExo && created is ExoPlayer
        mpvHeaderHandoffPending = false
        exoValidated = created !is ExoPlayer
        gestures.seekTimeoutMs = if (spec.isServerConversion) 30_000 else 8_000
        player = created
        playerTransportSpec = spec
        retireUnusedHlsTransports()
        if (created is MpvPlayer) {
            created.allowHdrMidtones = HdrMidtones.allowsCodec(spec.sourceVideoCodec)
            created.setHdrMidtonePercent(hdrMidtonePercent)
            created.onHdrPictureUnavailable = {
                if (player === created && !exiting && !isDestroyed) {
                    pictureDialog?.refreshOutput()
                    toast("HDR 영상 보정을 중단했습니다. 영상 보정에서 화면 밝기를 조절할 수 있습니다.")
                }
            }
            created.mayRequestHlsSeek = {
                mayAcceptHlsSeek(currentPlayer = player === created,
                    closing = exiting || isDestroyed,
                    ownSeekRunning = hlsSeekJob?.isActive == true,
                    refreshing = refreshing, conversionLoading = conversionLoading,
                    navigationLoading = navigationLoading,
                    spoilerRotating = spoilerPreparing || spoilerRotationJob?.isActive == true)
            }
            created.onHlsSeekRequested = { target ->
                if (player === created && !exiting) requestHlsPosition(target,
                    gestures.playWhenReadyBeforeSeek ?: created.playWhenReady)
            }
            created.onDirectHostFitChanged = { fit ->
                if (player === created && !isDestroyed) applyMpvHostResize(fit)
            }
            created.onLibraryShaderUnavailable = { id ->
                if (player === created && pictureSettings.libraryShaderId == id) {
                    pictureSettings = pictureSettings.copy(libraryShaderId = null)
                    pictureStore.writeCurrent(pictureSettings)
                    created.setPictureSettings(renderPictureSettings(), hdrPictureSettings)
                    pictureDialog?.refreshShaderSelection()
                    toast("이 기기에서 셰이더를 적용할 수 없어 셰이더 모음을 껐습니다.")
                }
            }
            created.onDeviceColorUnavailable = {
                if (player === created && ::spec.isInitialized) {
                    colorDeviceBypassedKey = subtitlePlaybackContentKey(spec)
                    stopColorSampler()
                    created.setPictureSettings(renderPictureSettings(), hdrPictureSettings)
                    colorDialog?.refreshStatus()
                    toast("이 영상에서는 기기 색감 맞춤을 적용할 수 없어 원래 색상으로 재생합니다.")
                }
            }
            created.onDarkNoiseUnavailable = {
                if (player === created && pictureSettings.hasSpatialEffects) {
                    val effect = when {
                        pictureSettings.sharpness == 0 -> "노이즈 감소"
                        pictureSettings.darkNoise == 0 -> "선명도 보정"
                        else -> "선명도 보정과 노이즈 감소"
                    }
                    toast("이 영상에서 $effect 적용을 일시 중단합니다.")
                }
            }
        }
        applyPictureToPlayer()
        chapterCreditsOwner = created.takeIf { created is ExoPlayer && chapterCarry != null &&
            chapterCarry.source == originalChapterSource(spec) }
        chapterCreditsEvidence = chapterCarry.takeIf { chapterCreditsOwner === created }
        chapterCreditsCaptureGate.reset()
        if (created is MpvPlayer) originalChapterSource(spec)?.let { chapterCreditsCaptureGate.bind(created, it) }
        playbackMetadataGate.reset()
        playbackNeighbors = null
        neighborVideoSize = null
        updateNavigationButtons()
        applyResizeMode()
        mpvSubtitleController.reset()
        (created as? MpvPlayer)?.nativeSubtitleVisibility = false
        created.trackSelectionParameters = created.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(spec.selectedAudioLanguage)
            .setPreferredTextLanguages("ko", "kor")
            .setSelectUndeterminedTextLanguage(true).build()
        created.setPlaybackSpeed(speed)
        var initialAudioApplied = false
        var audioUnavailableReported = false
        created.addListener(object : Player.Listener {
            override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                if (player !== created) return
                renderEmbeddedCues(cueGroup)
            }
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                if (player !== created) return
                if (created is ExoPlayer) matroskaSubripSeek?.select(tracks)
                if (created is ExoPlayer) applyExoPictureAspectRatio(created)
                if (created is ExoPlayer && exoPictureOwner === created) {
                    // Decoded colour metadata may arrive after the initial graph was installed.
                    exoPictureEffect?.update(renderPictureSettings())
                }
                if (created is ExoPlayer && shouldCheckExoPictureRoute(renderPictureSettings(), exoPictureUnsupportedReason(tracks),
                        subtitlePlaybackContentKey(spec), exoPictureBypassContent) &&
                    handleUnsupportedExoPicture(created)) return
                if (created is ExoPlayer && liveSubripIdentity != null && !tracks.isEmpty) bindLiveSubrip(created, tracks)
                applyAutomaticSubtitleDefault(created)
                resolvePendingEmbeddedSubtitle()
                restorePendingTextPreference()
                resolveInitialExoSubtitle(created)
                if (awaitingEmbeddedSubtitle && externalSubtitleId == null && localSubtitleActiveId == null) selectEmbeddedSubtitleFallback()
                renderEmbeddedCues(created.currentCues)
                if (initialAudioApplied) return
                val audioTracks = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
                    (0 until group.length).map { index -> group to index }
                }
                if (audioTracks.isEmpty()) return
                initialAudioApplied = true
                val trackNumber = engineAudioTrackNumber?.takeIf { !spec.isServerConversion && it.first == subtitlePlaybackContentKey(spec) }?.second
                val exact = trackNumber?.let { wanted ->
                    audioTracks.singleOrNull { (group, index) ->
                        val id = group.getTrackFormat(index).id
                        (if (created is MpvPlayer) created.matroskaAudioTrackNumber(id) else id?.toIntOrNull()) == wanted
                    }
                }
                val restored = exact ?: pendingAudioPreference?.let { preference ->
                    matchingPlaybackTrack(preference, audioTracks.map { (group, index) ->
                        group.getTrackFormat(index).let { PlaybackTrackPreference(it.language, it.label) }
                    })?.let(audioTracks::get)
                }
                pendingAudioPreference = null
                val selected = restored ?: spec.selectedAudioStreamOrdinal?.let { audioTracks.getOrNull(it) }
                if (selected != null && selected.first.isTrackSupported(selected.second, true)) {
                    if (exact != null || trackNumber == null) engineAudioTrackNumber = null
                    created.trackSelectionParameters = created.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .addOverride(TrackSelectionOverride(selected.first.mediaTrackGroup, listOf(selected.second))).build()
                } else if (selected != null && created is ExoPlayer && audioTracks.any { (g, i) -> g.isTrackSupported(i, true) }) {
                    toast("선택한 오디오를 지원하지 않아 재생 가능한 오디오를 사용합니다. 설정에서 오디오 트랙을 선택할 수 있습니다.")
                }
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (player !== created) return
                if (state == Player.STATE_ENDED && !visible &&
                    suspendPlaybackCandidate?.let { samePlaybackPresenceSource(it, spec) } == true) {
                    needsForegroundReconnect = true
                    return
                }
                if (state != Player.STATE_READY) {
                    exoNetworkRecoveryPolicy.interrupted()
                    spatialLoad?.interrupt()
                }
                if (state == Player.STATE_READY) {
                    if (created is ExoPlayer) {
                        if (liveSubripIdentity != null) bindLiveSubrip(created, created.currentTracks)
                        when (unsupportedExoAvType(created.currentTracks)) {
                            C.TRACK_TYPE_VIDEO -> {
                                created.pause()
                                showError("ExoPlayer에서 이 영상의 비디오 트랙을 지원하지 않습니다. 재생 엔진 선택에서 MPV를 선택해 주세요.")
                                return
                            }
                            C.TRACK_TYPE_AUDIO -> if (!audioUnavailableReported && visible) {
                                audioUnavailableReported = true
                                showExoAudioUnavailable(created)
                            }
                        }
                        if (!exoValidated) {
                            exoValidated = true
                            created.playWhenReady = resumeWhenVisible && visible
                        }
                    }
                    acceptPreparedPlayer(created)
                } else if (state == Player.STATE_ENDED && !exiting && !refreshing) {
                    if (created is ExoPlayer && currentTextRequiresMpv(1) &&
                        (pendingExoTextSeekTarget != null || gestures.isSeekGestureActive)) return
                    if (mpvProbePending) { finishMpvProbe?.invoke(); return }
                    if (created is ExoPlayer && !exoValidated) { fallbackFromExo(created); return }
                    handler.post {
                        if (player === created && !exiting && !refreshing &&
                            (visible || suspendPlaybackCandidate == null) &&
                            !isExoEmbeddedSeekPending(created) && !maybeRepeatStudy(created) && created.reconcilePlaybackCompletion())
                            finishCompletedPlayback()
                    }
                }
                refreshSegmentActions()
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (player !== created) return
                pip?.refresh()
                if (visible && spec.cloudSource != null && created is ExoPlayer && !exoValidated &&
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) resumeWhenVisible = playWhenReady
                if (!playWhenReady) {
                    exoNetworkRecoveryPolicy.interrupted()
                    cancelPendingExoNetworkRecovery(showFailure = true)
                }
                if (!spec.isHlsConversion || hlsInternalPause) return
                if (hlsSeekJob?.isActive == true) {
                    hlsSeekQueue.setPlayIntent(playWhenReady)
                    conversionResumeWhenVisible = playWhenReady
                    resumeWhenVisible = playWhenReady
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player !== created) return
                if (!isPlaying) spatialLoad?.interrupt()
                if (mpvProbePending) return
                if (!isPlaying) capturePosition()
                settleWatchTime(visible && isPlaying)
                if (prepared && !isPlaying && !gestures.isSeekGestureActive && !refreshing && !exiting) enqueueProgress("paused")
                if (isPlaying && playbackFirstFrameReported && !subtitleListFailed) loadDeferredSubtitles(created)
                refreshSegmentActions()
            }
            override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
                if (player === created) refreshSegmentActions()
            }
            override fun onPlayerError(error: PlaybackException) {
                if (player !== created) return
                if (created is ExoPlayer) syncExoMidtoneRoute(created)
                // The transport was healthy when it was suspended. A disconnect after
                // the screen turns off belongs to the old connection, not the next one.
                if (!visible && suspendPlaybackCandidate?.let { samePlaybackPresenceSource(it, spec) } == true) {
                    needsForegroundReconnect = true
                    return
                }
                if (spec.sourceItem?.isSpoiler == false) Log.w("ShyniflexPlayback",
                    "stage=player_error engine=${if (created is ExoPlayer) "exo" else "mpv"} " +
                        playbackFailureDiagnostic(error.errorCode, error.cause))
                if (mpvProbePending) {
                    mpvProbePending = false; finishMpvProbe = null
                    manualExoProbePending = false
                    mpvHeaderHandoffPending = false
                    handler.removeCallbacks(engineProbeTimeout)
                    mpvProbeJob?.cancel(); mpvProbeJob = null
                }
                settleWatchTime(false)
                if (created is ExoPlayer && !audioOutputChangeBlocked() &&
                    retryExoAudioAsPcm(attemptingExoPassthrough,
                        exoAudioPassthroughBypassContent == exoEffectContentKey, error.errorCode)) {
                    exoAudioPassthroughBypassContent = exoEffectContentKey
                    val retryPlayIntent = gestures.playWhenReadyBeforeSeek ?:
                        if (visible && exoValidated) created.playWhenReady else resumeWhenVisible
                    handler.post {
                        if (player === created && !audioOutputChangeBlocked()) {
                            toast("연결한 장치에서 음성을 처리하지 못해 일반 음성으로 재생합니다.")
                            restartPlaybackAtCurrentPosition(playIntent = retryPlayIntent)
                        }
                    }
                    return
                }
                if (created is ExoPlayer && exoPictureOwner === created &&
                    exoPictureUnsupportedReason(created.currentTracks) == ExoPictureUnsupportedReason.DRM &&
                    handleUnsupportedExoPicture(created)) return
                if (created is ExoPlayer && (shouldFallbackFromExo(error.errorCode) ||
                        isExoPictureProcessingError(error.errorCode)) && retryExoWithoutPictureEffects(created)) return
                if (created is ExoPlayer && (shouldFallbackFromExo(error.errorCode) ||
                        (exoPictureOwner === created && isExoPictureProcessingError(error.errorCode))) && !exiting && !refreshing) {
                    if (exoPictureOwner === created) captureTrackPreferencesForReplacement()
                    fallbackFromExo(created)
                    return
                }
                // Unlock revokes the old grant. If the old connection closes while
                // its replacement is being prepared, finish that one handoff.
                if (spoilerPreparing && spoilerRotationJob?.isActive == true) {
                    capturePosition()
                    return
                }
                if (conversionRestore != null && !exiting) {
                    handler.post { if (player === created) restoreConversion("서버에서 변환 영상을 재생하지 못했습니다.") }
                    return
                }
                if (spec.isHlsConversion && !exiting && !refreshing && hlsRecoveryClientSession != spec.sessionId) {
                    hlsRecoveryClientSession = spec.sessionId
                    capturePosition()
                    // onPause temporarily pauses the decoder; preserve the intent
                    // saved for returning to the foreground if its error arrives late.
                    requestHlsPosition(lastPosition,
                        if (visible) created.playWhenReady else resumeWhenVisible, recovery = true)
                    return
                }
                if (recoverCloudAuthentication(created, error)) return
                if (scheduleExoNetworkRecovery(created, error)) return
                if (!exiting && !refreshing) {
                    showError(playbackFailureMessage(error.errorCode))
                    enqueueProgress("paused")
                }
            }
            override fun onRenderedFirstFrame() {
                if (player !== created) return
                if (created is ExoPlayer) applyExoPictureAspectRatio(created)
                if (created is ExoPlayer && exoPictureOwner === created) {
                    // Decoded colour metadata may arrive after the initial graph was installed.
                    exoPictureEffect?.update(renderPictureSettings())
                }
                exoPictureFrameTimeout?.let(handler::removeCallbacks); exoPictureFrameTimeout = null
                if (!playbackFirstFrameReported && spec.sourceItem?.isSpoiler == false) {
                    Log.i("ShyniflexPlayback", "stage=first_frame engine=${if (created is ExoPlayer) "exo" else "mpv"}" +
                        " elapsed_ms=${(SystemClock.elapsedRealtime() - diagnosticStartedAt).coerceAtLeast(0)}")
                }
                playbackFirstFrameReported = true
                if (pictureSettings.hasSpatialEffects) updateSpatialLoad(created, force = true)
                captureOriginalChapterCredits(created)
                finishReplacementAfterFirstFrame(created)
                pip?.refresh()
                markCloudSourceActive(created)
                if (!subtitleListFailed) loadDeferredSubtitles(created)
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (player === created && reason == Player.DISCONTINUITY_REASON_SEEK) stopColorSampler()
                if (player !== created) return
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    spatialLoad?.interrupt()
                    exoNetworkRecoveryPolicy.interrupted()
                    cancelPendingExoNetworkRecovery(showFailure = true)
                    completionGate().seek(newPosition.positionMs)
                    studyRepeat.range?.let { range ->
                        if (newPosition.positionMs < range.startMs - 250 || newPosition.positionMs >= range.endMs)
                            studyRepeat.clear()
                    }
                }
                if (reason == Player.DISCONTINUITY_REASON_SEEK && !gestures.isSeekGestureActive) {
                    lastPosition = newPosition.positionMs.coerceAtLeast(0)
                    pendingSeek = null
                }
                if (reason == Player.DISCONTINUITY_REASON_SEEK && externalSubtitleId == null) subtitleOverlay.subtitleText = ""
                if (reason == Player.DISCONTINUITY_REASON_SEEK)
                    recoveringSubripAfterSeek = created is ExoPlayer && matroskaSubripSeek?.hasSelectedSubrip == true
                if (reason == Player.DISCONTINUITY_REASON_SEEK) updateSubtitleText()
                if (reason == Player.DISCONTINUITY_REASON_SEEK && created is ExoPlayer &&
                    !gestures.isSeekGestureActive) scheduleEmbeddedTextMpvAfterSeek(created, newPosition.positionMs)
                refreshSegmentActions()
            }
        })
        created.setMediaItem(buildMediaItem(), lastPosition.coerceAtLeast(0))
        playerView.player = created
        gestures.attachPlayer(created)
        created.trackSelectionParameters = created.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlesEnabled || externalSubtitleId != null ||
                localSubtitleActiveId != null || (manualExoInUse && manualEmbeddedOverlay != null)).build()
        if (subtitlesEnabled && localSubtitleActiveId == null && liveSubripIdentity == null) {
            val selectedId = embeddedServerSubtitleId ?: externalSubtitleId
            selectedId?.let { id ->
                if (!(manualExoIgnoreText && subtitleTimeline != null &&
                        (externalSubtitleId == id || (manualExoInUse && manualEmbeddedOverlay?.track?.id == id))))
                    spec.subtitles.firstOrNull { it.id == id }?.let(::selectServerSubtitle)
            }
        }
        created.prepare()
        if (created is ExoPlayer && liveSubrip != null) carriedSubripCue = liveSubrip.cue
        keepHlsSessionAlive()
        created.playWhenReady = resumeWhenVisible && visible && created !is ExoPlayer && !mpvProbePending
        startCloudSourceLifecycle()
        if (localSubtitleActiveId != null || (manualExoIgnoreText &&
                (externalSubtitleId != null || manualEmbeddedOverlay != null))) {
            renderEmbeddedCues(created.currentCues); updateSubtitleText()
        }
    }

    private fun onPlayerInitializationFailure() {
        val message = "재생 엔진을 시작하지 못했습니다.\n다시 시도하거나 앱을 다시 시작해 주세요."
        if (conversionRestore == null) {
            showError(message)
            return
        }
        // Let the handoff finish setting up its timeout before restoring the
        // previous source. A newer playback request invalidates this callback.
        val generation = engineGeneration
        handler.post {
            if (generation == engineGeneration && player == null && !exiting && !isDestroyed && conversionRestore != null)
                restoreConversion(message)
        }
    }

    private fun finishReplacementAfterFirstFrame(created: Player) {
        if (player !== created || !canFinishPlaybackHandoff(conversionRestore != null,
                playbackFirstFrameReported, mpvProbePending)) return
        val priorPart = continuousPrevious?.spec
        val wasContinuousHandoff = continuousPrevious != null
        conversionRestore = null
        continuousPrevious = null
        retryEpisodeStart = null
        continuousPlaybackGate.reset()
        dismissContinuousLoading(restoreFocus = true)
        conversionLoading = false
        handler.removeCallbacks(conversionTimeout)
        startCloudSourceLifecycle()
        // The EOF handoff stops the old episode's ticker while loading. Start it
        // again only after the replacement renders, so progress, subtitles and
        // the fallback EOF observer continue for every following episode.
        if (wasContinuousHandoff && visible && !exiting && !isDestroyed) {
            handler.removeCallbacks(ticker)
            handler.post(ticker)
            if (priorPart?.sourceItem?.type == "movie" && priorPart.itemId == spec.itemId &&
                priorPart.libraryId == spec.libraryId && priorPart.viewItemId == spec.viewItemId &&
                priorPart.partId != spec.partId) enqueueProgress(if (created.isPlaying) "playing" else "paused")
        }
        updatePlaybackButtons()
    }

    private fun canRecoverExoNetwork(active: ExoPlayer): Boolean {
        if (player !== active || !visible || exiting || isFinishing || isDestroyed || refreshing ||
            navigationLoading || conversionLoading || spoilerPreparing || gestures.isSeekGestureActive ||
            !playbackFirstFrameReported || !exoValidated || spec.isServerConversion ||
            enginePreferenceForContent != PlaybackEnginePreference.EXO || !active.playWhenReady ||
            active.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
            closeLockedSpoilerPlayback()) return false
        val local = active.currentMediaItem?.localConfiguration ?: return false
        return local.uri.scheme in setOf("http", "https") &&
            androidx.media3.common.util.Util.inferContentType(local.uri) == C.CONTENT_TYPE_OTHER
    }

    private fun scheduleExoNetworkRecovery(active: Player, error: PlaybackException): Boolean {
        if (active !is ExoPlayer || !canRecoverExoNetwork(active) ||
            !isTransientExoNetworkFailure(error.errorCode, error.cause)) return false
        if (exoNetworkRecoveryOwner === active && pendingExoNetworkRecovery != null) return true
        val delayMs = exoNetworkRecoveryPolicy.nextRetryDelayMs() ?: return false
        val generation = engineGeneration
        val sourceKey = exoNetworkRecoveryContentKey
        exoNetworkRecoveryOwner = active
        exoNetworkRecoveryError = error
        val retry = Runnable {
            if (exoNetworkRecoveryOwner !== active || player !== active || generation != engineGeneration ||
                sourceKey != exoNetworkRecoveryContentKey || active.playerError !== error) {
                cancelPendingExoNetworkRecovery()
                return@Runnable
            }
            if (!canRecoverExoNetwork(active)) {
                cancelPendingExoNetworkRecovery(showFailure = true)
                return@Runnable
            }
            pendingExoNetworkRecovery = null; exoNetworkRecoveryOwner = null; exoNetworkRecoveryError = null
            errorPanel.visibility = View.GONE
            // Media3 preserves this source's current position, tracks and play intent.
            // Do not setMediaItem, seek, replace the engine or force playWhenReady here.
            active.prepare()
        }
        pendingExoNetworkRecovery = retry
        showError("네트워크 연결을 다시 확인하고 있습니다…\n자동 재시도 ${exoNetworkRecoveryPolicy.attempts}/2 · ${delayMs / 1000}초 후")
        handler.postDelayed(retry, delayMs)
        return true
    }

    private fun cancelPendingExoNetworkRecovery(showFailure: Boolean = false) {
        val owner = exoNetworkRecoveryOwner
        val error = exoNetworkRecoveryError
        pendingExoNetworkRecovery?.let(handler::removeCallbacks)
        pendingExoNetworkRecovery = null; exoNetworkRecoveryOwner = null; exoNetworkRecoveryError = null
        if (showFailure && owner != null && player === owner && error != null && visible && !exiting &&
            !isDestroyed && !refreshing && !navigationLoading && !conversionLoading)
            showError(playbackFailureMessage(error.errorCode))
    }

    private fun fallbackFromExo(active: Player) {
        fallbackFromExoAtPosition(active, null)
    }

    private fun isExoEmbeddedSeekPending(active: Player): Boolean = active is ExoPlayer &&
        currentTextRequiresMpv(1) &&
        (pendingExoTextSeekTarget != null || gestures.isSeekGestureActive)

    private fun scheduleEmbeddedTextMpvAfterSeek(active: ExoPlayer, positionMs: Long, playIntent: Boolean? = null) {
        if (player !== active || !exoValidated || !currentTextRequiresMpv(1)) return
        val alreadyPosted = pendingExoTextSeekTarget != null
        pendingExoTextSeekTarget = positionMs.coerceAtLeast(0)
        pendingExoTextSeekIntent = playIntent
        if (alreadyPosted) return
        val generation = engineGeneration
        handler.post {
            if (player !== active || engineGeneration != generation) return@post
            val target = pendingExoTextSeekTarget
            val playing = pendingExoTextSeekIntent
            pendingExoTextSeekTarget = null
            pendingExoTextSeekIntent = null
            if (target != null && !gestures.isSeekGestureActive)
                fallbackFromExoAtPosition(active, target, playing)
        }
    }

    private fun fallbackFromExoAtPosition(active: Player, requestedPosition: Long?, playIntent: Boolean? = null,
        explainManualFallback: Boolean = true) {
        if (active !is ExoPlayer || player !== active || exiting || isDestroyed || refreshing) return
        capturePosition()
        if (requestedPosition != null) lastPosition = requestedPosition.coerceAtLeast(0)
        active.pause()
        showError("선택한 ExoPlayer에서 이 영상을 재생하지 못했습니다.\n재생 엔진은 변경하지 않았습니다. 설정에서 MPV를 직접 선택하거나 다시 시도해 주세요.")
    }

    private fun unsupportedExoAvType(tracks: androidx.media3.common.Tracks): Int? =
        fixedExoUnsupportedAvType(tracks.groups.flatMap { group ->
            (0 until group.length).map { index ->
                ExtractedTrack(group.type, group.getTrackFormat(index).sampleMimeType,
                    group.isTrackSupported(index, true), group.isTrackSelected(index))
            }
        }, playbackFirstFrameReported)

    private fun showExoAudioUnavailable(active: ExoPlayer) {
        if (engineChoiceDialog?.isShowing == true) {
            pendingAudioNotice = active
            return
        }
        val formats = active.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
            (0 until group.length).mapNotNull { group.getTrackFormat(it).sampleMimeType }
        }.distinct().filter { it.matches(Regex("audio/[a-zA-Z0-9.+_-]{1,48}")) }
        val codecs = formats.joinToString(", ") { it.removePrefix("audio/") }.ifEmpty { "형식 미상" }
        if (spec.sourceItem?.isSpoiler == false) Log.i("ShyniflexPlayback", "stage=exo_audio_unavailable formats=${formats.joinToString(",")}")
        val dialog = AlertDialog.Builder(this).setTitle("ExoPlayer 오디오 미지원")
            .setMessage("현재 출력 장치에서 이 영상의 오디오 트랙($codecs)을 재생할 수 없습니다.")
            .setPositiveButton("MPV로 재생") { _, _ ->
                if (player === active) applyPlaybackEnginePreference(PlaybackEnginePreference.MPV)
            }
            .setNegativeButton("무음으로 계속", null)
        if (!audioPassthroughEnabled()) dialog.setNeutralButton("패스스루 켜기") { _, _ ->
            if (player === active) applyAudioPassthrough(true)
        }
        exoAudioNoticeDialog = dialog.show()
    }

    private fun reportExoSubtitleUnavailable(message: String = "선택한 자막을 ExoPlayer에서 확인하지 못했습니다. 자막 메뉴에서 다시 선택해 주세요.") {
        val active = player as? ExoPlayer ?: return
        if (exoSubtitleUnavailable != message) toast(message)
        exoSubtitleUnavailable = message
        active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        subtitleOverlay.subtitleText = ""
    }

    private fun liveSubripGroup(tracks: androidx.media3.common.Tracks, identity: LiveSubripIdentity):
        Pair<androidx.media3.common.Tracks.Group, Int>? {
        val candidates = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
            (0 until group.length).filter { i ->
                group.getTrackFormat(i).let { exoSubtitleMimeMatches("srt", it.sampleMimeType, it.codecs) }
            }.map { group to it }
        }
        val index = identity.resolve(candidates.map { (group, i) -> group.getTrackFormat(i).id }) ?: return null
        return candidates[index]
    }

    /** A seek can return to MPV to recover a cue spanning Matroska clusters.
     * Restore the actual original stream even when the server has no subtitle row. */
    private fun restoreLiveSubrip(mpv: MpvPlayer, streamIndex: Int) {
        val revision = subtitleSelectionRevision
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                if (player !== mpv || !subtitlesEnabled || revision != subtitleSelectionRevision) {
                    mpv.removeListener(this)
                    return
                }
                val id = mpv.subtitleTrackIdForStreamIndex(streamIndex) ?: return
                val choices = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
                    (0 until group.length).filter { i -> group.isTrackSupported(i) && group.getTrackFormat(i).let {
                        it.id == id && exoSubtitleMimeMatches("srt", it.sampleMimeType, it.codecs)
                    } }.map { group to it }
                }
                val (group, index) = choices.singleOrNull() ?: return
                mpv.removeListener(this)
                pendingTextPreference = null
                mpv.trackSelectionParameters = mpv.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).build()
            }
        }
        mpv.addListener(listener)
        listener.onTracksChanged(mpv.currentTracks)
    }

    private fun recoverLiveSubrip(identity: LiveSubripIdentity) {
        liveSubripIdentity = null
        carriedSubripCue = null
        val id = embeddedServerSubtitleId
        val track = spec.subtitles.singleOrNull { it.id == id }
        if (track != null && subtitlesEnabled && localSubtitleActiveId == null &&
            nativeSubripMatchesServerChoice(identity, id, spec.subtitles)) {
            loadExternalSubtitle(track)
        } else reportExoSubtitleUnavailable()
    }

    private fun bindLiveSubrip(exo: ExoPlayer, tracks: androidx.media3.common.Tracks) {
        val identity = liveSubripIdentity ?: return
        val target = liveSubripGroup(tracks, identity)
        if (target == null && exo.playbackState != Player.STATE_READY) return
        if (target == null || !target.first.isTrackSupported(target.second)) {
            if (spec.sourceItem?.isSpoiler == false) Log.i("ShyniflexPlayback", "stage=manual_subtitle reason=exo_track_unavailable")
            recoverLiveSubrip(identity)
            return
        }
        val (group, index) = target
        if (!group.isTrackSelected(index)) {
            val override = TrackSelectionOverride(group.mediaTrackGroup, listOf(index))
            if (exo.trackSelectionParameters.overrides[group.mediaTrackGroup] != override) {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .addOverride(override).build()
                handler.postDelayed({
                    if (player !== exo || liveSubripIdentity !== identity) return@postDelayed
                    val current = liveSubripGroup(exo.currentTracks, identity)
                    if (current == null || !current.first.isTrackSupported(current.second) ||
                        !current.first.isTrackSelected(current.second)) {
                        recoverLiveSubrip(identity)
                    }
                }, 8_000)
            }
        }
    }

    private fun acceptPreparedPlayer(created: Player) {
        if (player !== created || exiting || isDestroyed) return
        prepared = true
        completed = false
        if (created is ExoPlayer) {
            applyExoPictureAspectRatio(created)
            watchExoPictureFirstFrame(created)
        }
        applyAutomaticSubtitleDefault(created)
        resolvePendingEmbeddedSubtitle()
        restorePendingTextPreference()
        resolveInitialExoSubtitle(created)
        if (created.duration != C.TIME_UNSET && created.duration > 0) preserveFullDuration(created.duration)
        if (playbackFirstFrameReported && !subtitleListFailed) loadDeferredSubtitles(created)
        resolveSubtitleOrigin(created)
        refreshPlaybackMetadata(created)
        if (getSharedPreferences("gsy_settings", MODE_PRIVATE).getBoolean("language_study_auto_open", false)) {
            val content = studyContentKey
            handler.post {
                if (player === created && visible && prepared && !exiting && !isDestroyed &&
                    content != null && content == studyContentKey && studyAutoOpenedContent != content) {
                    studyAutoOpenedContent = content
                    showLanguageStudy()
                }
            }
        }
    }

    private fun buildMediaItem(): MediaItem {
        val uri = if (enginePreferenceForContent == PlaybackEnginePreference.EXO &&
            spec.isServerConversion && !spec.isHlsConversion)
            ServerConversionTimeline(lastDuration).reopen(spec.url, lastPosition).url else spec.url
        return MediaItem.Builder().setMediaId("${spec.partId}").setUri(uri)
            .apply { if (spec.isHlsConversion) setMimeType(MimeTypes.APPLICATION_M3U8) }.build()
    }

    private fun refreshTicketAndRestart() {
        if (refreshing || navigationLoading || exiting) return
        capturePosition()
        captureTrackPreferencesForReplacement()
        suspendedAudioStreamIndex = if (spec.isServerConversion) spec.selectedAudioStreamIndex else
            player?.selectedAudioStreamIndex() ?: spec.selectedAudioStreamIndex
        resumeWhenVisible = true
        needsForegroundReconnect = true
        reconnectPlaybackAfterSuspension()
    }

    private fun reconnectPlaybackAfterSuspension() {
        if (!needsForegroundReconnect || foregroundReconnectJob != null || !visible || !activityStarted ||
            refreshing || navigationLoading || exiting || isDestroyed || closeLockedSpoilerPlayback()) return
        if (playbackAuthentication.captureProgress() == null) return
        val previous = specWithCurrentSourceAudioCodec()
        rememberHlsTransport(previous)
        val account = client.token
        if (SessionStore(this).load(client.server)?.token != account) {
            playbackAuthentication.beginRotation()
            progressDeliveryJob?.cancel()
            releasePlayer(); prepared = false; needsForegroundReconnect = false
            showError("서버에 다시 로그인한 뒤 현재 영상을 열어 주세요.")
            return
        }
        val position = lastPosition.coerceAtLeast(0)
        val playing = resumeWhenVisible
        val audio = suspendedAudioStreamIndex ?: previous.selectedAudioStreamIndex
        settleWatchTime(false)
        enqueueProgress("paused", position)
        val authentication = playbackAuthentication.beginRotation()
        foregroundReconnectAuthentication = authentication
        progressDeliveryJob?.cancel()
        val revision = ++foregroundReconnectRevision
        fun stillCurrent() = revision == foregroundReconnectRevision && visible && activityStarted &&
            !exiting && !isDestroyed && client.token == account &&
            SessionStore(this).load(client.server)?.token == account &&
            playbackAuthentication.isCurrent(authentication) && samePlaybackPresenceSource(previous, spec) &&
            (previous.sourceItem?.isSpoiler != true || client.spoilerUnlocked)
        presenceLifecycle.close(endSession = false)
        releasePlayer()
        prepared = false
        refreshing = true
        showError("현재 위치에서 영상 연결을 다시 준비하고 있습니다…")
        errorPanel.getChildAt(1).isEnabled = false
        foregroundReconnectJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val refreshed = reconnectSuspendedPlayback(::stillCurrent) {
                    if (previous.url.startsWith("http://", true) || previous.url.startsWith("https://", true))
                        client.resumePlayback(previous, position, audio)
                    else previous.copy(resumeMs = position)
                }.also(::rememberHlsTransport)
                if (!stillCurrent()) return@launch
                check(refreshed.partId == previous.partId && refreshed.itemId == previous.itemId &&
                    refreshed.libraryId == previous.libraryId && refreshed.viewItemId == previous.viewItemId)
                spec = refreshed.copy(resumeMs = position, requestedPartId = previous.requestedPartId)
                if (refreshed.sessionId != previous.sessionId) watchedMs = 0
                lastPosition = position
                lastDuration = maxOf(lastDuration, refreshed.durationMs)
                needsForegroundReconnect = false
                suspendPlaybackCandidate = null
                if (!playbackAuthentication.completeRotation(authentication)) return@launch
                foregroundReconnectAuthentication = null
                foregroundReconnectJob = null
                refreshing = false
                pendingSeek = null
                updatePlaybackButtons()
                preparePlayback(playing)
                handler.removeCallbacks(ticker); handler.post(ticker)
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Backgrounding interrupts only this attempt. The next foreground
                // still owns the same position and may establish a new connection.
                if (revision == foregroundReconnectRevision && visible && !exiting && !isDestroyed &&
                    samePlaybackPresenceSource(previous, spec)) {
                    needsForegroundReconnect = false
                    showError("재생 권한이 변경되었습니다. 라이브러리에서 영상을 다시 열어 주세요.")
                }
            } catch (_: Exception) {
                if (stillCurrent()) {
                    needsForegroundReconnect = false
                    showError("현재 위치에서 영상을 다시 연결하지 못했습니다. 서버 연결을 확인한 뒤 다시 시도해 주세요.")
                }
            } finally {
                playbackAuthentication.completeRotation(authentication)
                if (revision == foregroundReconnectRevision) {
                    foregroundReconnectAuthentication = null
                    foregroundReconnectJob = null
                    refreshing = false
                    errorPanel.getChildAt(1).isEnabled = true
                }
                retireUnusedHlsTransports()
            }
        }
        foregroundReconnectJob?.start()
    }

    private fun cancelForegroundReconnect() {
        if (foregroundReconnectJob == null) return
        foregroundReconnectRevision++
        foregroundReconnectJob?.cancel(); foregroundReconnectJob = null
        foregroundReconnectAuthentication?.let(playbackAuthentication::completeRotation)
        foregroundReconnectAuthentication = null
        refreshing = false
        if (::errorPanel.isInitialized) errorPanel.getChildAt(1).isEnabled = true
    }

    private fun refreshTicketAndRestart(autoStart: Boolean, positionOverrideMs: Long? = null) {
        if (refreshing || navigationLoading || exiting || closeLockedSpoilerPlayback()) return
        if (positionOverrideMs == null) capturePosition()
        val restartPosition = positionOverrideMs?.coerceAtLeast(0) ?: lastPosition
        lastPosition = restartPosition
        captureTrackPreferencesForReplacement(); settleWatchTime(false)
        enqueueProgress("paused", restartPosition)
        val previous = specWithCurrentSourceAudioCodec()
        val audioIndex = if (previous.isServerConversion) previous.selectedAudioStreamIndex else
            player?.selectedAudioStreamIndex() ?: previous.selectedAudioStreamIndex
        releasePlayer(); refreshing = true
        showError("서버에서 재생 정보를 새로 받고 있습니다…")
        scope.launch {
            try {
                val refreshed = client.renewPlayback(previous, restartPosition, audioIndex).also(::rememberHlsTransport)
                if (exiting || isDestroyed) return@launch
                spec = refreshed.copy(resumeMs = restartPosition, requestedPartId = spec.requestedPartId); watchedMs = 0
                updatePlaybackButtons()
                refreshing = false; pendingSeek = null
                preparePlayback(autoStart)
            } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (_: Exception) {
                refreshing = false
                if (!exiting && !isDestroyed) showError("재생 정보를 다시 받지 못했습니다. 서버 연결을 확인해 주세요.")
            } finally { retireUnusedHlsTransports() }
        }
    }

    private data class TrackChoice(val label: String, val selected: Boolean, val changesSelection: Boolean = true, val apply: () -> Unit)

    private fun applyControlHighlight(view: View) {
        view.background = getDrawable(R.drawable.tv_player_button)
        view.backgroundTintList = null
        view.elevation = 0f
        view.stateListAnimator = null
        (view as? TextView)?.setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
    }

    private fun segmentActionButton() = Button(this).apply {
        applyControlHighlight(this)
        background = getDrawable(R.drawable.player_credit_action)
        backgroundTintList = null
        visibility = View.GONE
        textSize = 14f
        setTextColor(Color.WHITE)
        setSingleLine(false)
        ellipsize = null
        includeFontPadding = true
        if (android.os.Build.VERSION.SDK_INT >= 28) setFallbackLineSpacing(true)
        minHeight = dp(48)
        setPaddingRelative(dp(16), dp(6), dp(16), dp(6))
    }

    private fun applyMenuHighlight(view: View) {
        val colors = playerMenuColors()
        fun focused() = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(colors.surfaceVariant.toArgb())
            setStroke(dp(1), colors.primary.toArgb())
        }
        view.background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), ColorDrawable(Color.TRANSPARENT))
            addState(intArrayOf(android.R.attr.state_pressed), focused())
            addState(intArrayOf(android.R.attr.state_focused), focused())
            addState(intArrayOf(android.R.attr.state_selected), focused())
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        view.backgroundTintList = null
        view.elevation = 0f
        view.stateListAnimator = null
    }

    private fun playerMenuColors() = CinemaAppearancePreferences(this).read().let { appearance ->
        cinemaColorScheme(androidx.compose.ui.graphics.Color(appearance.backgroundArgb), appearance.style)
    }

    private fun updateSpatialLoad(active: Player, force: Boolean = false) {
        val playing = visible && playbackFirstFrameReported && active.isPlaying && !refreshing &&
            !navigationLoading && !conversionLoading && !gestures.isSeekGestureActive &&
            !isExoEmbeddedSeekPending(active)
        if (!playing) {
            spatialLoad?.interrupt()
            if (!force) return
        }
        val now = SystemClock.elapsedRealtime()
        val previous = spatialLoad?.mode ?: SpatialLoadMode.FULL
        if (pictureSettings.hasSpatialEffects) {
            val policy = spatialLoad ?: SpatialLoadPolicy.forDevice(this).also { spatialLoad = it }
            if (!force && !policy.due(now)) return
            val speed = active.playbackParameters.speed
            when (active) {
                is MpvPlayer -> {
                    val video = active.spatialVideo()
                    policy.observe(now, video?.width ?: 0, video?.height ?: 0, video?.fps, speed,
                        if (playing && video != null) active.spatialDroppedFrames() else null)
                }
                is ExoPlayer -> {
                    val video = active.videoFormat?.takeIf {
                        exoPictureOwner === active && exoNoiseEffect != null && exoPictureUnsupportedReason(it) == null
                    }
                    val drops = if (playing && video != null)
                        active.videoDecoderCounters?.apply { ensureUpdated() }?.droppedBufferCount?.toLong() else null
                    policy.observe(now, video?.width ?: 0, video?.height ?: 0, video?.frameRate?.toDouble(), speed, drops)
                }
                else -> return
            }
        } else {
            spatialLoad = null
        }
        val mode = spatialLoad?.mode ?: SpatialLoadMode.FULL
        if (force || mode != previous) {
            if (active is MpvPlayer) active.setSpatialLoadMode(mode)
            if (active is ExoPlayer && exoPictureOwner === active) exoNoiseEffect?.setSpatialLoadMode(mode)
            pictureDialog?.refreshSupportNote()
        }
    }

    /** Sparse numeric-only local logs. Private playback is never sampled into logcat. */
    private fun samplePlaybackDiagnostics(active: Player) {
        val now = SystemClock.elapsedRealtime()
        if (spec.sourceItem?.isSpoiler != false || now - lastDiagnosticAt < 5_000 ||
            (now - diagnosticStartedAt > 120_000 && active.playbackState != Player.STATE_BUFFERING)) return
        lastDiagnosticAt = now
        val exoCounters = (active as? ExoPlayer)?.videoDecoderCounters?.apply { ensureUpdated() }
        Log.i("ShyniflexPlayback", playbackDiagnosticLog(if (active is MpvPlayer) "mpv" else "exo",
            active.playbackState, playbackFirstFrameReported, active.isPlaying,
            (active as? MpvPlayer)?.streamDiagnostics(), active.totalBufferedDuration,
            exoRenderedFrames = exoCounters?.renderedOutputBufferCount?.toLong(),
            exoDroppedFrames = exoCounters?.droppedBufferCount?.toLong()))
    }

    private fun showPlaybackDiagnostics() {
        diagnosticDialog?.dismiss()
        val dialog = AlertDialog.Builder(this).setTitle("재생 상태")
            .setMessage("확인 중…").setPositiveButton("닫기", null).create()
        diagnosticDialog = dialog
        val refresh = object : Runnable {
            override fun run() {
                if (!dialog.isShowing || !visible || exiting || isDestroyed) return
                val active = player ?: return
                val native = (active as? MpvPlayer)?.streamDiagnostics()
                val exoCounters = (active as? ExoPlayer)?.videoDecoderCounters?.apply { ensureUpdated() }
                val cache = native?.cacheSeconds ?: (active.totalBufferedDuration.coerceAtLeast(0) / 1000.0)
                fun dimensions(width: Int, height: Int): String? =
                    if (width > 0 && height > 0) "$width × $height" else null
                // Read the stream the engine is playing, never the server's source-file metadata.
                // Effects can suppress Exo's VideoSize; MPV's VideoSize is its display size.
                val streamSize = (active as? ExoPlayer)?.videoFormat
                    ?.let { dimensions(it.width, it.height) }
                    ?: active.currentTracks.groups.asSequence()
                        .filter { it.type == C.TRACK_TYPE_VIDEO }
                        .flatMap { group ->
                            (0 until group.length).asSequence()
                                .filter { group.isTrackSelected(it) }
                                .map { group.getTrackFormat(it) }
                        }
                        .mapNotNull { dimensions(it.width, it.height) }
                        .distinct().singleOrNull()
                val displaySize = active.videoSize.let { dimensions(it.width, it.height) }
                val requestedConversion = spec.conversionHeight?.takeIf { it > 0 }?.let { "${it}p" }
                    ?: if (spec.isServerConversion) "확인 중" else "원본"
                val state = when (active.playbackState) {
                    Player.STATE_BUFFERING -> "불러오는 중"
                    Player.STATE_ENDED -> "재생 완료"
                    Player.STATE_READY -> if (active.isPlaying) "재생 중" else "일시정지"
                    else -> "준비 중"
                }
                dialog.setMessage(buildString {
                    appendLine("${playbackModeLabel(spec)} · ${if (active is MpvPlayer) "MPV" else "ExoPlayer"}")
                    appendLine(state)
                    appendLine("요청 변환: $requestedConversion")
                    appendLine("영상 해상도: ${streamSize ?: "확인 중"} (재생 트랙)")
                    appendLine("엔진 표시 크기: ${displaySize ?: "확인 중"}")
                    appendLine("미리 받은 영상: ${diagnosticNumber(cache)}초")
                    if (exoCounters != null) appendLine("누적 영상 프레임: 출력 ${exoCounters.renderedOutputBufferCount} · 손실 ${exoCounters.droppedBufferCount}")
                    if (native != null) {
                        appendLine("디코딩: ${diagnosticDecoder(native.hardwareDecoder)}")
                        appendLine("수신 속도: ${diagnosticNumber(native.inputBytesPerSecond?.times(8)?.div(1_000_000))} Mbps")
                        appendLine("영상 비트레이트: ${diagnosticNumber(native.videoBitsPerSecond?.div(1_000_000))} Mbps")
                        appendLine("버퍼 회복 목표: ${native.rebufferTargetSeconds}초")
                        appendLine("\n속도는 최근 패킷의 추정값입니다. 미리 받기가 끝나면 수신 속도가 낮아질 수 있습니다.")
                    }
                }.trim())
                handler.postDelayed(this, 1_000)
            }
        }
        dialog.setOnDismissListener {
            handler.removeCallbacks(refresh)
            if (diagnosticDialog === dialog) diagnosticDialog = null
        }
        dialog.show()
        refresh.run()
    }

    private fun showSettings() {
        val colors = playerMenuColors()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(colors.surface.toArgb())
            descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        panel.addView(TextView(this).apply {
            text = "재생 설정"; textSize = 16f; setTextColor(colors.onSurface.toArgb())
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }, LinearLayout.LayoutParams(-1, -2))
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val focusRows = mutableListOf<View>()
        var selectedTab = 0
        panel.addView(tabs, LinearLayout.LayoutParams(-1, dp(48)))
        tabs.visibility = View.GONE
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = (resources.displayMetrics.heightPixels - dp(210)).coerceAtLeast(dp(100))
                val offered = View.MeasureSpec.getSize(heightMeasureSpec)
                val height = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) limit
                    else minOf(offered, limit)
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
            }
        }
        scroll.addView(rows, FrameLayout.LayoutParams(-1, -2))
        panel.addView(scroll, LinearLayout.LayoutParams(-1, -2))
        val dialog = AlertDialog.Builder(this).setView(panel).create()
        val close = Button(this).apply {
            id = View.generateViewId()
            text = "닫기"; textSize = 14f; setTextColor(colors.onSurface.toArgb()); applyMenuHighlight(this)
            setOnClickListener { dialog.dismiss() }
        }
        panel.addView(close, LinearLayout.LayoutParams(-1, dp(48)))

        fun addRow(label: String, value: String = "", action: () -> Unit) {
            val row = LinearLayout(this).apply {
                id = View.generateViewId()
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), 0, dp(8), 0)
                isClickable = true; isFocusable = true
                applyMenuHighlight(this)
                descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                contentDescription = listOf(label, value).filter { it.isNotBlank() }.joinToString(", ")
                setOnClickListener { dialog.dismiss(); action() }
            }
            row.addView(TextView(this).apply {
                text = label; textSize = 14f; setTextColor(colors.onSurface.toArgb())
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(TextView(this).apply {
                text = value; textSize = 12f; setTextColor(colors.primary.toArgb())
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(TextView(this).apply {
                text = "›"; textSize = 18f; setTextColor(colors.onSurfaceVariant.toArgb()); gravity = Gravity.END
            }, LinearLayout.LayoutParams(dp(18), -2))
            rows.addView(row, LinearLayout.LayoutParams(-1, dp(48)))
            focusRows.add(row)
            rows.addView(View(this).apply { setBackgroundColor(colors.outlineVariant.toArgb()) },
                LinearLayout.LayoutParams(-1, dp(1)))
        }

        val titles = arrayOf("재생", "영상", "음성", "자막")
        val buttons = titles.map { title ->
            Button(this).apply {
                id = View.generateViewId()
                text = title; textSize = 13f; isAllCaps = false
                setPadding(0, 0, 0, 0)
            }.also { tabs.addView(it, LinearLayout.LayoutParams(0, -1, 1f)) }
        }
        fun selectTab(index: Int) {
            selectedTab = index
            buttons.forEachIndexed { selected, button ->
                button.isSelected = selected == index
                button.setTextColor(if (selected == index) colors.primary.toArgb() else colors.onSurface.toArgb())
                applyMenuHighlight(button)
            }
            rows.removeAllViews()
            focusRows.clear()
            when (index) {
                -1 -> {
                    addRow("영상 보정", pictureSettingsLabel()) { showPictureSettings() }
                    addRow("색감 균일화", colorSettingsLabel()) { showColorConsistency() }
                    addRow("어학 학습", if (studyRepeat.range != null) "반복 중" else "문장 · 구간 반복 · 동시 자막") { showLanguageStudy() }
                    addRow("배속", speedLabel()) { showSpeed() }
                    addRow("재생 엔진", playbackEngineSettingLabel()) { showPlaybackEnginePreference() }
                    pip?.takeIf { it.available }?.let { window ->
                        addRow("홈에서 작은 창 재생", if (window.automatic) "켜짐" else "꺼짐") {
                            window.toggleAutomatic()
                            toast(if (window.automatic) "홈에서 작은 창 재생 켜짐" else "홈에서 작은 창 재생 꺼짐")
                        }
                    }
                    addRow("앱 버전", BuildConfig.VERSION_NAME) { toast("앱 버전 ${BuildConfig.VERSION_NAME}") }
                    addRow("재생 상태", playbackModeLabel(spec)) { showPlaybackDiagnostics() }
                    addRow("화면 크기", resizeLabel()) {
                        AlertDialog.Builder(this).setTitle("화면 크기")
                            .setSingleChoiceItems(resizeChoices.map { it.label }.toTypedArray(), resizeChoiceIndex()) { choice, position ->
                                resizeMode = resizeChoices[position].mode
                                resizeScale = resizeChoices[position].scale
                                applyResizeMode()
                                saveResizeMode()
                                choice.dismiss()
                                showResizeNotice()
                            }.setNegativeButton("닫기", null).show()
                    }
                    addRow("변환 (데이터 절약)", conversionLabel()) { showConversion() }
                    addRow("오디오 트랙", selectedTrackLabel(C.TRACK_TYPE_AUDIO)) { showTracks(C.TRACK_TYPE_AUDIO) }
                    addRow("오디오 패스스루", audioPassthroughLabel()) { showAudioPassthrough() }
                    addRow("자막 선택", if (!subtitlesEnabled) "끔" else selectedTrackLabel(C.TRACK_TYPE_TEXT)) { showTracks(C.TRACK_TYPE_TEXT) }
                    addRow("자막 글꼴", PlexSubtitleFonts.options(this).firstOrNull { it.key == subtitleFont }?.label.orEmpty()) { showSubtitleFont() }
                    addRow("자막 위치") { showSubtitlePosition() }
                    addRow("자막 정렬") { showSubtitleAlignment() }
                    addRow("자막 모양") { showSubtitleAppearance() }
                    if (canAdjustSubtitleOffset()) addRow("자막 싱크", String.format(Locale.KOREAN, "%+.1f초", subtitleOffsetMs / 1000.0)) { showSubtitleOffset() }
                    addRow("싱크 다시 맞추기") { resynchronize() }
                }
                0 -> {
                    addRow("어학 학습", if (studyRepeat.range != null) "반복 중" else "문장 · 구간 반복 · 동시 자막") { showLanguageStudy() }
                    addRow("배속", speedLabel()) { showSpeed() }
                    addRow("재생 엔진", playbackEngineSettingLabel()) { showPlaybackEnginePreference() }
                    addRow("앱 버전", BuildConfig.VERSION_NAME) { toast("앱 버전 ${BuildConfig.VERSION_NAME}") }
                }
                1 -> {
                    addRow("영상 보정", pictureSettingsLabel()) { showPictureSettings() }
                    addRow("색감 균일화", colorSettingsLabel()) { showColorConsistency() }
                    addRow("변환 (데이터 절약)", conversionLabel()) { showConversion() }
                    addRow("화면 크기", resizeLabel()) {
                        cycleResizeMode(); selectTab(1)
                    }
                }
                2 -> {
                    addRow("오디오 트랙", selectedTrackLabel(C.TRACK_TYPE_AUDIO)) { showTracks(C.TRACK_TYPE_AUDIO) }
                    addRow("오디오 패스스루", audioPassthroughLabel()) { showAudioPassthrough() }
                    addRow("싱크 다시 맞추기") { resynchronize() }
                }
                3 -> {
                    val subtitleLabel = if (!subtitlesEnabled) "끔" else
                        spec.subtitles.firstOrNull { it.id == (embeddedServerSubtitleId ?: externalSubtitleId) }?.label
                            ?: selectedTrackLabel(C.TRACK_TYPE_TEXT)
                    addRow("자막 선택", subtitleLabel) { showTracks(C.TRACK_TYPE_TEXT) }
                    addRow("자막 글꼴", PlexSubtitleFonts.options(this).firstOrNull { it.key == subtitleFont }?.label.orEmpty()) { showSubtitleFont() }
                    addRow("자막 위치", if (television) "방향별 위치 조절" else "길게 눌러 이동") { showSubtitlePosition() }
                    addRow("자막 정렬") { showSubtitleAlignment() }
                    addRow("자막 모양") { showSubtitleAppearance() }
                    if (canAdjustSubtitleOffset()) addRow("자막 싱크", String.format(Locale.KOREAN, "%+.1f초", subtitleOffsetMs / 1000.0)) { showSubtitleOffset() }
                }
            }
            if (television) {
                buttons.forEachIndexed { position, button ->
                    button.nextFocusLeftId = buttons[(position - 1).coerceAtLeast(0)].id
                    button.nextFocusRightId = buttons[(position + 1).coerceAtMost(buttons.lastIndex)].id
                    button.nextFocusUpId = button.id
                    button.nextFocusDownId = focusRows.firstOrNull()?.id ?: close.id
                }
                focusRows.forEachIndexed { position, row ->
                    row.nextFocusUpId = if (position == 0) (if (selectedTab < 0) row.id else buttons[selectedTab].id) else focusRows[position - 1].id
                    row.nextFocusDownId = focusRows.getOrNull(position + 1)?.id ?: close.id
                    row.nextFocusLeftId = row.id
                    row.nextFocusRightId = row.id
                }
                close.nextFocusUpId = focusRows.lastOrNull()?.id ?: buttons.first().id
                close.nextFocusDownId = close.id
                close.background = getDrawable(R.drawable.tv_control_background)
                close.backgroundTintList = null
            }
        }
        buttons.forEachIndexed { index, button ->
            button.setOnClickListener { selectTab(index) }
            if (television) button.setOnFocusChangeListener { _, focused -> if (focused) selectTab(index) }
        }
        selectTab(-1)
        dialog.show()
        if (television) focusRows.firstOrNull()?.requestFocus()
        dialog.window?.apply {
            setGravity(if (television) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM)
            setLayout(minOf(dp(360), resources.displayMetrics.widthPixels - dp(24)), WindowManager.LayoutParams.WRAP_CONTENT)
            setBackgroundDrawableResource(android.R.color.transparent)
        }
    }

    private fun audioOutputChangeBlocked(): Boolean =
        exiting || isFinishing || isDestroyed || refreshing || navigationLoading || conversionLoading ||
            spoilerPreparing || spoilerRotationJob?.isActive == true || hlsSeekJob?.isActive == true

    private fun audioPassthroughEnabled(): Boolean =
        getSharedPreferences("gsy_settings", MODE_PRIVATE).getBoolean(AUDIO_PASSTHROUGH_SETTING, false)

    private fun audioPassthroughLabel(): String =
        if (audioPassthroughEnabled()) "켜짐 · 지원 장치만" else "끔"

    private fun showAudioPassthrough() {
        val dialog = AlertDialog.Builder(this).setTitle("오디오 패스스루")
            .setSingleChoiceItems(arrayOf("끔 · 기기에서 음성 처리", "켜기 · 지원 장치로 전달"),
                if (audioPassthroughEnabled()) 1 else 0) { choice, index ->
                choice.dismiss()
                applyAudioPassthrough(index == 1)
            }.setNeutralButton("안내") { _, _ ->
                AlertDialog.Builder(this).setTitle("오디오 패스스루 안내")
                    .setMessage("HDMI로 연결한 TV·사운드바·리시버가 지원하는 음성 형식을 그대로 전달합니다. 지원하지 않는 형식이나 휴대폰 스피커는 일반 재생합니다.\n\n배속을 바꾸면 일반 음성 처리로 재생합니다. 패스스루 중 음량은 연결한 장치에서 조절해 주세요.\n\n서버가 이미 AAC 등으로 변환한 음성을 원래 Dolby·DTS 형식으로 되돌리지는 않습니다.")
                    .setPositiveButton("확인", null).show()
            }.setNegativeButton("닫기", null).show()
        dialog.window?.decorView?.tag = "audio-passthrough-choice"
        dialog.listView.selector = getDrawable(R.drawable.tv_control_background)
        if (television) dialog.window?.setLayout(dp(400), WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private fun applyAudioPassthrough(enabled: Boolean) {
        if (audioPassthroughEnabled() == enabled) return
        if (exiting || isDestroyed || refreshing || navigationLoading || conversionLoading ||
            hlsSeekJob?.isActive == true || spoilerPreparing || spoilerRotationJob?.isActive == true) {
            toast("재생 준비가 끝난 뒤 다시 선택해 주세요.")
            return
        }
        getSharedPreferences("gsy_settings", MODE_PRIVATE).edit()
            .putBoolean(AUDIO_PASSTHROUGH_SETTING, enabled).apply()
        exoAudioPassthroughBypassContent = null
        when (val active = player) {
            is MpvPlayer -> active.setAudioPassthroughEnabled(enabled)
            is ExoPlayer -> restartPlaybackAtCurrentPosition()
        }
        toast(if (enabled) "지원되는 출력 장치에서 패스스루를 사용합니다." else "기기에서 음성을 처리합니다.")
    }

    private fun playbackEnginePreference(): PlaybackEnginePreference {
        val settings = getSharedPreferences("gsy_settings", MODE_PRIVATE)
        val saved = settings.getString("playback_engine", null)
        val selected = PlaybackEnginePreference.fromKey(saved)
        if (saved != selected.key) settings.edit().putString("playback_engine", selected.key).apply()
        return selected
    }

    private fun playbackEngineSettingLabel(): String {
        val active = when (player) {
            is MpvPlayer -> "MPV"
            is ExoPlayer -> "ExoPlayer"
            else -> "확인 중"
        }
        return "${playbackEnginePreference().label} · 현재 $active"
    }

    private fun engineChoiceBlocked(): Boolean =
        !visible || isFinishing || isDestroyed || exiting || endingAfterCompletion || !::spec.isInitialized ||
            !::client.isInitialized || !::gestures.isInitialized || gestures.locked || refreshing ||
            navigationLoading || conversionLoading || spoilerPreparing || spoilerRotationJob?.isActive == true ||
            continuousLoadingOverlay?.isShown == true || closeLockedSpoilerPlayback()

    private fun showPlaybackEnginePreference() {
        if (engineChoiceBlocked() || engineChoiceDialog?.isShowing == true) return
        val choices = PlaybackEnginePreference.entries
        val selected = choices.indexOf(playbackEnginePreference())
        val labels = choices.map { it.label }
        val dialog = AlertDialog.Builder(this).setTitle("재생 엔진 · 다음 영상에도 유지")
            .setSingleChoiceItems(labels.toTypedArray(), selected) { choice, index ->
                val next = choices.getOrNull(index) ?: return@setSingleChoiceItems
                choice.dismiss()
                applyPlaybackEnginePreference(next)
            }.setNegativeButton("취소", null).show()
        engineChoiceDialog = dialog
        dialog.setOnDismissListener {
            if (engineChoiceDialog === dialog) {
                engineChoiceDialog = null
                val waiting = pendingAudioNotice
                pendingAudioNotice = null
                if (waiting != null && player === waiting && !engineChoiceBlocked()) showExoAudioUnavailable(waiting)
            }
        }
        dialog.window?.decorView?.tag = "playback-engine-choice"
        if (television) dialog.window?.setLayout(dp(360), WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private fun applyPlaybackEnginePreference(next: PlaybackEnginePreference) {
        if (engineChoiceBlocked()) return
        getSharedPreferences("gsy_settings", MODE_PRIVATE).edit().putString("playback_engine", next.key).apply()
        enginePreferenceForContent = next
        forceMpvSession = null
        val active = player
        val retry = !prepared || !playbackFirstFrameReported || errorPanel.visibility == View.VISIBLE || active?.playerError != null
        val sameEngine = !retry && playbackEngineSettled(mpvProbePending, active is ExoPlayer && !exoValidated) &&
            ((next == PlaybackEnginePreference.MPV && active is MpvPlayer) ||
                (next == PlaybackEnginePreference.EXO && active is ExoPlayer))
        if (sameEngine) {
            applyPictureToPlayer()
            toast("선택한 재생 엔진이 적용되어 있습니다.")
            return
        }
        // A native subtitle chosen directly in MPV may already be the same
        // server track shown in the subtitle menu. Preserve its exact identity
        // so the existing verified text-overlay handoff can be attempted.
        if (next == PlaybackEnginePreference.EXO && active is MpvPlayer &&
            subtitlesEnabled && !spec.isServerConversion && embeddedServerSubtitleId == null &&
            externalSubtitleId == null && localSubtitleActiveId == null &&
            pendingTextPreference == null && pendingEmbeddedSubtitle == null &&
            deferredSubtitlePreference == null && !awaitingEmbeddedSubtitle) {
            val selected = manualSelectedServerSubtitle(spec.subtitles, client.server,
                active::selectedManualEmbeddedMatches)
            if (selected != null) {
                embeddedServerSubtitleId = selected.id
            }
        }
        toast("현재 위치에서 ${next.label} 재생 엔진을 적용합니다.")
        val liveSubrip = if (next == PlaybackEnginePreference.EXO && active is MpvPlayer &&
            playerTransportSpec?.let { it.url == spec.url && samePlaybackPresenceSource(it, spec) } == true &&
            !spec.isServerConversion &&
            subtitlesEnabled && externalSubtitleId == null && localSubtitleActiveId == null &&
            pendingEmbeddedSubtitle == null && pendingTextPreference == null && !awaitingEmbeddedSubtitle)
            active.liveSubripHandoff { reason ->
                if (spec.sourceItem?.isSpoiler == false) Log.i("ShyniflexPlayback", "stage=manual_subtitle reason=$reason")
            }?.forEngineSwitch(playbackFirstFrameReported, embeddedServerSubtitleId, spec.subtitles)
        else null
        if (!spec.isServerConversion && playerTransportSpec?.let { !it.isServerConversion && it.url == spec.url && samePlaybackPresenceSource(it, spec) } == true &&
            (next == PlaybackEnginePreference.EXO && active is MpvPlayer || next == PlaybackEnginePreference.MPV && active is ExoPlayer)) {
            val sourceKey = subtitlePlaybackContentKey(spec)
            // A renderer can select a default when it cannot decode the user's original track.
            // Keep that choice for the return trip until the user picks a different audio track.
            if (engineAudioTrackNumber?.first != sourceKey) {
                val id = selectedTrackFormat(active, C.TRACK_TYPE_AUDIO)?.id
                val number = if (active is MpvPlayer) active.matroskaAudioTrackNumber(id) else id?.toIntOrNull()
                engineAudioTrackNumber = number?.takeIf { it > 0 }?.let { sourceKey to it }
            }
        }
        restartPlaybackAtCurrentPosition(liveSubrip, playIntent = if (retry) resumeWhenVisible else null)
    }

    private fun selectedTrackLabel(type: Int): String {
        if (type == C.TRACK_TYPE_TEXT) {
            if (!subtitlesEnabled) return "끔"
            if (exoSubtitleUnavailable != null) return "확인 필요 · 자막 선택"
            localSubtitleRecord?.takeIf { it.id == localSubtitleActiveId }?.let { return it.label }
            spec.subtitles.firstOrNull { it.id == (embeddedServerSubtitleId ?: externalSubtitleId) }
                ?.let { return it.label }
        }
        val format = player?.currentTracks?.groups?.firstNotNullOfOrNull { group ->
            if (group.type != type) null else (0 until group.length)
                .firstOrNull { group.isTrackSelected(it) }?.let(group::getTrackFormat)
        } ?: return "자동"
        return format.label?.takeIf { it.isNotBlank() } ?: when (
            format.language?.lowercase(Locale.ROOT)?.substringBefore('-')) {
            "ko", "kor" -> "한국어"; "en", "eng" -> "영어"; "ja", "jpn" -> "일본어"
            null, "und" -> "자동"; else -> format.language.orEmpty()
        }
    }

    /** A ticket/engine change belongs to the same viewing; a different file gets its own default. */
    private fun subtitlePlaybackContentKey(source: PlaybackSpec): String =
        if (source.partId > 0) "${source.libraryId}:${source.partId}"
        else "${source.libraryId}:${source.itemId}:${source.viewItemId}:${source.url}"

    private fun ensureSubtitleDefaults() {
        val next = subtitlePlaybackContentKey(spec)
        if (subtitlePolicyContentKey == next) return
        subtitlePolicyContentKey = next
        subtitleOriginAttemptedKey = null
        subtitleDefaultAudioLanguage = null; subtitleAudioDefaultOff = false
        subtitleAutomaticRestoreRevision = null
        subtitlesEnabled = seriesSubtitles.enabled(spec)
        subtitleManuallySelected = false; restoredLocalSubtitleId = null
        clearExternalSubtitle(); externalSubtitleId = if (subtitlesEnabled) preferredSubtitle(spec)?.id else null
        pendingTextPreference = null; deferredSubtitlePreference = null
        exoPictureTextRestore = null
    }

    private fun ensureLocalSubtitleSource(forceReload: Boolean = false) {
        val next = localSubtitleOwner(client.server, client.token, spec)
        if (next == localSubtitleOwnerKey && !forceReload) return
        localSubtitleReadJob?.cancel()
        val wasActive = localSubtitleActiveId != null
        localSubtitleOwnerKey = next; localSubtitleRecord = null
        localSubtitleActiveId = null; localSubtitleTimeline = null
        localSubtitleChoiceRevision++
        if (wasActive) subtitleOverlay.subtitleText = ""
        val owner = next ?: return
        val revision = localSubtitleChoiceRevision
        val account = client.token
        localSubtitleReadJob = scope.launch {
            val record = try { withContext(Dispatchers.IO) {
                LocalSubtitleWrites.awaitPending()
                localSubtitleStore.find(owner)
            } }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { null }
            if (!localSubtitleCurrent(owner, account) || revision != localSubtitleChoiceRevision) return@launch
            localSubtitleRecord = record
            val restoreManualChoice = subtitleManuallySelected && subtitlesEnabled && record?.id == restoredLocalSubtitleId
            if (record?.selected == true && (seriesSubtitles.enabled(spec, subtitleDefaultAudioLanguage) || restoreManualChoice))
                loadLocalSubtitle(owner, record, revision, account, manualSelection = restoreManualChoice)
        }
    }

    private fun localSubtitleCurrent(owner: String, account: String?): Boolean =
        !exiting && !isDestroyed && ::spec.isInitialized && ::client.isInitialized && client.token == account &&
            owner == localSubtitleOwnerKey && owner == localSubtitleOwner(client.server, account, spec) &&
            !closeLockedSpoilerPlayback()

    private fun loadLocalSubtitle(owner: String, record: LocalSubtitleRecord, revision: Int, account: String?,
        manualSelection: Boolean = true) {
        localSubtitleReadJob?.cancel()
        localSubtitleReadJob = scope.launch {
            try {
                val timeline = withContext(Dispatchers.IO) { SubtitleTimeline(localSubtitleStore.load(owner, record.id)) }
                if (!localSubtitleCurrent(owner, account) || revision != localSubtitleChoiceRevision) return@launch
                clearExternalSubtitle(); externalSubtitleId = null; embeddedServerSubtitleId = null
                pendingTextPreference = null; deferredSubtitlePreference = null; awaitingEmbeddedSubtitle = false
                localSubtitleRecord = record.copy(selected = true)
                localSubtitleActiveId = record.id; localSubtitleTimeline = timeline
                restoredLocalSubtitleId = record.id
                subtitlesEnabled = true; subtitleManuallySelected = subtitleManuallySelected || manualSelection
                if (manualSelection) seriesSubtitles.remember(spec, subtitleDefaultAudioLanguage, true)
                player?.let { active ->
                    active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                    renderEmbeddedCues(active.currentCues)
                }
                updateSubtitleText()
                LocalSubtitleWrites.select(localSubtitleStore, owner, record.id, true)
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
              catch (_: Exception) { if (localSubtitleCurrent(owner, account) && revision == localSubtitleChoiceRevision) toast("저장된 자막을 불러오지 못했습니다.") }
        }
    }

    private fun deactivateLocalSubtitle() {
        restoredLocalSubtitleId = null
        localSubtitleChoiceRevision++
        localSubtitleReadJob?.cancel(); localSubtitleReadJob = null
        val owner = localSubtitleOwnerKey
        val record = localSubtitleRecord
        if (owner != null && record != null && (record.selected || localSubtitleActiveId == record.id))
            LocalSubtitleWrites.select(localSubtitleStore, owner, record.id, false)
        else if (owner != null && record == null) {
            val revision = localSubtitleChoiceRevision
            val account = client.token
            LocalSubtitleWrites.deselectCurrent(localSubtitleStore, owner) { success ->
                if (success) handler.post {
                    if (localSubtitleCurrent(owner, account) && localSubtitleChoiceRevision == revision && localSubtitleRecord == null)
                        scope.launch {
                            val current = withContext(Dispatchers.IO) { localSubtitleStore.find(owner) }
                            if (localSubtitleCurrent(owner, account) && localSubtitleChoiceRevision == revision && localSubtitleRecord == null)
                                localSubtitleRecord = current
                        }
                }
            }
        }
        localSubtitleRecord = record?.copy(selected = false)
        localSubtitleActiveId = null; localSubtitleTimeline = null
    }

    private fun receiveLocalSubtitleResult(resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK) return
        val owner = data?.getStringExtra(SubtitleImportActivity.EXTRA_OWNER_KEY) ?: return
        val id = data.getStringExtra(SubtitleImportActivity.EXTRA_SUBTITLE_ID) ?: return
        if (owner != localSubtitleOwnerKey || (localSubtitleLaunchOwner != null && owner != localSubtitleLaunchOwner)) return
        if (localSubtitleLaunchOwner != null && localSubtitleLaunchRevision != localSubtitleChoiceRevision) {
            LocalSubtitleWrites.select(localSubtitleStore, owner, id, false)
            return
        }
        if (!localSubtitleCurrent(owner, client.token)) return
        val account = client.token
        val revision = ++localSubtitleChoiceRevision
        localSubtitleReadJob?.cancel()
        localSubtitleReadJob = scope.launch {
            try {
                val record = withContext(Dispatchers.IO) { localSubtitleStore.find(owner) }
                if (!localSubtitleCurrent(owner, account) || revision != localSubtitleChoiceRevision || record?.id != id) return@launch
                localSubtitleRecord = record
                loadLocalSubtitle(owner, record, revision, account)
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
              catch (_: Exception) { if (localSubtitleCurrent(owner, account)) toast("불러온 자막을 확인하지 못했습니다.") }
        }
    }

    private fun showTracks(type: Int) {
        val active = player ?: return
        if (type == C.TRACK_TYPE_TEXT && (exiting || refreshing || navigationLoading || conversionLoading ||
                playerGestureActive || gestures.locked || closeLockedSpoilerPlayback())) return
        if (type == C.TRACK_TYPE_TEXT && spec.subtitlesPending && !subtitleListFailed) loadDeferredSubtitles(active)
        val choices = mutableListOf<TrackChoice>()
        val nativeText = if (type == C.TRACK_TYPE_TEXT) active.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
        } else emptyList()
        val nativeIds = nativeText.mapNotNull { (group, index) -> group.getTrackFormat(index).id }.toSet()
        // Converted responses can renumber their streams. Only the original file
        // and an exact FFmpeg stream-index mapping establish a duplicate track.
        val aliases = if (type == C.TRACK_TYPE_TEXT && !spec.isServerConversion) spec.subtitles
            .filter { it.isEmbedded }.mapNotNull { track ->
                (track.streamIndex?.takeIf { it >= 0 }?.let(active::subtitleTrackIdForStreamIndex)
                    ?: if (active is ExoPlayer && exoEmbeddedSubtitle(track) && nativeText.size == 1 &&
                        nativeText.single().first.getTrackFormat(nativeText.single().second).let { exoSubtitleMimeMatches(track.format, it.sampleMimeType, it.codecs) })
                        nativeText.single().first.getTrackFormat(nativeText.single().second).id else null)
                    ?.takeIf { it in nativeIds }?.let { track.id to it }
            }.toMap() else emptyMap()
        val selectedNativeIds = nativeText.filter { (group, index) -> group.isTrackSelected(index) }
            .mapNotNull { (group, index) -> group.getTrackFormat(index).id }.toSet()
        if (type == C.TRACK_TYPE_TEXT) {
            choices += TrackChoice("자막 끄기", !subtitlesEnabled) {
                subtitleManuallySelected = true
                subtitlesEnabled = false; clearExternalSubtitle(); convertedSubtitleLoad.clear(); studySecondary.clear()
                active.trackSelectionParameters = active.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, true).build()
                playerView.subtitleView?.visibility = View.GONE
            }
            spec.subtitles.forEach { track ->
                val selectedId = embeddedServerSubtitleId ?: externalSubtitleId
                val selected = subtitlesEnabled && localSubtitleActiveId == null && (selectedId == track.id ||
                    (selectedId == null && aliases[track.id]?.let { it in selectedNativeIds } == true))
                choices += TrackChoice(subtitleMenuLabel(track.label, track.language, track.format ?: track.mimeType,
                    if (track.isEmbedded) "서버 내장" else "서버 외부", track.forced == true, track.sdh == true), selected) {
                    subtitleManuallySelected = true
                    selectServerSubtitle(track)
                }
            }
            if (spec.subtitlesPending) {
                choices += TrackChoice(if (subtitleListFailed) "서버 자막 다시 불러오기" else "서버 자막 불러오는 중", false, changesSelection = false) {
                    if (subtitleListFailed) loadDeferredSubtitles(active)
                    else toast("서버 자막을 불러오고 있습니다.")
                }
            }
            localSubtitleRecord?.let { record ->
                choices += TrackChoice("불러온 자막 · ${record.label}", subtitlesEnabled && localSubtitleActiveId == record.id, changesSelection = false) {
                    val owner = localSubtitleOwnerKey ?: return@TrackChoice
                    val revision = ++localSubtitleChoiceRevision
                    deferredSubtitlePreference = null
                    subtitleManuallySelected = true
                    loadLocalSubtitle(owner, record, revision, client.token)
                }
                choices += TrackChoice("불러온 자막 삭제", false, changesSelection = false) {
                    val owner = localSubtitleOwnerKey ?: return@TrackChoice
                    localSubtitleChoiceRevision++; localSubtitleReadJob?.cancel()
                    restoredLocalSubtitleId = null
                    if (localSubtitleActiveId == record.id) {
                        localSubtitleActiveId = null; localSubtitleTimeline = null
                        subtitlesEnabled = false; subtitleOverlay.subtitleText = ""; subtitleOverlay.visibility = View.GONE
                        active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                    }
                    localSubtitleRecord = null
                    LocalSubtitleWrites.remove(localSubtitleStore, owner, record.id) { success ->
                        if (!success) handler.post { if (!exiting && !isDestroyed && localSubtitleOwnerKey == owner) toast("자막을 삭제하지 못했습니다.") }
                    }
                }
            }
            choices += TrackChoice("자막 파일 불러오기", false, changesSelection = false) {
                val owner = localSubtitleOwnerKey ?: return@TrackChoice
                localSubtitleLaunchOwner = owner; localSubtitleLaunchRevision = localSubtitleChoiceRevision
        try { pip?.openPicker { localSubtitlePicker.launch(Intent(this, SubtitleImportActivity::class.java)
            .putExtra(SubtitleImportActivity.EXTRA_OWNER_KEY, owner)) } }
                catch (_: Exception) { toast("파일 선택 화면을 열지 못했습니다.") }
            }
            if (BuildConfig.OPENSUBTITLES_API_KEY.isNotBlank()) choices += TrackChoice("온라인 자막 검색", false, changesSelection = false) {
                val owner = localSubtitleOwnerKey ?: return@TrackChoice
                localSubtitleLaunchOwner = owner; localSubtitleLaunchRevision = localSubtitleChoiceRevision
        try { pip?.openPicker { onlineSubtitlePicker.launch(OnlineSubtitleActivity.createIntent(this, owner, spec)) } }
                catch (_: Exception) { toast("온라인 자막 검색을 열지 못했습니다.") }
            }
            choices += TrackChoice("웹에서 자막 검색", false, changesSelection = false) {
                handler.post {
                    if (!exiting && !isDestroyed && !closeLockedSpoilerPlayback()) {
                        subtitleDialog?.dismiss()
                        subtitleDialog = showSubtitleWebSearch(this, spec) { browser ->
                            pip?.openPicker { startActivity(browser) } ?: startActivity(browser)
                        }
                    }
                }
            }
        }
        active.currentTracks.groups.filter { it.type == type }.forEach { group ->
            for (index in 0 until group.length) {
                if (!group.isTrackSupported(index)) continue
                val format = group.getTrackFormat(index)
                if (type == C.TRACK_TYPE_TEXT && format.id != null && format.id in aliases.values) continue
                val language = when (format.language?.lowercase(Locale.ROOT)?.substringBefore('-')) {
                    "ko", "kor" -> "한국어"; "en", "eng" -> "영어"; "ja", "jpn" -> "일본어"; null, "und" -> null; else -> format.language
                }
                val label = if (type == C.TRACK_TYPE_TEXT) subtitleMenuLabel(format.label, format.language,
                    format.codecs ?: format.sampleMimeType, "영상 내장",
                    format.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
                    format.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND != 0)
                else listOfNotNull(format.label, language, format.codecs ?: format.sampleMimeType?.substringAfter('/'))
                    .filter { it.isNotBlank() }.distinct().joinToString(" · ").ifBlank { "트랙 ${choices.size + 1}" }
                choices += TrackChoice(label, group.isTrackSelected(index) && (type != C.TRACK_TYPE_TEXT ||
                    (subtitlesEnabled && localSubtitleActiveId == null && externalSubtitleId == null && embeddedServerSubtitleId == null))) {
                    if (type == C.TRACK_TYPE_TEXT) {
                        subtitleManuallySelected = true
                        subtitlesEnabled = true; externalSubtitleId = null; clearExternalSubtitle()
                        playerView.subtitleView?.setCues(emptyList())
                        playerView.subtitleView?.visibility = View.VISIBLE
                    }
                    if (type == C.TRACK_TYPE_AUDIO) engineAudioTrackNumber = null
                    active.trackSelectionParameters = active.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, false)
                        .clearOverridesOfType(type).addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(index))).build()
                    if (type == C.TRACK_TYPE_TEXT) renderEmbeddedCues(active.currentCues)
                }
            }
        }
        if (choices.isEmpty()) { toast("선택할 수 있는 트랙이 없습니다."); return }
        val selected = choices.indexOfFirst { it.selected }
        val choose = android.content.DialogInterface.OnClickListener { dialog, index ->
            if (player === active && !exiting && (type != C.TRACK_TYPE_TEXT ||
                    (!gestures.locked && !playerGestureActive && !refreshing && !conversionLoading &&
                        !navigationLoading && !closeLockedSpoilerPlayback()))) {
                if (type == C.TRACK_TYPE_TEXT && choices[index].changesSelection) {
                    liveSubripIdentity = null
                    carriedSubripCue = null
                    pendingTextPreference = null; deferredSubtitlePreference = null
                    deactivateLocalSubtitle()
                }
                choices[index].apply()
                if (type == C.TRACK_TYPE_TEXT && choices[index].changesSelection)
                    seriesSubtitles.remember(spec, subtitleDefaultAudioLanguage, subtitlesEnabled)
            }
            dialog.dismiss()
        }
        val builder = AlertDialog.Builder(this).setTitle(if (type == C.TRACK_TYPE_AUDIO) "오디오 트랙" else "자막 선택")
            .setNegativeButton("취소", null)
        if (type != C.TRACK_TYPE_TEXT) {
            builder.setSingleChoiceItems(choices.map { it.label }.toTypedArray(), selected, choose).show().apply {
                listView.selector = getDrawable(R.drawable.tv_control_background)
            }
            return
        }
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_single_choice, choices.map { it.label }) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getView(position, convertView, parent).apply {
                    (this as TextView).apply {
                        textSize = 13f; minHeight = dp(48); setSingleLine(false); maxLines = 3
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setTextColor(0xFF18242F.toInt()); setPadding(dp(12), dp(4), dp(12), dp(4))
                        background = getDrawable(R.drawable.tv_control_background)
                    }
                }
        }
        subtitleDialog?.dismiss()
        val dialog = builder.setSingleChoiceItems(adapter, selected, choose).create()
        subtitleDialog = dialog
        pendingTrackDialog = dialog.takeIf { spec.subtitlesPending }
        dialog.setOnDismissListener {
            if (subtitleDialog === dialog) subtitleDialog = null
            if (pendingTrackDialog === dialog) pendingTrackDialog = null
        }
        dialog.show()
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.apply {
            textSize = 16f; setTextColor(0xFF18242F.toInt())
        }
        dialog.listView.selector = getDrawable(R.drawable.tv_control_background)
        dialog.listView.setSelection(selected.coerceAtLeast(0))
        if (television) dialog.listView.requestFocus()
        dialog.window?.apply {
            setLayout(minOf(dp(360), resources.displayMetrics.widthPixels - dp(24)), WindowManager.LayoutParams.WRAP_CONTENT)
            setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFFF5F7F8.toInt()); cornerRadius = dp(3).toFloat()
            })
        }
    }

    private fun ensureStudySource() {
        val key = subtitlePlaybackContentKey(spec)
        if (studyContentKey != key) {
            studyContentKey = key
            studyRepeat.clear()
            studySentenceSourceKey = null
            studySecondaryOffsetMs = 0L
            studySecondaryAtTop = getSharedPreferences("gsy_settings", MODE_PRIVATE).getBoolean("study_secondary_top", true)
            applyStudySecondaryStyle()
            studyDialog?.dismiss(); studyDialog = null
        }
        studySecondary.reset(localSubtitleOwner(client.server, client.token, spec))
    }

    private fun studyTimeline(): Pair<SubtitleTimeline?, Long> = when {
        subtitlesEnabled && localSubtitleActiveId != null -> localSubtitleTimeline to subtitleOffsetMs
        subtitlesEnabled && (externalSubtitleId != null || manualEmbeddedOverlayActive()) -> subtitleTimeline to subtitleOffsetMs
        else -> studySecondary.timeline to studySecondaryOffsetMs
    }

    private fun syncStudySentenceSource() {
        val (_, offset) = studyTimeline()
        // The same selected subtitle can briefly lose its parsed timeline while an engine reloads.
        val key = when {
            subtitlesEnabled && localSubtitleActiveId != null -> "local:$localSubtitleActiveId"
            subtitlesEnabled && externalSubtitleId != null -> "server:$externalSubtitleId"
            else -> "secondary:${System.identityHashCode(studySecondary.timeline)}"
        }
        if (key != studySentenceSourceKey || offset != studySentenceOffsetMs) {
            studyRepeat.cancelSentence()
            studySentenceSourceKey = key
            studySentenceOffsetMs = offset
        }
    }

    private fun studyPosition() = (player?.currentPosition ?: lastPosition).coerceAtLeast(0)

    private fun studyTime(value: Long): String {
        val seconds = value.coerceAtLeast(0) / 1000
        return String.format(Locale.KOREAN, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }

    private fun studyReady(requireUnlocked: Boolean = true) = visible && prepared && player != null && !exiting && !refreshing &&
        !conversionLoading && !navigationLoading && !mpvProbePending && !playerGestureActive &&
        !gestures.isSeekGestureActive && (!requireUnlocked || !gestures.locked) &&
        player?.isCurrentMediaItemSeekable == true &&
        player?.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) == true &&
        playbackEngineSettled(mpvProbePending, player is ExoPlayer && !exoValidated)

    private fun studySnapshot(): LanguageStudySnapshot {
        syncStudySentenceSource()
        val (timeline, offset) = studyTimeline()
        val position = studyPosition()
        val current = timeline?.studyCueAt(position, offset)
        val range = studyRepeat.range
        val ready = studyReady()
        val status = when {
            prepared && player?.isCurrentMediaItemSeekable == false -> "이 영상은 위치 이동을 지원하지 않아 문장·구간 반복을 사용할 수 없습니다."
            !ready -> "재생 준비가 끝나면 사용할 수 있습니다."
            timeline == null -> "문장 이동·반복은 시간 정보가 있는 자막이 필요합니다. 내장 자막은 A–B 반복을 이용하세요."
            current == null -> "현재 자막이 없는 구간입니다. 이전·다음 문장으로 이동할 수 있습니다."
            else -> "선택한 텍스트 자막의 시간을 기준으로 이동합니다."
        }
        return LanguageStudySnapshot(status = status, sentenceText = current?.text.orEmpty(),
            canPrevious = ready && timeline?.previousStudyCue(position, offset) != null,
            canNext = ready && timeline?.nextStudyCue(position, offset) != null,
            canRepeatSentence = ready && current != null && current.endMs - current.startMs >= 500,
            repeatLabel = when {
                range != null -> "${if (studyRepeat.sentence) "문장 반복" else "A–B 반복"} · ${studyTime(range.startMs)} – ${studyTime(range.endMs)}"
                studyRepeat.startMs != null -> "A ${studyTime(studyRepeat.startMs!!)} · B를 지정하세요"
                else -> "반복 꺼짐"
            },
            canMarkEnd = ready && studyRepeat.startMs?.let { position - it >= 500 } == true,
            secondaryLabel = if (studySecondary.loading) "번역 자막 불러오는 중" else studySecondary.label,
            speedLabel = speedLabel())
    }

    private fun showLanguageStudy() {
        if (exiting || isDestroyed || !::gestures.isInitialized || gestures.locked || closeLockedSpoilerPlayback()) return
        studyDialog?.dismiss()
        studyDialog = LanguageStudyDialog(this, ::studySnapshot,
            onPrevious = { seekStudySentence(false) }, onNext = { seekStudySentence(true) },
            onRepeatSentence = {
                if (studyReady()) {
                    val (timeline, offset) = studyTimeline()
                    timeline?.studyCueAt(studyPosition(), offset)?.let { cue ->
                        if (studyRepeat.repeatSentence(StudyInterval(cue.startMs, cue.endMs), lastDuration))
                            startStudyRepeat()
                    }
                }
            },
            onMarkStart = { if (studyReady()) studyRepeat.markStart(studyPosition()) },
            onMarkEnd = {
                if (studyReady() && studyRepeat.markEnd(studyPosition(), lastDuration))
                    startStudyRepeat()
                else toast("A보다 0.5초 이상 뒤에서 B를 지정해 주세요.")
            },
            onClearRepeat = { studyRepeat.clear() },
            onSecondarySubtitles = ::showStudySubtitles, onSpeed = ::showSpeed).also { it.show() }
    }

    private fun seekStudySentence(next: Boolean) {
        if (!studyReady()) return
        val (timeline, offset) = studyTimeline()
        val cue = if (next) timeline?.nextStudyCue(studyPosition(), offset)
            else timeline?.previousStudyCue(studyPosition(), offset)
        cue ?: return
        studyRepeat.clear()
        seekForStudy(cue.startMs)
    }

    private fun startStudyRepeat() {
        val range = studyRepeat.range ?: return
        // Arm the pending-seek guard before the asynchronous initial seek, too.
        val decision = studyRepeat.poll(range.endMs, ended = false, SystemClock.elapsedRealtime())
        if (decision is StudyRepeatDecision.Seek) seekForStudy(decision.positionMs, resume = true)
    }

    private fun seekForStudy(target: Long, resume: Boolean = false) {
        val active = player ?: return
        val position = if (lastDuration > 0) target.coerceIn(0, lastDuration - 1) else target.coerceAtLeast(0)
        completionGate().seek(position)
        lastPosition = position; pendingSeek = position
        active.seekTo(position)
        if (resume) { resumeWhenVisible = true; active.play() }
        updateSubtitleText(); updateStudySecondaryText(); refreshSegmentActions()
    }

    /** Return true while a repeat seek owns the boundary, before EOF/auto-next handling. */
    private fun maybeRepeatStudy(active: Player, playIntent: Boolean = active.playWhenReady): Boolean {
        syncStudySentenceSource()
        if (studyRepeat.range == null || !studyReady(requireUnlocked = false) || !playIntent || isExoEmbeddedSeekPending(active)) return false
        if (active.playbackState != Player.STATE_READY && active.playbackState != Player.STATE_ENDED) return false
        return when (val decision = studyRepeat.poll(active.currentPosition,
            active.playbackState == Player.STATE_ENDED, SystemClock.elapsedRealtime())) {
            StudyRepeatDecision.Idle -> false
            is StudyRepeatDecision.Seek -> { seekForStudy(decision.positionMs, resume = true); true }
            StudyRepeatDecision.Waiting -> true
            StudyRepeatDecision.Failed -> { toast("반복 위치로 이동하지 못해 반복을 해제했습니다."); false }
        }
    }

    private fun showStudySubtitles() {
        if (exiting || isDestroyed || closeLockedSpoilerPlayback()) return
        if (spec.subtitlesPending && !subtitleListFailed) player?.let(::loadDeferredSubtitles)
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        fun choice(label: String, action: () -> Unit) { labels += label; actions += action }
        choice("원문 자막 선택 · ${selectedTrackLabel(C.TRACK_TYPE_TEXT)}") { showTracks(C.TRACK_TYPE_TEXT) }
        choice("번역 자막 끄기") { studySecondary.clear() }
        spec.subtitles.filterNot { isMpvBitmapSubtitle(it.format ?: it.mimeType) }.forEach { track ->
            choice("번역 · ${subtitleMenuLabel(track.label, track.language, track.format ?: track.mimeType,
                if (track.isEmbedded) "서버 내장" else "서버 외부", track.forced == true, track.sdh == true)}") {
                studySecondary.loadServer(track, subtitleLoader)
            }
        }
        if (spec.subtitlesPending) choice("서버 자막 목록 다시 확인") {
            player?.let(::loadDeferredSubtitles); showStudySubtitles()
        }
        choice("번역 자막 파일 불러오기") {
            val owner = studySecondary.ownerKey
            if (owner == null) toast("현재 영상의 자막 저장 정보를 확인할 수 없습니다.")
            else try {
                pip?.openPicker {
                    studySubtitlePicker.launch(Intent(this, SubtitleImportActivity::class.java)
                        .putExtra(SubtitleImportActivity.EXTRA_OWNER_KEY, owner))
                }
            } catch (_: Exception) { toast("이 기기에서 파일 선택 창을 열 수 없습니다.") }
        }
        choice("저장된 번역 자막 불러오기") { studySecondary.loadLocal() }
        choice("번역 자막 위치 · ${if (studySecondaryAtTop) "위" else "아래"}") {
            studySecondaryAtTop = !studySecondaryAtTop
            getSharedPreferences("gsy_settings", MODE_PRIVATE).edit().putBoolean("study_secondary_top", studySecondaryAtTop).apply()
            applyStudySecondaryStyle(); showStudySubtitles()
        }
        choice("번역 자막 싱크 · ${String.format(Locale.KOREAN, "%+.1f초", studySecondaryOffsetMs / 1000.0)}") {
            AlertDialog.Builder(this).setTitle("번역 자막 싱크")
                .setItems(arrayOf("0.5초 빠르게", "0.5초 느리게", "초기화")) { _, index ->
                    studySecondaryOffsetMs = when (index) {
                        0 -> (studySecondaryOffsetMs + 500).coerceAtMost(60_000)
                        1 -> (studySecondaryOffsetMs - 500).coerceAtLeast(-60_000)
                        else -> 0
                    }
                    updateStudySecondaryText(); showStudySubtitles()
                }.setNegativeButton("닫기", null).show()
        }
        AlertDialog.Builder(this).setTitle("원문·번역 자막")
            .setItems(labels.toTypedArray()) { _, index -> actions[index]() }
            .setNegativeButton("닫기", null).show()
    }

    private fun applyStudySecondaryStyle() {
        if (!::studySecondaryOverlay.isInitialized) return
        studySecondaryOverlay.appearance = subtitleAppearance.copy(verticalWriting = false,
            horizontalOffsetPercent = 0, verticalOffsetPercent = 0,
            horizontalAlignment = SubtitleHorizontalAlignment.CENTER,
            verticalAlignment = if (studySecondaryAtTop) SubtitleVerticalAlignment.TOP else SubtitleVerticalAlignment.BOTTOM)
        studySecondaryOverlay.subtitleTypeface = PlexSubtitleFonts.typeface(this, subtitleFont)
    }

    private fun updateStudySecondaryText() {
        if (!::studySecondaryOverlay.isInitialized) return
        val timeline = studySecondary.timeline
        val canDraw = timeline != null && visible && prepared && player != null && !exiting &&
            studySecondary.ownerKey == languageStudySecondaryOwner(localSubtitleOwnerKey)
        studySecondaryOverlay.visibility = if (canDraw) View.VISIBLE else View.GONE
        if (!canDraw) { studySecondaryOverlay.subtitleText = ""; return }
        val position = if (::gestures.isInitialized) gestures.pendingSeekPositionMs ?: studyPosition() else studyPosition()
        studySecondaryOverlay.subtitleText = timeline?.textAt((position + studySecondaryOffsetMs).coerceAtLeast(0)).orEmpty()
    }

    private fun showSpeed() {
        val speeds = listOf(.25f, .5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)
        AlertDialog.Builder(this).setTitle("배속").setSingleChoiceItems(speeds.map(::speedLabel).toTypedArray(), speeds.indexOf(speed)) { dialog, index ->
            val rebuildAudio = player is ExoPlayer &&
                recreateExoAudioForSpeed(audioPassthroughEnabled(), speed, speeds[index])
            if (rebuildAudio && (exiting || isDestroyed || refreshing || navigationLoading || conversionLoading ||
                    hlsSeekJob?.isActive == true || spoilerPreparing || spoilerRotationJob?.isActive == true)) {
                dialog.dismiss()
                toast("재생 준비가 끝난 뒤 다시 선택해 주세요.")
                return@setSingleChoiceItems
            }
            speed = speeds[index]
            getSharedPreferences("gsy_settings", MODE_PRIVATE).edit().putFloat("playback_speed", speed).apply()
            updatePlaybackButtons(); dialog.dismiss()
            if (rebuildAudio) restartPlaybackAtCurrentPosition() else player?.setPlaybackSpeed(speed)
        }.setNegativeButton("취소", null).show().apply { listView.selector = getDrawable(R.drawable.tv_control_background) }
    }

    private fun speedLabel(value: Float = speed) = String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.') + "×"

    private fun selectedTrackFormat(active: Player?, type: Int): androidx.media3.common.Format? {
        if (active == null || type in active.trackSelectionParameters.disabledTrackTypes) return null
        val groups = active.currentTracks.groups.filter { it.type == type }
        // An explicit remote choice may precede the renderer's next onTracksChanged.
        val overrides = active.trackSelectionParameters.overrides
        return groups.firstNotNullOfOrNull { group ->
            overrides[group.mediaTrackGroup]?.trackIndices?.singleOrNull()?.let(group::getTrackFormat)
        } ?: groups.firstNotNullOfOrNull { group ->
            (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat)
        }
    }

    private fun selectedTrackPreference(type: Int): PlaybackTrackPreference? =
        selectedTrackFormat(player, type)?.let { PlaybackTrackPreference(it.language, it.label) }

    private fun specWithCurrentSourceAudioCodec(): PlaybackSpec {
        // A converted response exposes its AAC output, not the original selected track.
        if (spec.isServerConversion) return spec
        val format = player?.currentTracks?.groups?.firstNotNullOfOrNull { group ->
            if (group.type != C.TRACK_TYPE_AUDIO) null else (0 until group.length)
                .firstOrNull { group.isTrackSelected(it) }?.let(group::getTrackFormat)
        }
        val codec = format?.codecs?.takeIf { it.isNotBlank() } ?: when (format?.sampleMimeType) {
            "audio/eac3", "audio/eac3-joc" -> "eac3"
            "audio/ac3" -> "ac3"
            "audio/mp4a-latm" -> "aac"
            else -> null
        }
        return codec?.let { spec.copy(selectedAudioCodec = it) } ?: spec
    }

    private fun restorePendingTextPreference() {
        val preference = pendingTextPreference ?: return
        val active = player ?: return
        if (!subtitlesEnabled || externalSubtitleId != null || embeddedServerSubtitleId != null || localSubtitleActiveId != null) {
            pendingTextPreference = null; exoPictureTextRestore = null; return
        }
        val tracks = active.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
        }
        if (tracks.isEmpty() && active.playbackState != Player.STATE_READY) return
        pendingTextPreference = null
        val exactId = exoPictureTextRestore?.takeIf {
            active is ExoPlayer && !spec.isServerConversion && it.first == subtitlePlaybackContentKey(spec)
        }?.second
        exoPictureTextRestore = null
        val index = (if (exactId != null) tracks.indices.singleOrNull { i ->
            val (group, track) = tracks[i]
            group.getTrackFormat(track).id == exactId
        } else matchingPlaybackTrack(preference, tracks.map { (group, index) ->
            group.getTrackFormat(index).let { PlaybackTrackPreference(it.language, it.label) }
        })) ?: run {
            if (active is ExoPlayer) reportExoSubtitleUnavailable()
            return
        }
        val (group, track) = tracks[index]
        active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(track))).build()
    }

    private fun conversionLabel(): String = spec.conversionHeight?.let { "${it}p" }
        ?: if (spec.isServerConversion) "서버 자동" else "원본"

    private fun closeLockedSpoilerPlayback(): Boolean {
        if (!::spec.isInitialized || !::client.isInitialized || spec.sourceItem?.isSpoiler != true || client.spoilerUnlocked) return false
        if (activityStarted && spoilerRecovery != null && client.spoilerPlaybackReauthenticationFailed && !exiting) {
            showSpoilerReauthenticationFailure()
            return true
        }
        if (!exiting) {
            exiting = true
            dismissContinuousLoading()
            presenceLifecycle.close(endSession = false)
            cancelSpoilerPlaybackReauthentication()
            settleWatchTime(false)
            neighborsJob?.cancel(); conversionJob?.cancel()
            releasePlayer()
            toast("스포일러 표시가 잠겼습니다. 라이브러리에서 다시 열어 주세요.")
            finish()
        }
        return true
    }

    private fun ensureSpoilerPlaybackReauthentication() {
        if (!activityStarted || exiting || !prepared || refreshing || conversionLoading || navigationLoading ||
            spoilerRecovery != null || spec.sourceItem?.isSpoiler != true || player == null ||
            player?.playbackState == Player.STATE_ENDED || spoilerReauthenticationJob?.isActive == true) return
        val current = player
        val currentSpec = spec
        spoilerReauthenticationJob = scope.launch {
            while (activityStarted && !exiting && player === current && prepared &&
                spec.partId == currentSpec.partId && spec.libraryId == currentSpec.libraryId &&
                spec.viewItemId == currentSpec.viewItemId && spec.sessionId == currentSpec.sessionId) {
                if (refreshing || conversionLoading || navigationLoading || gestures.isSeekGestureActive) { delay(500); continue }
                val remaining = client.spoilerRemainingMs
                if (remaining <= 0) { closeLockedSpoilerPlayback(); return@launch }
                val wait = SpoilerPlaybackReauthenticationPolicy.delayMs(remaining, client.spoilerLifetimeMs)
                if (wait > 0) { delay(wait); continue }
                reauthenticateSpoilerPlayback()
                return@launch
            }
        }
    }

    private fun reauthenticateSpoilerPlayback() {
        val active = player ?: return
        if (!activityStarted || exiting || !prepared || refreshing || conversionLoading || navigationLoading ||
            spoilerRotationJob?.isActive == true || spec.sourceItem?.isSpoiler != true) return
        fun snapshot(): ConversionRestore {
            capturePosition()
            return ConversionRestore(specWithCurrentSourceAudioCodec(), lastPosition,
                gestures.playWhenReadyBeforeSeek ?: active.playWhenReady,
                spec.subtitles.firstOrNull { it.id == (embeddedServerSubtitleId ?: externalSubtitleId) },
                selectedTrackPreference(C.TRACK_TYPE_AUDIO),
                if (subtitlesEnabled && externalSubtitleId == null && embeddedServerSubtitleId == null && localSubtitleActiveId == null)
                    selectedTrackPreference(C.TRACK_TYPE_TEXT) else null,
                if (spec.isServerConversion) spec.selectedAudioStreamIndex else active.selectedAudioStreamIndex() ?: spec.selectedAudioStreamIndex,
                lastDuration, subtitlesEnabled, subtitleManuallySelected, localSubtitleActiveId)
        }
        val previous = snapshot()
        spoilerRecovery = previous
        spoilerPreparing = true; refreshing = true
        conversionResumeWhenVisible = null
        resumeWhenVisible = previous.playing
        updatePlaybackButtons()
        val acknowledgement = CompletableDeferred<Boolean>()
        settleWatchTime(visible && active.isPlaying)
        submitProgress(ProgressUpdate(previous.spec, previous.position, previous.duration,
            if (active.isPlaying) "playing" else "paused", watchedMs, acknowledgement))
        spoilerRotationJob = scope.launch {
            var rotation: Long? = null
            try {
                val flushBudget = SpoilerPlaybackReauthenticationPolicy.flushTimeoutMs(client.spoilerRemainingMs)
                if (flushBudget > 0) withTimeoutOrNull(flushBudget) { acknowledgement.await() }
                if (!activityStarted || exiting || player !== active || spoilerRecovery !== previous) return@launch
                val epoch = playbackAuthentication.beginRotation()
                presenceLifecycle.close(endSession = false)
                rotation = epoch
                progressDeliveryJob?.cancel()
                neighborsJob?.cancel()
                cancelPlaybackMetadata()
                settleWatchTime(visible && active.isPlaying)
                val watchedBeforePreparation = watchedMs
                // Keep the existing decoder and buffered frames while the network
                // prepares fresh authority. No old-context progress crosses unlock.
                val budget = SpoilerPlaybackReauthenticationPolicy.timeoutMs(client.spoilerRemainingMs)
                if (budget <= 0) throw ApiException("비공개 재생 권한을 다시 확인해야 합니다.", 403)
                val refreshed = withTimeoutOrNull(budget) {
                    client.reauthenticateSpoilerPlayback(previous.spec, previous.position, previous.audioIndex).also(::rememberHlsTransport)
                } ?: throw ApiException("비공개 재생 권한 확인 시간이 초과되었습니다.")
                if (!activityStarted || exiting || player !== active || spoilerRecovery !== previous ||
                    !playbackAuthentication.isCurrent(epoch)) return@launch
                if (refreshed.itemId != previous.spec.itemId || refreshed.partId != previous.spec.partId ||
                    refreshed.libraryId != previous.spec.libraryId || refreshed.viewItemId != previous.spec.viewItemId ||
                    refreshed.sourceItem?.isSpoiler != true) throw ApiException("비공개 재생 정보를 다시 확인해야 합니다.")
                if (closeLockedSpoilerPlayback()) return@launch
                val ended = !gestures.isSeekGestureActive && active.reconcilePlaybackCompletion()
                finishRemoteSeeking()
                gestures.cancelSeekGesture()?.let { lastPosition = it; pendingSeek = it }
                val latest = snapshot()
                settleWatchTime(false)
                val watchedDuringPreparation = (watchedMs - watchedBeforePreparation).coerceAtLeast(0)
                active.pause()
                spoilerPreparing = false
                subtitleJob?.cancel(); subtitleSelectionRevision++; subtitleTimeline = null
                if (!playbackAuthentication.completeRotation(epoch)) return@launch
                refreshing = false; conversionResumeWhenVisible = null
                if (ended) {
                    // The old source can finish during a slow authorization reply.
                    // Record its end with fresh authority rather than reload its tail.
                    spec = refreshed.copy(resumeMs = latest.position)
                    lastPosition = latest.position
                    lastDuration = maxOf(latest.duration, refreshed.durationMs)
                    watchedMs = watchedDuringPreparation
                    spoilerRecovery = null
                    spoilerRotationJob = null
                    finishCompletedPlayback()
                } else {
                    // MPV rewrites converted start_ms from this latest source position.
                    lastSyncAt = 0
                    applyConversionPlayback(refreshed, latest)
                    watchedMs = watchedDuringPreparation
                    spoilerRecovery = null
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (activityStarted && !exiting && spoilerRecovery === previous &&
                    (rotation == null || playbackAuthentication.isCurrent(rotation))) {
                    if (!client.spoilerUnlocked && !client.spoilerPlaybackReauthenticationFailed) closeLockedSpoilerPlayback()
                    else showSpoilerReauthenticationFailure()
                }
            } finally {
                if (spoilerRotationJob === currentCoroutineContext()[Job]) {
                    spoilerRotationJob = null
                    spoilerPreparing = false
                }
                if (!exiting && !isDestroyed) updatePlaybackButtons()
                retireUnusedHlsTransports()
            }
        }
    }

    private fun hideSpoilerPlaybackMedia() {
        playerView.visibility = View.INVISIBLE
        subtitleOverlay.subtitleText = ""; subtitleOverlay.visibility = View.INVISIBLE
        hideSegmentActions()
        playerView.hideController(); hideLockControl()
    }

    private fun showSpoilerReauthenticationFailure() {
        presenceLifecycle.close(endSession = false)
        capturePosition(); settleWatchTime(false)
        prepared = false; refreshing = false; spoilerPreparing = false; conversionResumeWhenVisible = null
        if (playbackAuthentication.captureProgress() != null) {
            playbackAuthentication.beginRotation()
            progressDeliveryJob?.cancel()
        }
        releasePlayer()
        hideSpoilerPlaybackMedia()
        showError("비공개 재생 권한을 다시 확인하지 못했습니다.\n라이브러리로 돌아가 PIN을 다시 입력해 주세요. 현재 위치는 유지했습니다.")
        errorPanel.getChildAt(1).apply { visibility = View.GONE; isEnabled = false }
        if (television) errorPanel.getChildAt(2).requestFocus()
    }

    private fun cancelSpoilerPlaybackReauthentication() {
        spoilerPreparing = false
        spoilerReauthenticationJob?.cancel(); spoilerReauthenticationJob = null
        if (spoilerRotationJob?.isActive == true || spoilerRecovery != null) {
            playbackAuthentication.beginRotation()
            progressDeliveryJob?.cancel()
        }
        spoilerRotationJob?.cancel(); spoilerRotationJob = null
    }

    /** Source dimensions can disappear at EOF. Never mistake a converted stream for the source file. */
    private fun episodeSourceSize(active: Player): Pair<Int, Int>? {
        if (spec.sourceItem?.type != "episode" || spec.isServerConversion) return null
        fun size(width: Int, height: Int) = if (width > 0 && height > 0) width to height else null
        (active as? ExoPlayer)?.videoFormat?.let { size(it.width, it.height) }?.let { return it }
        for (group in active.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (index in 0 until group.length) {
                if (!group.isTrackSelected(index)) continue
                val format = group.getTrackFormat(index)
                size(format.width, format.height)?.let { return it }
            }
        }
        return active.videoSize.let { size(it.width, it.height) }
    }

    private fun refreshPlaybackMetadata(readyPlayer: Player) {
        if (player !== readyPlayer || exiting || isDestroyed || closeLockedSpoilerPlayback()) return
        val revision = playbackMetadataGate.takePending() ?: return
        val current = spec
        neighborVideoSize = episodeSourceSize(readyPlayer)
        fun isCurrent() = player === readyPlayer && !exiting && !isDestroyed && playbackMetadataGate.isCurrent(revision)
        playbackMetadataJob = scope.launch {
            loadPlaybackMetadataInOrder(
                loadMarkers = {
                    if (isCurrent() && !closeLockedSpoilerPlayback() && current.partId > 0 &&
                        (current.url.startsWith("https://", true) || current.url.startsWith("http://", true))) {
                        // Keep the server's source timestamps intact until the
                        // player's actual full duration is known.
                        val markers = client.playbackMarkers(current, durationMs = 0)
                        currentCoroutineContext().ensureActive()
                        if (isCurrent() && !closeLockedSpoilerPlayback()) {
                            spec = spec.copy(markers = markers)
                            refreshSegmentActions()
                        }
                    }
                },
                loadNeighbors = {
                    if (isCurrent() && current.sourceItem != null && !closeLockedSpoilerPlayback()) {
                        neighborVideoSize = episodeSourceSize(readyPlayer) ?: neighborVideoSize
                        val neighbors = client.playbackNeighbors(current,
                            decodedHeight = neighborVideoSize?.let { minOf(it.first, it.second) })
                        currentCoroutineContext().ensureActive()
                        if (isCurrent() && !closeLockedSpoilerPlayback()) {
                            playbackNeighbors = neighbors
                            neighbors.currentEpisode?.let { updatePlaybackHeading(it) }
                            updateNavigationButtons()
                            // Some home rows also omit showId. Neighbor inspection has now filled
                            // the exact-part cache, so retry once using its verified parent metadata.
                            if (spec.sourceItem?.type == "episode" && spec.sourceItem?.showId == null &&
                                spec.sourceItem?.hasKnownMediaOrigin() == false) {
                                subtitleOriginAttemptedKey = null
                                resolveSubtitleOrigin(readyPlayer)
                            }
                        }
                    }
                },
                // A brief server failure at startup must not suppress credits for the
                // entire video. Never infer a missing marker; retry only transient errors.
                markerRetryDelaysMs = listOf(2_000, 10_000, 30_000, 60_000),
                markerAttemptTimeoutMs = 3_000,
                markerRetryTimeoutMs = 20_000,
            )
        }
    }

    /** Home rows can omit country metadata. Resolve it after READY without restarting playback. */
    private fun resolveSubtitleOrigin(readyPlayer: Player) {
        val item = spec.sourceItem ?: return
        val key = subtitlePlaybackContentKey(spec)
        if (subtitleOriginAttemptedKey != key && subtitleOriginJob?.isActive != true) {
            Log.i("ShyniFlixSubtitle", "origin_probe stage=initial known=${item.hasKnownMediaOrigin()} " +
                "default_off=${!defaultSubtitlesEnabled(spec)} view_present=${spec.viewItemId != null} " +
                "source_view_matches=${item.viewItemId == spec.viewItemId} show_present=${item.showId != null} " +
                "context_present=${!spec.progressToken.isNullOrBlank()} audio_known=${subtitleDefaultAudioLanguage != null} " +
                "audio_default_off=${!defaultSubtitlesEnabled(spec, subtitleDefaultAudioLanguage)} " +
                "enabled=$subtitlesEnabled manual=$subtitleManuallySelected")
        }
        if (item.hasKnownMediaOrigin() || subtitleOriginAttemptedKey == key || subtitleOriginJob?.isActive == true ||
            player !== readyPlayer || !prepared || exiting || isDestroyed || refreshing || conversionLoading ||
            navigationLoading || closeLockedSpoilerPlayback()) return
        val current = spec
        val account = client.token
        val generation = engineGeneration
        fun isCurrent() = player === readyPlayer && engineGeneration == generation && client.token == account &&
            subtitlePlaybackContentKey(spec) == key && !exiting && !isDestroyed && !refreshing &&
            !conversionLoading && !navigationLoading
        subtitleOriginJob = scope.launch {
            try {
                val resolved = client.resolvePlaybackOrigin(current) { diagnostic ->
                    Log.i("ShyniFlixSubtitle", "origin_probe $diagnostic")
                }
                currentCoroutineContext().ensureActive()
                if (!isCurrent() || closeLockedSpoilerPlayback()) return@launch
                subtitleOriginAttemptedKey = key
                val source = spec.sourceItem ?: return@launch
                if (resolved == null || source.hasKnownMediaOrigin()) return@launch
                spec = spec.copy(sourceItem = source.copy(productionCountries = resolved.productionCountries,
                    originalLanguage = resolved.originalLanguage))
                val defaultOff = !defaultSubtitlesEnabled(spec, subtitleDefaultAudioLanguage)
                Log.i("ShyniFlixSubtitle", "origin=resolved default_off=$defaultOff manual=$subtitleManuallySelected")
                applyAutomaticSubtitleDefault(readyPlayer)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (isCurrent()) subtitleOriginAttemptedKey = key
            }
        }
    }

    /** Missing work metadata may use the actual selected audio, without inventing a country. */
    private fun applyAutomaticSubtitleDefault(active: Player) {
        if (player !== active || exiting || isDestroyed) return
        val selectedAudio = active.currentTracks.groups.firstNotNullOfOrNull { group ->
            if (group.type != C.TRACK_TYPE_AUDIO) null else (0 until group.length)
                .firstOrNull { group.isTrackSelected(it) }?.let(group::getTrackFormat)
        }
        // Empty headers during a decoder change are temporary. An actual unlabelled original
        // track is a new unknown language; conversion output can omit the known source label.
        if (selectedAudio != null && (selectedAudio.language != null || !spec.isServerConversion))
            subtitleDefaultAudioLanguage = selectedAudio.language
        val enabled = seriesSubtitles.enabled(spec, subtitleDefaultAudioLanguage)
        if (subtitleManuallySelected) return
        if (enabled) {
            if (!subtitleAudioDefaultOff) return
            // A later foreign origin or a newly selected non-Korean audio restores the normal default.
            subtitleAudioDefaultOff = false
            subtitlesEnabled = true
            ensureLocalSubtitleSource(forceReload = true)
            val preferred = preferredSubtitle(spec)
            val hasEmbedded = active.currentTracks.groups.any { group ->
                group.type == C.TRACK_TYPE_TEXT && (0 until group.length).any { group.isTrackSupported(it) }
            }
            when {
                preferred != null -> selectServerSubtitle(preferred)
                hasEmbedded || !spec.subtitlesPending -> selectEmbeddedSubtitleFallback()
                else -> active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
            }
            if (spec.subtitlesPending) subtitleAutomaticRestoreRevision = subtitleSelectionRevision
            updateSubtitleButton()
            return
        }
        subtitleAudioDefaultOff = defaultSubtitlesEnabled(spec)
        if (!subtitlesEnabled) return
        Log.i("ShyniFlixSubtitle", "default_off=true reason=${if (subtitleAudioDefaultOff) "selected_audio" else "work_origin"}")
        // Invalidate automatic loads; imported files remain selectable and are not deleted.
        subtitlesEnabled = false
        convertedSubtitleLoad.clear()
        subtitleAutomaticRestoreRevision = null
        clearExternalSubtitle(); externalSubtitleId = null
        pendingTextPreference = null; deferredSubtitlePreference = null
        localSubtitleChoiceRevision++
        localSubtitleReadJob?.cancel(); localSubtitleReadJob = null
        localSubtitleActiveId = null; localSubtitleTimeline = null; restoredLocalSubtitleId = null
        ensureLocalSubtitleSource(forceReload = true)
        active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        playerView.subtitleView?.setCues(emptyList())
        renderEmbeddedCues(active.currentCues)
        updateSubtitleButton()
    }

    /** Subtitle discovery is optional and must never delay the first video frame. */
    private fun loadDeferredSubtitles(readyPlayer: Player) {
        if (!::spec.isInitialized || !spec.subtitlesPending || subtitleListJob?.isActive == true ||
            player !== readyPlayer || !prepared || exiting || refreshing || conversionLoading || navigationLoading ||
            isDestroyed || closeLockedSpoilerPlayback()) return
        val current = spec
        val account = client.token
        val selectionRevision = subtitleSelectionRevision
        fun isCurrent(): Boolean = player === readyPlayer && !exiting && !isDestroyed && !refreshing &&
            !conversionLoading && !navigationLoading && account == client.token && sameDeferredSubtitleSource(current, spec)
        subtitleListFailed = false
        subtitleListJob = scope.launch {
            try {
                val tracks = withSubtitleRetry({ isCurrent() && !closeLockedSpoilerPlayback() }) {
                    client.playbackSubtitles(current)
                }
                currentCoroutineContext().ensureActive()
                if (!isCurrent() || closeLockedSpoilerPlayback()) return@launch
                spec = spec.copy(subtitles = tracks, subtitlesPending = false)
                val savedId = embeddedServerSubtitleId ?: externalSubtitleId
                val preferred = if (localSubtitleActiveId != null || liveSubripIdentity != null) null else deferredSubtitleSelection(spec, savedId, deferredSubtitlePreference,
                    subtitlesEnabled, subtitleManuallySelected, pendingTextPreference != null,
                    subtitleSelectionRevision == selectionRevision || (!subtitleManuallySelected &&
                        subtitleAutomaticRestoreRevision == subtitleSelectionRevision),
                    convertedNative = deferredConvertedText, samePart = deferredSamePart)
                subtitleAutomaticRestoreRevision = null
                deferredSubtitlePreference = null
                deferredConvertedText = null
                deferredSamePart = false
                preferred?.let(::selectServerSubtitle)
                refreshPendingTrackDialog()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent() && !closeLockedSpoilerPlayback()) {
                    subtitleListFailed = true
                    refreshPendingTrackDialog()
                    toast("서버 자막을 불러오지 못했습니다. 자막 선택에서 다시 시도해 주세요.")
                }
            }
        }
    }

    private fun refreshPendingTrackDialog() {
        val dialog = pendingTrackDialog ?: return
        if (dialog === subtitleDialog && dialog.isShowing && !isFinishing && !isDestroyed)
            showTracks(C.TRACK_TYPE_TEXT)
    }

    private fun cancelPlaybackMetadata() {
        playbackMetadataGate.cancel()
        playbackMetadataJob?.cancel()
        playbackMetadataJob = null
    }

    private fun updateNavigationButtons() {
        if (!::playerView.isInitialized) return
        val available = !navigationLoading && !refreshing && !conversionLoading && !exiting
        listOf(R.id.player_previous to playbackNeighbors?.previous, R.id.player_next to playbackNeighbors?.next)
            .forEach { (id, item) ->
                playerView.findViewById<ImageButton>(id).apply {
                    isEnabled = available && item != null
                    alpha = if (isEnabled) 1f else .35f
                    val label = if (id == R.id.player_previous) "이전 영상" else "다음 영상"
                    contentDescription = item?.let { "$label, ${it.showTitle ?: it.title}" } ?: label
                    tooltipText = contentDescription
                }
            }
        updateSegmentSkipButton()
    }

    private fun switchNeighbor(forward: Boolean, creditsEpisode: Boolean = false) {
        val active = player ?: return
        if (navigationLoading || refreshing || conversionLoading || exiting || closeLockedSpoilerPlayback()) return
        val target = if (creditsEpisode) {
            if (!forward || currentSegmentMarker(active)?.type != "credits") return
            creditsNextEpisodeTarget() ?: return
        } else (if (forward) playbackNeighbors?.next else playbackNeighbors?.previous) ?: return
        val wasPlaying = gestures.playWhenReadyBeforeSeek ?: active.playWhenReady
        val retainedSeek = gestures.cancelSeekGesture()
        retainedSeek?.let { lastPosition = it; pendingSeek = it }
        capturePosition()
        val previous = ConversionRestore(specWithCurrentSourceAudioCodec(), lastPosition, wasPlaying,
            spec.subtitles.firstOrNull { it.id == (embeddedServerSubtitleId ?: externalSubtitleId) },
            selectedTrackPreference(C.TRACK_TYPE_AUDIO),
            if (subtitlesEnabled && externalSubtitleId == null && embeddedServerSubtitleId == null && localSubtitleActiveId == null)
                selectedTrackPreference(C.TRACK_TYPE_TEXT) else null,
            if (spec.isServerConversion) spec.selectedAudioStreamIndex else active.selectedAudioStreamIndex() ?: spec.selectedAudioStreamIndex,
            lastDuration, subtitlesEnabled, subtitleManuallySelected, localSubtitleActiveId)
        enqueueProgress(if (completed) "completed" else "stopped")
        cancelCloudSourceLifecycle()
        navigationLoading = true; refreshing = true
        conversionResumeWhenVisible = wasPlaying; resumeWhenVisible = wasPlaying
        active.pause(); playerView.hideController(); hideLockControl(); updatePlaybackButtons()
        val loading = AlertDialog.Builder(this).setTitle(if (forward) "다음 영상" else "이전 영상")
            .setMessage("영상을 불러오고 있습니다…")
            .setNegativeButton("취소") { _, _ -> neighborsJob?.cancel() }.create()
        loading.setOnCancelListener { neighborsJob?.cancel() }
        loading.show()
        neighborsJob = scope.launch {
            var replaced = false
            var step = EpisodeStep.PREPARE
            try {
                var next = client.playback(target, deferSubtitles = true, deferHlsTransport = true)
                    .copy(resumeMs = 0, navigationQuery = previous.spec.navigationQuery)
                step = EpisodeStep.QUALITY
                next = applyPlaybackNetworkQuality(next, currentPlaybackNetwork(this@NativePlayerActivity), previous.spec) { source, height, position ->
                    client.convertInitialPlayback(source, height, position).also(::rememberHlsTransport)
                }
                step = EpisodeStep.TRANSPORT
                next = client.preparePlaybackTransport(next).also(::rememberHlsTransport)
                if (exiting || isDestroyed || closeLockedSpoilerPlayback()) return@launch
                step = EpisodeStep.START
                replaced = true
                conversionRestore = previous
                conversionLoading = true
                refreshing = false
                applyConversionPlayback(next, previous.copy(position = 0, playing = creditsEpisode || previous.playing))
                handler.postDelayed(conversionTimeout, 45_000)
                if (spec.sourceItem?.isSpoiler == true) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (error: Exception) {
                if (!exiting && !isDestroyed) {
                    val failure = episodeFailure(step, error)
                    if (previous.spec.sourceItem?.isSpoiler == false && !target.isSpoiler)
                        Log.w("ShyniflexPlayback", "stage=manual_next step=${failure.step} code=${failure.code}")
                    val message = "영상을 불러오지 못했습니다. (${failure.display})"
                    if (replaced) restoreConversion(message)
                    else toast(message)
                }
            } finally {
                loading.dismiss()
                navigationLoading = false
                if (conversionRestore != null || !replaced) refreshing = false
                if (!refreshing) conversionResumeWhenVisible = null
                if (!replaced && !exiting && !isDestroyed && player === active) {
                    if (previous.spec.isHlsConversion) {
                        conversionRestore = previous
                        restoreConversion("이전 변환 재생을 다시 연결합니다.")
                    } else {
                        if (retainedSeek != null) { pendingSeek = null; active.seekTo(previous.position) }
                        active.playWhenReady = wasPlaying && visible; resumeWhenVisible = wasPlaying
                        startCloudSourceLifecycle()
                    }
                }
                if (!isDestroyed) {
                    updatePlaybackButtons()
                }
                retireUnusedHlsTransports()
            }
        }
    }

    private fun updatePlaybackButtons() {
        if (!::playerView.isInitialized) return
        val mode = playbackModeLabel(spec)
        playerView.findViewById<TextView>(R.id.player_mode).apply {
            text = mode
            contentDescription = "재생 방식, $mode"
        }
        playerView.findViewById<Button>(R.id.player_speed).apply {
            text = speedLabel(); contentDescription = "배속 설정, $text"; tooltipText = contentDescription
        }
        playerView.findViewById<Button>(R.id.player_conversion).apply {
            text = playbackModeButtonLabel(spec); contentDescription = "변환 (데이터 절약), 현재 $mode"; tooltipText = contentDescription
            isEnabled = !conversionLoading && !refreshing
        }
        updateNavigationButtons()
        updateSubtitleButton()
    }

    private fun updateSubtitleButton() {
        if (!::playerView.isInitialized) return
        val controllerVisible = if (::gestures.isInitialized) gestures.controllerVisible else playerView.isControllerFullyVisible
        val available = controllerVisible && !playerGestureActive &&
            (!::gestures.isInitialized || !gestures.locked) && !exiting && !refreshing &&
            !conversionLoading && !navigationLoading
        playerView.findViewById<ImageButton>(R.id.player_subtitles).apply {
            visibility = if (available) View.VISIBLE else View.INVISIBLE
            isEnabled = available && player != null
            tooltipText = "자막 선택"
        }
    }

    private fun showConversion() {
        if (conversionLoading || refreshing || navigationLoading || exiting) return
        val serverMedia = spec.url.startsWith("https://", true) || spec.url.startsWith("http://", true)
        val heights = if (serverMedia) listOf(null, 1080, 720, 480) else listOf(null)
        val labels = heights.map { height -> when (height) {
            null -> "원본"
            1080 -> "1080p"
            720 -> "720p"
            else -> "480p"
        } }
        val selected = if (spec.isServerConversion && spec.conversionHeight == null) -1 else heights.indexOf(spec.conversionHeight)
        val dialog = AlertDialog.Builder(this).setTitle("변환 (데이터 절약)")
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, index ->
                dialog.dismiss()
                val height = heights[index]
                if (height == spec.conversionHeight && (height != null || !spec.isServerConversion)) {
                    spec = spec.copy(qualitySelectionExplicit = true)
                    return@setSingleChoiceItems
                }
                switchConversion(height)
            }.setNegativeButton("취소", null).show()
        if (television) dialog.window?.setLayout(dp(360), WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private fun switchConversion(height: Int?) {
        val active = player ?: return
        if (refreshing || conversionLoading || navigationLoading || exiting) return
        val wasPlaying = gestures.playWhenReadyBeforeSeek ?: active.playWhenReady
        val retainedSeek = gestures.cancelSeekGesture()
        retainedSeek?.let { lastPosition = it; pendingSeek = it }
        capturePosition()
        val snapshot = ConversionRestore(specWithCurrentSourceAudioCodec(), lastPosition, wasPlaying,
            spec.subtitles.firstOrNull { it.id == (embeddedServerSubtitleId ?: externalSubtitleId) },
            selectedTrackPreference(C.TRACK_TYPE_AUDIO),
            if (subtitlesEnabled && externalSubtitleId == null && embeddedServerSubtitleId == null && localSubtitleActiveId == null)
                selectedTrackPreference(C.TRACK_TYPE_TEXT) else null,
            if (spec.isServerConversion) spec.selectedAudioStreamIndex else active.selectedAudioStreamIndex() ?: spec.selectedAudioStreamIndex,
            lastDuration, subtitlesEnabled, subtitleManuallySelected, localSubtitleActiveId)
        settleWatchTime(false); enqueueProgress("paused")
        cancelCloudSourceLifecycle()
        refreshing = true; conversionLoading = true
        conversionResumeWhenVisible = snapshot.playing; resumeWhenVisible = snapshot.playing
        active.pause(); playerView.hideController(); hideLockControl(); updatePlaybackButtons()
        val loading = AlertDialog.Builder(this).setTitle("변환 (데이터 절약)")
            .setMessage("현재 시청 위치에서 ${height?.let { "${it}p" } ?: "원본 재생"}을 준비하고 있습니다…")
            .setNegativeButton("취소") { _, _ -> conversionJob?.cancel() }.create()
        loading.setOnCancelListener { conversionJob?.cancel() }
        loading.show()
        conversionJob = scope.launch {
            var replaced = false
            try {
                val refreshed = client.convertPlayback(snapshot.spec, height, snapshot.position, snapshot.audioIndex).also(::rememberHlsTransport)
                    .copy(qualitySelectionExplicit = true)
                if (exiting || isDestroyed) return@launch
                conversionRestore = snapshot
                replaced = true
                refreshing = false
                applyConversionPlayback(refreshed, snapshot)
                handler.postDelayed(conversionTimeout, 45_000)
            } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (error: Exception) {
                if (!exiting && !isDestroyed) {
                    if (replaced) restoreConversion("변환 영상을 준비하지 못했습니다.")
                    else toast(conversionFailureMessage(error))
                }
            } finally {
                loading.dismiss()
                if (!replaced) {
                    refreshing = false; conversionLoading = false
                    if (!exiting && !isDestroyed && player === active) {
                        if (snapshot.spec.isHlsConversion) {
                            // The attempted create can invalidate the old session
                            // even when its response is canceled or lost.
                            conversionRestore = snapshot
                            restoreConversion("이전 변환 재생을 다시 연결합니다.")
                        } else {
                            if (retainedSeek != null) { pendingSeek = null; active.seekTo(snapshot.position) }
                            active.playWhenReady = snapshot.playing && visible; resumeWhenVisible = snapshot.playing
                            startCloudSourceLifecycle()
                        }
                    }
                }
                if (!refreshing) conversionResumeWhenVisible = null
                if (!isDestroyed) updatePlaybackButtons()
                retireUnusedHlsTransports()
            }
        }
    }

    private fun applyConversionPlayback(refreshed: PlaybackSpec, previous: ConversionRestore) {
        val sameSource = subtitlePlaybackContentKey(refreshed) == subtitlePlaybackContentKey(previous.spec)
        if (!sameSource || !refreshed.isServerConversion || refreshed.partId != previous.spec.partId)
            convertedSubtitleLoad.clear()
        subtitlePolicyContentKey = subtitlePlaybackContentKey(refreshed)
        if (!sameSource) {
            subtitleOriginAttemptedKey = null
            subtitleDefaultAudioLanguage = null; subtitleAudioDefaultOff = false
            subtitleAutomaticRestoreRevision = null
        }
        subtitlesEnabled = if (sameSource) previous.subtitleEnabled else seriesSubtitles.enabled(refreshed)
        subtitleManuallySelected = sameSource && previous.subtitleManual
        restoredLocalSubtitleId = previous.localSubtitle.takeIf { sameSource && subtitlesEnabled }
        clearExternalSubtitle(); externalSubtitleId = null
        val carryText = sameSource || seriesSubtitles.sameSeries(previous.spec, refreshed)
        val previousSubtitle = previous.subtitle.takeIf { carryText }
        val previousText = previous.text.takeIf { carryText }
        deferredSubtitlePreference = previousSubtitle.takeIf { subtitlesEnabled && refreshed.subtitlesPending }
        val samePart = sameSource && previous.spec.itemId == refreshed.itemId &&
            previous.spec.viewItemId == refreshed.viewItemId && refreshed.partId > 0
        deferredSamePart = samePart && refreshed.subtitlesPending
        deferredConvertedText = previousText.takeIf {
            subtitlesEnabled && refreshed.isServerConversion && refreshed.subtitlesPending && restoredLocalSubtitleId == null
        }
        val nativeText = previousText.takeIf { subtitlesEnabled && !refreshed.isServerConversion && restoredLocalSubtitleId == null }
        val preferredText = previousSubtitle ?: previousText?.let { preference ->
            matchingPlaybackTrack(preference, refreshed.subtitles.map { PlaybackTrackPreference(it.language, it.title ?: it.label) })
                ?.let(refreshed.subtitles::get)
        }
        val subtitle = when {
            !subtitlesEnabled || nativeText != null || restoredLocalSubtitleId != null -> null
            refreshed.isServerConversion -> convertedSubtitleSelection(
                refreshed, previousSubtitle, previousText, samePart, subtitleManuallySelected)
            else -> replacementSubtitle(preferredText, refreshed.subtitles) ?: preferredSubtitle(refreshed)
        }
        spec = refreshed.copy(resumeMs = previous.position)
        lastDuration = maxOf(0L, refreshed.durationMs, if (sameSource) previous.duration else 0L)
        updatePlaybackHeading()
        externalSubtitleId = subtitle?.takeUnless { it.isEmbedded }?.id
        embeddedServerSubtitleId = subtitle?.takeIf { it.isEmbedded }?.id
        pendingAudioPreference = previous.audio; pendingTextPreference = nativeText
        lastPosition = previous.position; pendingSeek = null; watchedMs = 0
        updatePlaybackButtons()
        preparePlayback(previous.playing)
    }

    private fun restoreConversion(reason: String) {
        val previous = conversionRestore ?: return
        conversionRestore = null
        handler.removeCallbacks(conversionTimeout)
        if (exiting || isDestroyed) return
        if (continuousPrevious != null) {
            // The old item has already ended: never reopen its tail on auto-next failure.
            val retry = retryEpisodeStart
            if (retry != null && continuousPrevious === previous && previous.spec.sourceItem?.type == "episode") {
                // Keep the original completion receipt. The failed player belongs to
                // the next episode and must not report progress against the old one.
                handler.removeCallbacks(ticker)
                prepared = false
                releasePlayer()
                spec = previous.spec
                lastPosition = previous.duration
                lastDuration = previous.duration
                completed = true
                refreshing = true
                conversionLoading = false
                handler.post {
                    if (!exiting && !isDestroyed && continuousPrevious === previous && retryEpisodeStart === retry) retry()
                }
                return
            }
            continuousPrevious = null
            spec = previous.spec; lastPosition = previous.duration; lastDuration = previous.duration
            completed = true; refreshing = false; conversionLoading = false
            toast("다음 회차를 재생하지 못했습니다.")
            finishCompletedPlaybackNow(alreadyQueued = true)
            return
        }
        refreshing = true; conversionLoading = true
        conversionResumeWhenVisible = previous.playing
        releasePlayer()
        // A ticket may have expired while the encoder was starting. Renew the old
        // transport once, keeping its original source position and selected tracks.
        showError("$reason\n이전 재생 방식으로 돌아가고 있습니다…")
        conversionJob = scope.launch {
            try {
                val restored = client.renewPlayback(previous.spec, previous.position, previous.audioIndex).also(::rememberHlsTransport)
                if (exiting || isDestroyed) return@launch
                refreshing = false
                applyConversionPlayback(restored, previous)
                toast("이전 재생 방식으로 돌아왔습니다.")
            } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (_: Exception) {
                spec = previous.spec; lastPosition = previous.position; lastDuration = previous.duration
                subtitlePolicyContentKey = subtitlePlaybackContentKey(spec)
                subtitlesEnabled = previous.subtitleEnabled; subtitleManuallySelected = previous.subtitleManual
                restoredLocalSubtitleId = previous.localSubtitle.takeIf { subtitlesEnabled }
                updatePlaybackHeading()
                clearExternalSubtitle()
                externalSubtitleId = previous.subtitle?.takeUnless { it.isEmbedded }?.id
                embeddedServerSubtitleId = previous.subtitle?.takeIf { it.isEmbedded }?.id
                pendingAudioPreference = previous.audio; pendingTextPreference = previous.text
                if (!exiting && !isDestroyed) showError("$reason\n이전 재생 방식을 다시 불러오지 못했습니다. 서버 연결을 확인한 뒤 다시 재생해 주세요.")
            } finally {
                refreshing = false; conversionLoading = false; conversionResumeWhenVisible = null
                if (!isDestroyed) updatePlaybackButtons()
                retireUnusedHlsTransports()
            }
        }
    }

    private fun conversionFailureMessage(error: Exception): String = when ((error as? ApiException)?.status) {
        401 -> "로그인이 만료되었습니다. 서버에 다시 로그인해 주세요."
        403 -> "서버에서 영상 변환이 허용되지 않습니다. 기존 재생을 유지합니다."
        503 -> "서버의 영상 변환 기능을 사용할 수 없습니다. 기존 재생을 유지합니다."
        else -> "변환을 시작하지 못했습니다. 기존 재생을 유지합니다."
    }

    private fun ensureColorContent() {
        if (!::spec.isInitialized) return
        val key = subtitlePlaybackContentKey(spec)
        if (colorContentKey == key) return
        stopColorSampler()
        colorContentKey = key
        colorDeviceBypassedKey = null
        colorProgress = null
        videoColorAdjustment = VideoColorAdjustment()
    }

    /** Per-video analysis changes the existing native/matrix EQ only once, after all samples. */
    private fun renderPictureSettings(): PictureSettings {
        ensureColorContent()
        val exo = player as? ExoPlayer
        val unsupportedExo = enginePreferenceForContent == PlaybackEnginePreference.EXO &&
            (exo == null || !exoColorMatchingSdr(exo))
        val adjustment = if (colorSettings.autoLevel > 0 && !unsupportedExo) videoColorAdjustment else VideoColorAdjustment()
        return pictureSettings.copy(
            brightness = pictureSettings.brightness + adjustment.brightness,
            contrast = pictureSettings.contrast + adjustment.contrast,
            saturation = pictureSettings.saturation + adjustment.saturation,
            deviceColor = if (unsupportedExo || colorDeviceBypassedKey == colorContentKey) DeviceColorCalibration()
                else colorSettings.effectiveDevice(),
            // Keep the request visible to the existing HDR bypass even after masking its values.
            colorMatching = colorSettings.autoLevel > 0 || (unsupportedExo && !colorSettings.effectiveDevice().isNeutral),
        ).normalized()
    }

    private fun colorSettingsLabel(): String = listOfNotNull(
        when (colorSettings.autoLevel) { 1 -> "영상별 약하게"; 2 -> "영상별 표준"; else -> null },
        "기기 맞춤".takeIf { colorSettings.deviceEnabled },
    ).joinToString(" · ").ifEmpty { "끔" }

    private fun exoColorMatchingSdr(active: ExoPlayer): Boolean {
        if (exoPictureUnsupportedReason(active.currentTracks) != null) return false
        val format = active.videoFormat ?: active.currentTracks.groups.firstNotNullOfOrNull { group ->
            if (group.type != C.TRACK_TYPE_VIDEO) null else (0 until group.length).firstNotNullOfOrNull { index ->
                if (group.isTrackSelected(index)) group.getTrackFormat(index) else null
            }
        } ?: return false
        val color = format.colorInfo ?: return false
        return color.colorTransfer == C.COLOR_TRANSFER_SDR && color.colorSpace in setOf(C.COLOR_SPACE_BT709, C.COLOR_SPACE_BT601)
    }

    private fun colorSupportNote(): String? = when (val active = player) {
        is MpvPlayer -> active.colorMatchingSupportNote()
        is ExoPlayer -> when {
            exoPictureEffectsBypassed(subtitlePlaybackContentKey(spec), exoPictureBypassContent) ->
                "이 영상은 보정 없이 원래 색상으로 재생 중입니다."
            exoMidtones?.canEditHdr == true -> "HDR은 영상 보정에서 조절할 수 있습니다. 색감 맞춤은 SDR 영상에 적용됩니다."
            exoPictureUnsupportedReason(active.currentTracks) != null -> "HDR·Dolby Vision·보호된 영상은 원래 색상으로 재생합니다."
            active.videoFormat?.colorInfo?.colorSpace == C.COLOR_SPACE_BT2020 -> "광색역 영상은 원래 색상으로 재생합니다."
            active.videoFormat == null || !playbackFirstFrameReported -> "영상 출력 후 색감 정보를 확인합니다."
            !exoColorMatchingSdr(active) -> "SDR 색상 정보가 확인된 영상에서 색감 맞춤을 적용합니다."
            else -> null
        }
        else -> "영상이 재생되면 색감을 확인합니다."
    }

    private fun colorEditTarget(): PictureEditTarget {
        val target = pictureEditTarget()
        if (target != PictureEditTarget()) return target
        // Do not tear down a slider during the first Exo effect attachment.
        if (!prepared || !playbackFirstFrameReported || exoPictureRestartPending != null) return target
        return PictureEditTarget(unavailable = colorSupportNote())
    }

    private fun colorStatusNote(): String {
        colorSupportNote()?.let { return it }
        if (colorDeviceBypassedKey != null && colorDeviceBypassedKey == colorContentKey && colorSettings.deviceEnabled)
            return "현재 영상에서는 기기 보정을 적용할 수 없습니다."
        if (colorSettings.autoLevel == 0) return "영상별 자동 맞춤 꺼짐 · 기기 보정은 별도로 적용됩니다."
        val progress = colorProgress
        return when {
            progress?.insufficient == true -> "분석할 장면이 부족합니다. 다른 장면에서 다시 맞춰 주세요."
            progress?.complete == true -> {
                fun signed(n: Int) = if (n > 0) "+$n" else n.toString()
                "맞춤 완료 · 밝기 ${signed(videoColorAdjustment.brightness)} · 채도 ${signed(videoColorAdjustment.saturation)}"
            }
            player?.isPlaying != true -> "영상을 재생하면 자동 분석을 시작합니다."
            else -> "영상 색감 분석 중 · ${progress?.acceptedSamples ?: 0}/3"
        }
    }

    private fun showColorConsistency() {
        if (exiting || isFinishing || isDestroyed) return
        dismissPictureSettings()
        dismissColorConsistency()
        ensureColorContent()
        playerView.hideController()
        hideLockControl()
        hideSegmentActions()
        var edited = false
        colorDialog = ColorConsistencyDialog(this, television, current = { colorSettings }, onApply = { next ->
            val normalized = next.normalized()
            if (!exiting && !isDestroyed && normalized != colorSettings && colorEditTarget() == PictureEditTarget()) {
                val levelChanged = normalized.autoLevel != colorSettings.autoLevel
                stopColorSampler()
                colorSettings = normalized
                edited = true
                pendingColorSave = true
                handler.removeCallbacks(savePictureEdits)
                handler.postDelayed(savePictureEdits, 250L)
                if (levelChanged) {
                    // Compare strengths from exactly the same frames, including after switching off.
                    val levels = colorProgress?.levels
                    videoColorAdjustment = levels?.forLevel(normalized.autoLevel) ?: VideoColorAdjustment()
                    colorProgress = colorProgress?.takeIf { levels != null }?.copy(adjustment = videoColorAdjustment)
                }
                applyPictureToPlayer()
            }
        }, onReanalyze = {
            if (colorSettings.autoLevel > 0 && !exiting && !isDestroyed) {
                stopColorSampler()
                colorProgress = null
                videoColorAdjustment = VideoColorAdjustment()
                applyPictureToPlayer()
                syncColorMatching()
            }
        }, statusNote = ::colorStatusNote, output = ::colorEditTarget, onOpenHdr = ::showPictureSettings,
            onClosed = { closed ->
                if (colorDialog === closed) {
                    colorDialog = null
                    flushPictureSave()
                    if (edited && visible && !exiting && !isDestroyed && player is ExoPlayer) applyPictureToPlayer()
                }
            }).also { it.show() }
        colorSampler?.previewNow()
        syncColorMatching()
    }

    private fun dismissColorConsistency() {
        val dialog = colorDialog
        colorDialog = null
        if (pendingColorSave) flushPictureSave()
        dialog?.dismiss()
    }

    private fun stopColorSampler() {
        colorSampler?.stop()
        colorSampler = null
        colorSamplerOwner = null
        if (colorProgress?.complete != true) colorProgress = null
    }

    /** PixelCopy reads the video SurfaceView, never the dialog or reference chart. */
    private fun readyForColorSample(active: Player): Boolean {
        if (player !== active || !visible || exiting || isDestroyed || !prepared || !playbackFirstFrameReported ||
            !active.isPlaying || pendingColorSave || refreshing || conversionLoading || navigationLoading ||
            gestures.isSeekGestureActive || remoteSeek != null || pictureDialog?.dialog?.isShowing == true ||
            colorSupportNote() != null) return false
        return when (active) {
            is MpvPlayer -> active.colorMatchingReady()
            is ExoPlayer -> exoPictureOwner === active && exoPictureEffect != null && exoPictureRestartPending == null &&
                exoMidtones?.active != true && exoMidtones?.direct != true
            else -> false
        }
    }

    private fun syncColorMatching() {
        if (!::spec.isInitialized || !::playerView.isInitialized) return
        ensureColorContent()
        val active = player
        if (colorSettings.autoLevel == 0 || colorProgress?.complete == true ||
            active == null || !readyForColorSample(active)) {
            if (colorSampler != null) stopColorSampler()
            return
        }
        if (colorSampler != null && colorSamplerOwner === active) return
        stopColorSampler()
        val key = colorContentKey
        val settings = colorSettings
        val device = if (colorDeviceBypassedKey == key) DeviceColorCalibration() else settings.effectiveDevice()
        fun stillEligible() = colorContentKey == key && colorSettings == settings && readyForColorSample(active)
        lateinit var sampler: VideoColorSampler
        sampler = VideoColorSampler(handler, settings.autoLevel, device,
            surface = { playerView.videoSurfaceView as? android.view.SurfaceView },
            canSample = ::stillEligible,
            onProgress = { progress ->
                if (colorSampler === sampler) {
                    // An async copy may outlive a seek, format switch or the last slider move.
                    if (!stillEligible()) stopColorSampler()
                    else {
                        colorProgress = progress
                        if (progress.complete) {
                            videoColorAdjustment = progress.adjustment
                            stopColorSampler()
                            applyPictureToPlayer()
                        }
                        colorDialog?.refreshStatus()
                    }
                }
            })
        colorSampler = sampler
        colorSamplerOwner = active
        sampler.start(preview = colorDialog?.dialog?.isShowing == true)
    }

    private fun pictureSettingsLabel(): String {
        val color = if (pictureSettings.isNeutral) "기본" else "사용자 조절"
        return listOfNotNull(color,
            pictureSettings.libraryShaderId?.let { BundledShaderCatalog.from(this).find(it)?.label },
            if (pictureSettings.darkNoise != 0) "어두운 화면 노이즈 감소" else null).joinToString(" · ")
    }

    private fun pictureEditTarget(): PictureEditTarget {
        fun displayOnly() = PictureEditTarget(displayOnly = true, unavailable =
            "현재 출력은 재생 창의 밝기만 조절합니다. TV에서는 기기 화면 설정을 이용하세요.")
        return when (val active = player) {
            is MpvPlayer -> when {
                active.blocksPictureControls() -> displayOnly()
                active.supportsHdrPicture() -> PictureEditTarget(active.automaticHdrMidtones, hdr = true)
                active.manualSdrBlocked -> displayOnly()
                else -> PictureEditTarget()
            }
            is ExoPlayer -> {
                val route = exoMidtones
                val tracks = active.currentTracks
                val reason = exoPictureUnsupportedReason(tracks)
                when {
                    reason == ExoPictureUnsupportedReason.DRM -> displayOnly()
                    exoPictureEffectsBypassed(subtitlePlaybackContentKey(spec), exoPictureBypassContent) ->
                        displayOnly()
                    route?.canEditHdr == true && exoHdrPictureSupported(tracks) ->
                        PictureEditTarget(route.automaticHdrMidtones, hdr = true)
                    reason != null || route?.active == true -> displayOnly()
                    else -> PictureEditTarget()
                }
            }
            else -> PictureEditTarget(unavailable = "영상이 준비되면 조절할 수 있습니다.")
        }
    }

    private fun applyHdrPicture(value: PictureSettings) {
        if (exiting || isDestroyed || !pictureEditTarget().hdr) return
        hdrPictureSettings = value.hdrControls()
        queuePictureSave(hdr = true)
        when (val active = player) {
            is MpvPlayer -> active.setPictureSettings(renderPictureSettings(), hdrPictureSettings)
            is ExoPlayer -> {
                val route = exoMidtones ?: return
                route.setPictureSettings(hdrPictureSettings)
                // An unadjusted HLG or compatible Dolby Vision stream keeps its direct output.
                // Only crossing that boundary requires a new sink. All other edits are uniforms.
                cancelHdrSliderRestart()
                if (route.manualOnly && route.active == hdrPictureSettings.isNeutral) {
                    // Wait for a pause in the drag. Do not postpone an error recovery or seek.
                    val restart = Runnable {
                        hdrSliderRestart = null
                        if (player === active && exoMidtones === route && !exiting && !isDestroyed &&
                            route.canEditHdr && route.active == hdrPictureSettings.isNeutral &&
                            exoHdrPictureSupported(active.currentTracks)) scheduleExoPictureRestart(active)
                    }
                    hdrSliderRestart = restart
                    handler.postDelayed(restart, 200L)
                } else if (route.active) requestExoPictureRedraw(active)
            }
        }
    }

    // Only persistence waits for the end of a burst. Each preview reaches the player now.
    private fun queuePictureSave(hdr: Boolean) {
        if (hdr) pendingHdrSave = true else pendingSdrSave = true
        handler.removeCallbacks(savePictureEdits)
        handler.postDelayed(savePictureEdits, 250L)
    }

    private fun flushPictureSave() {
        handler.removeCallbacks(savePictureEdits)
        savePictureEdits.run()
    }

    private fun showPictureSettings() {
        if (exiting || isFinishing || isDestroyed) return
        dismissColorConsistency()
        stopColorSampler()
        dismissPictureSettings()
        playerView.hideController()
        hideLockControl()
        hideSegmentActions()
        var sdrEdited = false
        pictureDialog = PictureSettingsDialog(this, television, current = { pictureSettings },
            onApply = { value ->
                if (!exiting && !isDestroyed && pictureEditTarget() == PictureEditTarget()) {
                    val wasSpatial = pictureSettings.hasSpatialEffects
                    pictureSettings = value.normalized()
                    sdrEdited = true
                    queuePictureSave(hdr = false)
                    applyPictureToPlayer()
                    if (wasSpatial != pictureSettings.hasSpatialEffects) {
                        player?.let { updateSpatialLoad(it, force = true) }
                    }
                }
            }, supportNote = {
                when {
                    spatialLoad?.mode == SpatialLoadMode.LIGHT ->
                        "선명도와 노이즈 감소를 가볍게 처리합니다."
                    spatialLoad?.mode == SpatialLoadMode.BYPASS ->
                        "프레임 누락으로 선명도와 노이즈 감소를 잠시 중단했습니다."
                    television -> "위아래로 항목 이동 · 좌우로 조절"
                    else -> null
                }
            }, output = ::pictureEditTarget, hdrAmount = { hdrMidtonePercent },
            hdrCurrent = { hdrPictureSettings }, onHdrApply = ::applyHdrPicture,
            onHdrChange = { percent ->
                if (!exiting && !isDestroyed && pictureEditTarget().automatic != null) {
                    hdrMidtonePercent = percent
                    queuePictureSave(hdr = true)
                    when (val active = player) {
                        is MpvPlayer -> active.setHdrMidtonePercent(percent)
                        is ExoPlayer -> {
                            exoMidtones?.setHdrMidtonePercent(percent)
                            requestExoPictureRedraw(active)
                        }
                    }
                }
            }, onClosed = { closed ->
                if (pictureDialog === closed) {
                    pictureDialog = null
                    flushPictureSave()
                    if (sdrEdited && visible && !exiting && !isDestroyed && player is ExoPlayer) {
                        applyPictureToPlayer()
                    }
                }
            }).also { it.show() }
    }

    private fun dismissPictureSettings() {
        val dialog = pictureDialog
        pictureDialog = null
        flushPictureSave()
        dialog?.dismiss()
    }

    private fun applyPictureToPlayer() {
        when (val active = player) {
            is MpvPlayer -> active.setPictureSettings(renderPictureSettings(), hdrPictureSettings)
            is ExoPlayer -> {
                if (exoMidtones?.canEditHdr == true) return
                val contentKey = subtitlePlaybackContentKey(spec)
                if (exoPictureEffectsBypassed(contentKey, exoPictureBypassContent)) return
                val unsupported = exoPictureUnsupportedReason(active.currentTracks)
                if (shouldCheckExoPictureRoute(renderPictureSettings(), unsupported,
                        contentKey, exoPictureBypassContent) &&
                    handleUnsupportedExoPicture(active)) return
                // The route check may have bypassed HDR without an installed effect to restart.
                if (exoPictureEffectsBypassed(contentKey, exoPictureBypassContent)) return
                val renderSettings = renderPictureSettings()
                val outputSize = exoQualityTargetSize(active)
                val installedPlan = if (exoPictureOwner === active) exoPicturePlan else ExoPictureGraphPlan.NONE
                val installedGraph = ExoPictureGraphIdentity(installedPlan,
                    exoQualityEffect?.mode.takeIf { exoPictureOwner === active },
                    exoQualityEffect?.graphOutputSize.takeIf { exoPictureOwner === active })
                val desiredGraph = exoPreviewGraph(installedGraph, renderSettings, outputSize,
                    editingSdr = editingSdrPicture(unsupported))
                val desiredPlan = desiredGraph.plan
                if (desiredGraph != installedGraph) {
                    if (!exoPictureGraphRequiresRestart(installedGraph, desiredGraph)) {
                        // Existing color/noise-only graphs retain their live update behavior.
                        val pipeline = ExoPicturePipeline(renderSettings, desiredPlan, outputSize)
                        pipeline.noise?.setSpatialLoadMode(spatialLoad?.mode ?: SpatialLoadMode.FULL)
                        try { active.setVideoEffects(pipeline.effects) }
                        catch (_: Exception) { handleExoPictureFailure(active); return }
                        exoPictureEffect = pipeline.color; exoNoiseEffect = pipeline.noise
                        exoQualityEffect = pipeline.quality
                        exoPicturePlan = pipeline.plan
                    } else {
                        // Quality pass replacement can stall Media3's paused stream handoff.
                        // Reuse the established Exo restart that restores position and track state.
                        exoPictureRedraw?.let(handler::removeCallbacks); exoPictureRedraw = null
                        scheduleExoPictureRestart(active, debounce = true)
                        return
                    }
                }
                val effect = exoPictureEffect.takeIf { exoPictureOwner === active } ?: return
                effect.update(renderSettings)
                exoNoiseEffect?.update(renderSettings)
                requestExoPictureRedraw(active)
            }
        }
    }

    private fun livePictureEditorOpen(): Boolean =
        pictureDialog?.dialog?.isShowing == true || colorDialog?.dialog?.isShowing == true

    private fun editingSdrPicture(unsupported: ExoPictureUnsupportedReason?): Boolean =
        livePictureEditorOpen() && unsupported == null &&
            exoMidtones?.direct != true && exoMidtones?.active != true

    // Playing video already picks up edits on its next frame. For paused video, coalesce
    // repeated input without postponing the deadline until the user releases the slider.
    private fun requestExoPictureRedraw(active: ExoPlayer) {
        if (player !== active || exiting || isDestroyed) return
        if (exoMidtones?.active == true) syncExoMidtoneRoute(active)
        if (exoPictureOwner !== active || exoPictureRestartPending === active) return
        val delay = exoPausedRedrawDelay(prepared && active.playbackState == Player.STATE_READY,
            active.playWhenReady, exoPictureRedraw != null, livePictureEditorOpen()) ?: return
        val redraw = Runnable {
            exoPictureRedraw = null
            if (player === active && exoPictureOwner === active && !exiting && !isDestroyed &&
                active.playbackState == Player.STATE_READY && !active.playWhenReady &&
                exoPictureRestartPending !== active) {
                active.setVideoEffects(androidx.media3.common.VideoFrameProcessor.REDRAW)
            }
        }
        exoPictureRedraw = redraw
        handler.postDelayed(redraw, delay)
    }

    private fun exoQualityTargetSize(active: ExoPlayer? = null): Pair<Int, Int> {
        val surface = playerView.videoSurfaceView as? android.view.SurfaceView
        val frame = surface?.holder?.takeIf { it.surface.isValid }?.surfaceFrame
        val metrics = resources.displayMetrics
        val target = exoAndroidQualityOutputTarget(frame?.width() ?: 0, frame?.height() ?: 0,
            surface?.width ?: playerView.width, surface?.height ?: playerView.height,
            metrics.widthPixels, metrics.heightPixels)
        val quality = exoQualityEffect?.takeIf {
            active != null && exoPictureOwner === active && it.mode == AndroidQualityMode.UPSCALE
        } ?: return target
        if (quality.updateOutputTargetIfEquivalent(target)) return target
        // Wait for the first configured frame before reacting to startup layout changes.
        return if (!quality.hasConfiguredInput && !playbackFirstFrameReported) quality.outputSize else target
    }

    /** Only a change in fitted output pixels needs a debounced, state-preserving Exo restart. */
    private fun refreshExoQualityTarget() {
        val active = player as? ExoPlayer ?: return
        val quality = exoQualityEffect?.takeIf { exoPictureOwner === active && it.mode == AndroidQualityMode.UPSCALE } ?: return
        if (exiting || isDestroyed) return
        val target = exoQualityTargetSize(active)
        if (quality.outputSize != target) applyPictureToPlayer()
    }

    private fun handleUnsupportedExoPicture(active: ExoPlayer): Boolean {
        val reason = exoPictureUnsupportedReason(active.currentTracks) ?: return false
        if (exoMidtones?.canEditHdr == true && exoHdrPictureSupported(active.currentTracks)) return false
        val key = subtitlePlaybackContentKey(spec)
        if (exoPictureBypassContent != key) {
            exoPictureBypassContent = key
            toast(when (reason) {
                ExoPictureUnsupportedReason.DRM -> "보호된 영상은 재생 창 밝기만 조절할 수 있습니다."
                ExoPictureUnsupportedReason.DOLBY_VISION -> "이 Dolby Vision 출력은 재생 창 밝기만 조절할 수 있습니다."
                ExoPictureUnsupportedReason.HDR -> "이 HDR 출력은 재생 창 밝기만 조절할 수 있습니다."
            })
        }
        if (exoPictureOwner === active) scheduleExoPictureRestart(active)
        return exoPictureOwner === active
    }

    private fun handleExoPictureFailure(active: ExoPlayer) {
        if (player !== active || exiting || isDestroyed) return
        if (!retryExoWithoutPictureEffects(active)) fallbackFromExo(active)
    }

    /** Keep the original engine when a GPU effect fails. The bypass is scoped to one content key. */
    private fun retryExoWithoutPictureEffects(active: ExoPlayer): Boolean {
        if (player !== active || exoPictureOwner !== active || exiting || isDestroyed || refreshing ||
            navigationLoading || conversionLoading || closeLockedSpoilerPlayback()) return false
        val key = subtitlePlaybackContentKey(spec)
        if (exoPictureRestartPending === active && exoPictureBypassContent == key) return true
        if (!mayRetryExoWithoutPictureEffects(true, key, exoPictureBypassContent)) return false
        exoPictureBypassContent = key
        toast("이 영상은 보정 없이 재생합니다.")
        scheduleExoPictureRestart(active)
        return true
    }

    private fun scheduleExoPictureRestart(active: ExoPlayer, debounce: Boolean = false) {
        if (exoPictureRestartPending === active) return
        exoPictureRestartPending = active
        val restart = Runnable {
            if (player !== active || exoPictureRestartPending !== active) return@Runnable
            exoPictureRestartPending = null; exoPictureRestart = null
            if (exiting || isDestroyed || refreshing || navigationLoading || conversionLoading ||
                closeLockedSpoilerPlayback()) return@Runnable
            val installedPlan = if (exoPictureOwner === active) exoPicturePlan else ExoPictureGraphPlan.NONE
            val installedGraph = ExoPictureGraphIdentity(installedPlan,
                exoQualityEffect?.mode.takeIf { exoPictureOwner === active },
                exoQualityEffect?.graphOutputSize.takeIf { exoPictureOwner === active })
            val bypassed = exoPictureEffectsBypassed(subtitlePlaybackContentKey(spec), exoPictureBypassContent)
            val hdr = exoMidtones
            val desiredGraph = if (!bypassed && hdr?.canEditHdr == true && exoHdrPictureSupported(active.currentTracks)) {
                val plan = if (hdr.manualOnly && hdrPictureSettings.isNeutral) ExoPictureGraphPlan.NONE
                    else ExoPictureGraphPlan.HDR_MIDTONES
                ExoPictureGraphIdentity(plan, null)
            } else exoPreviewGraph(installedGraph, renderPictureSettings(), exoQualityTargetSize(active),
                editingSdr = editingSdrPicture(exoPictureUnsupportedReason(active.currentTracks)),
                bypassed = bypassed)
            // A quick toggle back to the installed mode needs no stream/decoder replacement.
            if (desiredGraph == installedGraph) {
                if (debounce) requestExoPictureRedraw(active)
                return@Runnable
            }
            val wasPlaying = gestures.playWhenReadyBeforeSeek ?: if (exoValidated && visible) active.playWhenReady else resumeWhenVisible
            lastPosition = gestures.cancelSeekGesture() ?: exoFallbackPosition(lastPosition,
                active.currentPosition, exoValidated, playbackFirstFrameReported)
            pendingSeek = null; finishRemoteSeeking()
            val savedManualIgnoreText = manualExoIgnoreText
            val savedEmbeddedOverlay = manualEmbeddedOverlay
            val manual = manualExoInUse
            val hadAudio = manualExoSourceHasAudio
            val liveSubrip = liveSubripIdentity?.let { LiveSubripHandoff(it, hadAudio, carriedSubripCue) }
            val header = headerExoInUse
            val chapterCarry = chapterCreditsEvidence.takeIf { chapterCreditsOwner === active }
            val pendingSubtitles = exoRestoreSubtitlePending || spec.subtitlesPending
            captureTrackPreferencesForReplacement()
            exoPictureTextRestore = if (!spec.isServerConversion && pendingTextPreference != null)
                active.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
                    (0 until group.length).filter(group::isTrackSelected).mapNotNull { group.getTrackFormat(it).id }
                }.singleOrNull()?.let { subtitlePlaybackContentKey(spec) to it } else null
            if (liveSubrip != null) { pendingTextPreference = null; exoPictureTextRestore = null }
            // A converter's zero-based stream and its source clock belong to one session.
            // Use the established source-position renewal instead of reopening that URL.
            if (spec.isServerConversion) {
                if (spec.isHlsConversion) requestHlsPosition(lastPosition, wasPlaying)
                else refreshTicketAndRestart(wasPlaying, lastPosition)
                return@Runnable
            }
            settleWatchTime(false)
            prepared = false
            releasePlayer()
            exoRestoreSubtitlePending = pendingSubtitles
            resumeWhenVisible = wasPlaying
            playbackFirstFrameReported = false
            diagnosticStartedAt = SystemClock.elapsedRealtime()
            startPreparedPlayer(null, true, chapterCarry, manualExo = manual,
                sourceHasAudio = hadAudio, headerExo = header, manualIgnoreText = savedManualIgnoreText,
                preparedEmbedded = savedEmbeddedOverlay, liveSubrip = liveSubrip)
        }
        exoPictureRestart = restart
        handler.postDelayed(restart, if (debounce) 150 else 0)
    }

    private fun watchExoPictureFirstFrame(active: ExoPlayer) {
        if (exoPictureOwner !== active || playbackFirstFrameReported || exoPictureFrameTimeout != null) return
        val check = Runnable {
            exoPictureFrameTimeout = null
            val surface = playerView.videoSurfaceView as? android.view.SurfaceView
            if (player === active && exoPictureOwner === active && visible && !exiting && !isDestroyed &&
                active.playbackState == Player.STATE_READY && !playbackFirstFrameReported &&
                (active.videoSize.width > 0 || exoPictureAspectRatio(active.currentTracks) != null) &&
                surface?.holder?.surface?.isValid == true) {
                if (!retryExoWithoutPictureEffects(active))
                    handleExoPictureFailure(active)
            }
        }
        exoPictureFrameTimeout = check
        handler.postDelayed(check, 8_000)
    }

    /** Reflect the playback-thread decision before evaluating surface ownership or retrying. */
    private fun syncExoMidtoneRoute(active: ExoPlayer) {
        val route = exoMidtones ?: return
        if (player !== active || (!route.active && !route.direct)) return
        exoPictureOwner = if (route.active) active else null
        exoPicturePlan = if (route.active) ExoPictureGraphPlan.HDR_MIDTONES else ExoPictureGraphPlan.NONE
        exoPictureEffect = null; exoNoiseEffect = null; exoQualityEffect = null
    }

    private fun applyExoPictureAspectRatio(active: ExoPlayer) {
        syncExoMidtoneRoute(active)
        if (player !== active || exoPictureOwner !== active) return
        // Media3 1.10.1 deliberately suppresses VideoSize events in its effects path.
        // These effects preserve aspect ratio without crop/rotation, so the source format supplies
        // the display ratio without changing Media3's first-frame/surface workaround.
        val aspect = active.videoFormat?.let(::exoPictureAspectRatio)
            ?: exoPictureAspectRatio(active.currentTracks) ?: return
        playerView.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
            ?.setAspectRatio(aspect)
        val surface = playerView.videoSurfaceView as? android.view.SurfaceView ?: return
        if (exoQualityOutputSurface !== surface) {
            exoQualityOutputSurface?.holder?.removeCallback(exoQualitySurfaceCallback)
            exoQualityOutputSurface = surface
            surface.holder.addCallback(exoQualitySurfaceCallback)
        }
        val rebinder = exoPictureSurfaceRebinder ?: CorrectedExoSurfaceRebinder(surface, active) {
            player === active && exoPictureOwner === active && !exiting && !isDestroyed
        }.also { exoPictureSurfaceRebinder = it }
        rebinder.requestForCurrentLayout()
        handler.post {
            if (player === active && exoPictureOwner === active) refreshExoQualityTarget()
        }
    }

    private fun captureTrackPreferencesForReplacement() {
        pendingAudioPreference = selectedTrackPreference(C.TRACK_TYPE_AUDIO) ?: pendingAudioPreference
        pendingTextPreference = if (subtitlesEnabled && externalSubtitleId == null && embeddedServerSubtitleId == null && localSubtitleActiveId == null)
            selectedTrackPreference(C.TRACK_TYPE_TEXT) ?: pendingTextPreference else null
    }

    private fun restartPlaybackAtCurrentPosition(liveSubrip: LiveSubripHandoff? = null, playIntent: Boolean? = null) {
        val active = player
        val settled = playbackEngineSettled(mpvProbePending, active is ExoPlayer && !exoValidated)
        val wasPlaying = playIntent ?: gestures.playWhenReadyBeforeSeek ?: if (active != null && settled) active.playWhenReady else resumeWhenVisible
        val seekTarget = gestures.cancelSeekGesture() ?: pendingSeek
        finishRemoteSeeking()
        if (seekTarget != null) lastPosition = seekTarget.coerceAtLeast(0) else capturePosition()
        pendingSeek = null
        captureTrackPreferencesForReplacement()
        if (exoRestoreSubtitlePending && spec.subtitles.isEmpty()) spec = spec.copy(subtitlesPending = true)
        exoRestoreSubtitlePending = false
        settleWatchTime(false)
        // Server conversion streams have an origin; reopen them at this exact source position.
        if (spec.isServerConversion) {
            if (spec.isHlsConversion) requestHlsPosition(lastPosition, wasPlaying)
            else refreshTicketAndRestart(wasPlaying, lastPosition)
            return
        }
        preparePlayback(wasPlaying, if (seekTarget == null) liveSubrip else liveSubrip?.copy(cue = null))
    }

    private val resizeModes = listOf(AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM, AspectRatioFrameLayout.RESIZE_MODE_FILL)
    private val resizeLabels = arrayOf("화면 맞춤", "화면 채움", "화면 늘림")
    private data class ResizeChoice(val mode: Int, val scale: Float, val label: String)
    private val resizeChoices get() = resizeModes.mapIndexed { index, mode -> ResizeChoice(mode, 1f, resizeLabels[index]) } +
        listOf(ResizeChoice(AspectRatioFrameLayout.RESIZE_MODE_FIT, 1.1f, "확대 110%"),
            ResizeChoice(AspectRatioFrameLayout.RESIZE_MODE_FIT, 1.25f, "확대 125%"),
            ResizeChoice(AspectRatioFrameLayout.RESIZE_MODE_FIT, 1.5f, "확대 150%"))
    private fun resizeChoiceIndex() = resizeChoices.indexOfFirst { it.mode == resizeMode && it.scale == resizeScale }.coerceAtLeast(0)
    private fun resizeLabel() = resizeChoices[resizeChoiceIndex()].label
    private fun saveResizeMode() {
        getSharedPreferences("gsy_settings", MODE_PRIVATE).edit().putInt("resize_mode", resizeMode)
            .putFloat("resize_scale", resizeScale).apply()
    }
    private fun showResizeNotice() {
        resizeNotice?.cancel()
        resizeNotice = Toast.makeText(this, resizeLabel(), Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun applyMpvHostResize(fit: Boolean) {
        playerView.resizeMode = if (fit && resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIT && resizeScale == 1f)
            AspectRatioFrameLayout.RESIZE_MODE_FIT else AspectRatioFrameLayout.RESIZE_MODE_FILL
    }

    private fun applyResizeMode() {
        val exo = player is ExoPlayer
        // Media3 sizes Exo's video surface for fit/crop/stretch. Scale only that
        // surface for 110/125/150%, never the controls or the subtitle overlay.
        // SurfaceView scaling is synchronized on Android N+ (our minimum is O).
        if (exo) playerView.resizeMode = resizeMode
        else applyMpvHostResize((player as? MpvPlayer)?.wantsDirectHostFit == true)
        (player as? ExoPlayer)?.let(::applyExoPictureAspectRatio)
        playerView.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_content_frame)?.apply {
            // A zoomed video may extend into its former letterbox; the PlayerView
            // still clips it to the screen, while sibling captions remain unscaled.
            clipChildren = false
            clipToPadding = false
        }
        playerView.clipChildren = true
        playerView.videoSurfaceView?.apply {
            scaleX = if (exo) resizeScale else 1f
            scaleY = if (exo) resizeScale else 1f
        }
        // MPV owns its fit/crop/zoom inside a full-screen Surface. Clear any Exo
        // transform above before a fallback so native zoom is not applied twice.
        (player as? MpvPlayer)?.setVideoLayout(
            keepAspect = resizeMode != AspectRatioFrameLayout.RESIZE_MODE_FILL,
            crop = resizeMode == AspectRatioFrameLayout.RESIZE_MODE_ZOOM, zoom = resizeScale)
        val selected = resizeModes.indexOf(resizeMode)
        playerView.findViewById<ImageButton>(R.id.player_resize).apply {
            setImageResource(arrayOf(R.drawable.ic_player_fit, R.drawable.ic_player_zoom,
                R.drawable.ic_player_fill)[selected])
            contentDescription = resizeLabel()
            tooltipText = resizeLabel()
        }
    }

    private fun cycleResizeMode() {
        val choice = resizeChoices[(resizeChoiceIndex() + 1) % resizeChoices.size]
        resizeMode = choice.mode; resizeScale = choice.scale
        if (mpvProbePending) finishMpvProbe?.invoke()
        applyResizeMode()
        saveResizeMode()
        showResizeNotice()
    }

    private fun loadExternalSubtitle(track: SubtitleTrack) {
        if (!subtitlesEnabled || localSubtitleActiveId != null) return
        pendingEmbeddedSubtitle = null; embeddedServerSubtitleId = null; externalSubtitleId = track.id
        awaitingEmbeddedSubtitle = false
        subtitleJob?.cancel(); val revision = ++subtitleSelectionRevision
        subtitleTimeline = null; subtitleOverlayOwner = null; subtitleOverlay.subtitleText = ""
        val owner = currentSubtitleOverlayOwner()
        val source = spec
        val previewUrl = client.subtitlePreviewPlaylist(source, track)
        fun stillSelected() = revision == subtitleSelectionRevision && subtitlesEnabled && !exiting &&
            externalSubtitleId == track.id && owner == currentSubtitleOverlayOwner() && !closeLockedSpoilerPlayback()
        playerView.subtitleView?.visibility = View.GONE
        subtitleOverlay.visibility = if (subtitlesEnabled) View.VISIBLE else View.GONE
        subtitleJob = scope.launch {
            suspend fun extract(): SubtitleTimeline {
                val cues = subtitleLoader.load(track) {
                    !exiting && !isDestroyed && owner == currentSubtitleOverlayOwner() && !closeLockedSpoilerPlayback()
                }
                Log.i("ShyniFlixSubtitle", "downloaded id=${track.id} cues=${cues.size}")
                return withContext(Dispatchers.Default) { SubtitleTimeline(cues) }
            }
            val waiting = if (source.isServerConversion || track.isEmbedded) launch {
                delay(2_500)
                if (stillSelected() && subtitleTimeline == null && visible) toast("자막을 불러오는 중입니다.")
            } else null
            try {
                if (previewUrl != null) {
                    var confirmed = false
                    val streamed = subtitleLoader.streamHlsSubtitles(previewUrl, source.streamStartPositionMs,
                        positionMs = { player?.currentPosition ?: lastPosition }) { timeline ->
                        if (stillSelected() && spec.hlsSessionId == source.hlsSessionId) {
                            if (subtitleTimeline == null) Log.i("ShyniFlixSubtitle", "stage=subtitle_preview")
                            if (!confirmed && (player?.currentPosition ?: 0) - source.streamStartPositionMs > 45_000L) {
                                confirmed = true
                                Log.i("ShyniFlixSubtitle", "stage=subtitle_continuous")
                            }
                            subtitleTimeline = timeline
                            subtitleOverlayOwner = owner
                            updateSubtitleText()
                        }
                    }
                    if (streamed || !stillSelected() || spec.hlsSessionId != source.hlsSessionId) return@launch
                    Log.i("ShyniFlixSubtitle", "stage=subtitle_full_fallback")
                }
                val full = convertedSubtitleLoad.request(scope, owner, source, track, ::extract)
                val timeline = full?.await() ?: extract()
                if (stillSelected()) {
                    subtitleTimeline = timeline; subtitleOverlayOwner = owner; updateSubtitleText()
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (error: Exception) {
                if (stillSelected()) {
                    externalSubtitleId = null; clearExternalSubtitle()
                    if (player is ExoPlayer) {
                        externalSubtitleId = track.id
                        reportExoSubtitleUnavailable("선택한 자막을 불러오지 못했습니다. 자막 메뉴에서 다시 선택해 주세요.")
                    } else selectEmbeddedSubtitleFallback()
                    val failure = error as? SubtitleLoadException
                    Log.w("ShyniFlixSubtitle", "failed id=${track.id} source=${track.source} type=${error.javaClass.simpleName} status=${failure?.status} empty=${failure?.empty}")
                    toast(when {
                        failure?.status != null -> "자막 서버 오류 (HTTP ${failure.status})"
                        failure?.empty == true -> "자막 내용이 없습니다."
                        error is java.net.SocketTimeoutException -> "자막 응답 시간이 초과되었습니다."
                        error is javax.net.ssl.SSLException -> "자막 서버 보안 연결에 실패했습니다."
                        else -> "자막 연결에 실패했습니다."
                    })
                }
            } finally {
                waiting?.cancel()
            }
        }
    }

    private fun clearExternalSubtitle() {
        deferredConvertedText = null
        deferredSamePart = false
        exoSubtitleUnavailable = null
        recoveringSubripAfterSeek = false
        liveSubripIdentity = null
        carriedSubripCue = null
        if (player is ExoPlayer) manualEmbeddedOverlay = null
        pendingEmbeddedSubtitle = null; embeddedServerSubtitleId = null
        awaitingEmbeddedSubtitle = false
        subtitleJob?.cancel(); subtitleSelectionRevision++; subtitleTimeline = null; subtitleOverlayOwner = null
        subtitleOverlay.subtitleText = ""; subtitleOverlay.visibility = View.GONE
    }

    private fun selectServerSubtitle(track: SubtitleTrack) {
        val active = player ?: return
        subtitlesEnabled = true; clearExternalSubtitle()
        playerView.subtitleView?.setCues(emptyList())
        if (track.isEmbedded) {
            externalSubtitleId = null; embeddedServerSubtitleId = track.id; pendingEmbeddedSubtitle = track
            active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
                // MPV's native tracks are resolved after load. For a verified Exo
                // source, keep text enabled from prepare so early subtitle samples
                // are not discarded before Media3 publishes the track group.
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, active !is ExoPlayer || !exoEmbeddedSubtitle(track)).build()
            resolvePendingEmbeddedSubtitle()
        } else {
            externalSubtitleId = track.id
            active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            loadExternalSubtitle(track)
        }
    }

    /** Exo's real track list can arrive before the optional server subtitle list. */
    private fun resolveInitialExoSubtitle(active: Player) {
        if (active !is ExoPlayer || player !== active || active.playbackState != Player.STATE_READY ||
            exoNativeDefaultChecked || !subtitlesEnabled || subtitleManuallySelected ||
            externalSubtitleId != null || localSubtitleActiveId != null || embeddedServerSubtitleId != null ||
            pendingEmbeddedSubtitle != null || pendingTextPreference != null || liveSubripIdentity != null ||
            exoSubtitleUnavailable != null) return
        val text = active.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (text.isEmpty()) return
        exoNativeDefaultChecked = true
        if (text.any { group -> (0 until group.length).any { group.isTrackSelected(it) && group.isTrackSupported(it) } }) return
        selectEmbeddedSubtitleFallback()
    }

    private fun resolvePendingEmbeddedSubtitle() {
        if (!subtitlesEnabled || localSubtitleActiveId != null) { pendingEmbeddedSubtitle = null; return }
        val track = pendingEmbeddedSubtitle ?: return
        val active = player ?: return
        if (active.currentTracks.groups.isEmpty()) return
        val pairs = active.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { group -> (0 until group.length).map { group to it } }
        val options = pairs.map { (group, index) ->
            val format = group.getTrackFormat(index)
            EmbeddedSubtitleOption(group.isTrackSupported(index), format.language, format.label,
                originalMimeType = if (format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES) format.codecs else format.sampleMimeType,
                isDefault = format.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
                isForced = format.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
                isSdh = format.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND != 0)
        }
        val nativeId = track.streamIndex?.let(active::subtitleTrackIdForStreamIndex)
        val matched = nativeId?.let { id -> pairs.indexOfFirst { (group, index) ->
            group.getTrackFormat(index).id == id
        }.takeIf { it >= 0 } } ?: if (active is ExoPlayer) explicitEmbeddedSubtitleIndex(track, options)
        else embeddedSubtitleIndex(track, options)
        if (matched != null) {
            pendingEmbeddedSubtitle = null
            val (group, index) = pairs[matched]
            val format = group.getTrackFormat(index)
            Log.i("ShyniFlixSubtitle", "native id=${track.id} language=${format.language} mime=${format.sampleMimeType}")
            active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(index))).build()
            if (active is ExoPlayer) {
                matroskaSubripSeek?.select(active.currentTracks)
                recoveringSubripAfterSeek = true
            }
            renderEmbeddedCues(active.currentCues)
        } else if (active.playbackState == Player.STATE_READY) {
            pendingEmbeddedSubtitle = null
            Log.i("ShyniFlixSubtitle", "conversion id=${track.id} language=${track.language} native=${options.size} supported=${options.count { it.supported }}")
            loadExternalSubtitle(track)
        }
    }

    private fun renderEmbeddedCues(cues: androidx.media3.common.text.CueGroup) {
        if (::gestures.isInitialized && gestures.isSubtitleGestureActive) return
        val active = player ?: return
        val route = mpvSubtitleController.update(active, subtitlesEnabled, externalSubtitleId != null ||
            localSubtitleActiveId != null || manualEmbeddedOverlayActive(),
            cues.cues.any { it.text != null })
        val exoBitmap = active is ExoPlayer && subtitlesEnabled && externalSubtitleId == null &&
            localSubtitleActiveId == null && !manualEmbeddedOverlayActive() &&
            (route.showNative || cues.cues.any { it.bitmap != null })
        if (exoBitmap) {
            playerView.subtitleView?.apply { visibility = View.VISIBLE; setCues(cues.cues) }
            subtitleOverlay.visibility = View.GONE
            subtitleOverlay.subtitleText = ""
            return
        }
        // Bitmap subtitles are drawn by MPV on the video surface. Plain text
        // belongs to the exact Shyni Player horizontal/vertical Canvas renderer.
        playerView.subtitleView?.visibility = View.GONE
        subtitleOverlay.visibility = if (route.showOverlay) View.VISIBLE else View.GONE
        if (!route.showOverlay) subtitleOverlay.subtitleText = ""
        else if (externalSubtitleId == null && localSubtitleActiveId == null && !manualEmbeddedOverlayActive()) subtitleOverlay.subtitleText =
            cues.cues.mapNotNull { it.text?.toString() }.joinToString("\n\n")
        if (carriedSubripCue != null || recoveringSubripAfterSeek ||
            (active is ExoPlayer && matroskaSubripSeek?.hasSelectedSubrip == true)) updateSubtitleText()
    }

    private fun selectEmbeddedSubtitleFallback() {
        if (!subtitlesEnabled || localSubtitleActiveId != null) { awaitingEmbeddedSubtitle = false; return }
        val active = player ?: return
        awaitingEmbeddedSubtitle = active.currentTracks.groups.isEmpty()
        if (awaitingEmbeddedSubtitle) {
            active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
            return
        }
        val tracks = active.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { group -> (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it } }
        val selected = tracks.firstOrNull { (group, index) ->
            group.getTrackFormat(index).language?.lowercase(Locale.ROOT)?.substringBefore('-') in setOf("ko", "kor")
        } ?: tracks.firstOrNull { (group, index) ->
            group.getTrackFormat(index).selectionFlags and C.SELECTION_FLAG_DEFAULT != 0
        } ?: tracks.firstOrNull()
        if (selected == null && active is ExoPlayer &&
            (subtitleManuallySelected || active.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT } ||
                spec.subtitles.any { it.isEmbedded })) {
            reportExoSubtitleUnavailable()
            return
        }
        subtitlesEnabled = selected != null
        val parameters = active.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, selected == null)
        selected?.let { (group, index) -> parameters.addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(index))) }
        active.trackSelectionParameters = parameters.build()
        playerView.subtitleView?.visibility = if (selected != null) View.VISIBLE else View.GONE
        renderEmbeddedCues(active.currentCues)
    }

    private fun updateSubtitleText() {
        if (::gestures.isInitialized && gestures.isSubtitleGestureActive) return
        // A resumed or re-enabled native SRT cue can precede the current video
        // keyframe too. The source-owned cache is valid without a gesture flag.
        if (subtitlesEnabled && localSubtitleActiveId == null &&
            externalSubtitleId == null && !manualEmbeddedOverlayActive()) {
            val active = player
            if (active is ExoPlayer && matroskaSubripSeek?.hasSelectedSubrip == true && active.currentCues.cues.isEmpty()) {
                val recovered = matroskaSubripSeek?.textAt(active.currentPosition).orEmpty()
                subtitleOverlay.subtitleText = recovered
                if (recovered.isNotEmpty()) {
                    subtitleOverlay.visibility = View.VISIBLE
                    return
                }
            }
        }
        carriedSubripCue?.let { cue ->
            val active = player ?: return
            val pos = active.currentPosition
            if (active.currentCues.cues.any { it.text != null }) {
                carriedSubripCue = null
            } else if (pos >= cue.endMs || !subtitlesEnabled) {
                carriedSubripCue = null
                subtitleOverlay.subtitleText = ""
            } else if (pos >= cue.startMs) {
                subtitleOverlay.visibility = View.VISIBLE
                subtitleOverlay.subtitleText = cue.text
            } else {
                subtitleOverlay.subtitleText = ""
            }
        }
        if (subtitlesEnabled && (externalSubtitleId != null || localSubtitleActiveId != null || manualEmbeddedOverlayActive())) {
            val position = gestures.pendingSeekPositionMs ?: player?.currentPosition ?: lastPosition
            val timeline = if (localSubtitleActiveId != null) localSubtitleTimeline else subtitleTimeline
            val cueTime = subtitleSourceTimeMs(position, subtitleOffsetMs)
            if (timeline != null) subtitleOverlay.visibility = View.VISIBLE
            subtitleOverlay.subtitleText = if (cueTime == null) "" else timeline?.textAt(cueTime).orEmpty()
        }
    }

    private fun applySubtitleStyle() {
        subtitleAppearance = subtitleAppearance.copy(
            verticalSpacingPercent = normalizedVerticalSubtitleSpacingPercent(subtitleAppearance.verticalSpacingPercent))
        subtitleFont = PlexSubtitleFonts.normalizedKey(this, subtitleFont)
        val typeface = PlexSubtitleFonts.typeface(this, subtitleFont)
        subtitleOverlay.appearance = subtitleAppearance; subtitleOverlay.subtitleTypeface = typeface
        applyStudySecondaryStyle()
        playerView.subtitleView?.let { applyPlexSubtitleStyle(it, subtitleAppearance, typeface) }
        player?.let { renderEmbeddedCues(it.currentCues) }
        if (::gestures.isInitialized) updateSubtitleText()
        getSharedPreferences("gsy_settings", MODE_PRIVATE).edit().putString("subtitle_font", subtitleFont)
            .putInt("subtitle_size", subtitleAppearance.sizePercent).putInt("subtitle_x", subtitleAppearance.horizontalOffsetPercent)
            .putInt("subtitle_y", subtitleAppearance.verticalOffsetPercent).putBoolean("subtitle_vertical", subtitleAppearance.verticalWriting)
            .putInt("subtitle_vertical_spacing", subtitleAppearance.verticalSpacingPercent)
            .putString("subtitle_horizontal_alignment", subtitleAppearance.horizontalAlignment.name)
            .putString("subtitle_vertical_alignment", subtitleAppearance.verticalAlignment.name).apply()
    }

    private fun showSubtitleAlignment() {
        fun horizontalLabel(value: SubtitleHorizontalAlignment) = when (value) {
            SubtitleHorizontalAlignment.DEFAULT -> "기본"
            SubtitleHorizontalAlignment.LEFT -> "왼쪽"
            SubtitleHorizontalAlignment.CENTER -> "가운데"
            SubtitleHorizontalAlignment.RIGHT -> "오른쪽"
        }
        fun verticalLabel(value: SubtitleVerticalAlignment) = when (value) {
            SubtitleVerticalAlignment.DEFAULT -> "기본"
            SubtitleVerticalAlignment.TOP -> "위"
            SubtitleVerticalAlignment.CENTER -> "가운데"
            SubtitleVerticalAlignment.BOTTOM -> "아래"
        }
        AlertDialog.Builder(this).setTitle("자막 정렬")
            .setItems(arrayOf("가로 정렬 · ${horizontalLabel(subtitleAppearance.horizontalAlignment)}",
                "세로 정렬 · ${verticalLabel(subtitleAppearance.verticalAlignment)}")) { _, axis ->
                if (axis == 0) {
                    val values = SubtitleHorizontalAlignment.values()
                    AlertDialog.Builder(this).setTitle("가로 정렬")
                        .setSingleChoiceItems(values.map(::horizontalLabel).toTypedArray(),
                            values.indexOf(subtitleAppearance.horizontalAlignment)) { choice, selected ->
                            subtitleAppearance = subtitleAppearance.copy(horizontalAlignment = values[selected])
                            applySubtitleStyle(); choice.dismiss()
                        }.setNegativeButton("취소", null).show()
                } else {
                    val values = SubtitleVerticalAlignment.values()
                    AlertDialog.Builder(this).setTitle("세로 정렬")
                        .setSingleChoiceItems(values.map(::verticalLabel).toTypedArray(),
                            values.indexOf(subtitleAppearance.verticalAlignment)) { choice, selected ->
                            subtitleAppearance = subtitleAppearance.copy(verticalAlignment = values[selected])
                            applySubtitleStyle(); choice.dismiss()
                        }.setNegativeButton("취소", null).show()
                }
            }.setNegativeButton("닫기", null).show()
    }

    private fun showSubtitleAppearance() {
        AlertDialog.Builder(this).setTitle("자막 모양")
            .setItems(arrayOf("글꼴", "크기 (${subtitleAppearance.sizePercent}%)", "위치", "세로 쓰기 ${if (subtitleAppearance.verticalWriting) "켜짐" else "꺼짐"}", "색상·테두리",
                "세로 자간 (${subtitleAppearance.verticalSpacingPercent}%)", "정렬")) { _, index ->
                when (index) {
                    0 -> showSubtitleFont()
                    1 -> {
                        val sizes = listOf(60, 80, 100, 120, 140, 160, 180, 200)
                        AlertDialog.Builder(this).setTitle("자막 크기").setSingleChoiceItems(sizes.map { "$it%" }.toTypedArray(), sizes.indexOf(subtitleAppearance.sizePercent)) { dialog, selected ->
                            subtitleAppearance = subtitleAppearance.copy(sizePercent = sizes[selected]); applySubtitleStyle(); dialog.dismiss()
                        }.setNegativeButton("취소", null).show()
                    }
                    2 -> showSubtitlePosition()
                    3 -> { subtitleAppearance = subtitleAppearance.copy(verticalWriting = !subtitleAppearance.verticalWriting); applySubtitleStyle() }
                    4 -> AlertDialog.Builder(this).setTitle("자막 색상·테두리").setItems(arrayOf("흰색 · 검은 테두리", "노란색 · 검은 테두리", "흰색 · 반투명 배경")) { _, selected ->
                        subtitleAppearance = subtitleAppearance.copy(foregroundColor = if (selected == 1) Color.YELLOW else Color.WHITE,
                            backgroundColor = if (selected == 2) 0x80000000.toInt() else Color.TRANSPARENT)
                        applySubtitleStyle()
                    }.setNegativeButton("닫기", null).show()
                    5 -> showSubtitleVerticalSpacing()
                    6 -> showSubtitleAlignment()
                }
            }.setNegativeButton("닫기", null).show()
    }

    private fun showSubtitleVerticalSpacing() {
        val current = normalizedVerticalSubtitleSpacingPercent(subtitleAppearance.verticalSpacingPercent)
        val values = ((50..200 step 10).toList() + current).distinct().sorted()
        val labels = values.map { if (it == 100) "100% (기본)" else "$it%" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("세로 자막 자간")
            .setSingleChoiceItems(labels, values.indexOf(current)) { dialog, selected ->
                subtitleAppearance = subtitleAppearance.copy(verticalSpacingPercent = values[selected])
                applySubtitleStyle()
                dialog.dismiss()
            }.setNegativeButton("취소", null).show()
    }

    private fun showSubtitleFont() {
        val fonts = PlexSubtitleFonts.options(this)
        val labels = fonts.map { it.label } + "폰트 파일 추가 (TTF / OTF)"
        AlertDialog.Builder(this).setTitle("자막 글꼴")
            .setSingleChoiceItems(labels.toTypedArray(), fonts.indexOfFirst { it.key == subtitleFont }) { dialog, index ->
                dialog.dismiss()
                if (index == fonts.size) pip?.openPicker { fontPicker.launch(arrayOf("*/*")) }
                else { subtitleFont = fonts[index].key; applySubtitleStyle() }
            }.setNegativeButton("취소", null).show()
    }

    private fun startSubtitleDrag(x: Float, y: Float): Boolean {
        if (!subtitlesEnabled || subtitleOverlay.visibility != View.VISIBLE || subtitleOverlay.subtitleText.isBlank()) return false
        val bounds = subtitleOverlay.subtitleBounds()
        if (bounds.isEmpty) return false
        val touchBounds = android.graphics.RectF(bounds).apply { inset(-dp(24).toFloat(), -dp(24).toFloat()) }
        if (!touchBounds.contains(x, y)) return false
        subtitleDragOrigin = subtitleAppearance
        subtitleDragBounds = SubtitleDragBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)
        subtitleDragOffset = null
        return true
    }

    private fun moveSubtitleDrag(dx: Float, dy: Float) {
        val origin = subtitleDragOrigin ?: return
        val bounds = subtitleDragBounds ?: return
        val offset = SubtitleDragMath.move(origin.horizontalOffsetPercent, origin.verticalOffsetPercent,
            dx, dy, subtitleOverlay.width, subtitleOverlay.height, bounds, dp(8).toFloat())
        subtitleDragOffset = offset
        // Translate the existing text layer while dragging; no font parsing,
        // text reflow or preference writes are needed for each pointer event.
        subtitleOverlay.translationX = offset.translationX
        subtitleOverlay.translationY = offset.translationY
    }

    private fun finishSubtitleDrag(commit: Boolean) {
        val origin = subtitleDragOrigin ?: return
        val offset = subtitleDragOffset
        subtitleOverlay.translationX = 0f; subtitleOverlay.translationY = 0f
        subtitleAppearance = if (commit && offset != null) origin.copy(
            horizontalOffsetPercent = offset.x, verticalOffsetPercent = offset.y) else origin
        subtitleDragOrigin = null; subtitleDragBounds = null; subtitleDragOffset = null
        applySubtitleStyle()
        updateSubtitleText()
    }

    private fun showSubtitlePosition() {
        if (television) {
            if (exiting || isFinishing || isDestroyed) return
            if (tvSubtitlePositionDialog?.dialog?.isShowing == true) return
            lateinit var positionDialog: TvSubtitlePositionDialog
            positionDialog = TvSubtitlePositionDialog(this,
                subtitleAppearance.horizontalOffsetPercent, subtitleAppearance.verticalOffsetPercent,
                onPreview = ::previewTvSubtitlePosition,
                onCommit = { x, y ->
                    previewTvSubtitlePosition(x, y)
                    applySubtitleStyle()
                },
                onDismiss = { if (tvSubtitlePositionDialog === positionDialog) tvSubtitlePositionDialog = null })
            tvSubtitlePositionDialog = positionDialog
            positionDialog.show()
            return
        }
        AlertDialog.Builder(this).setTitle("자막 위치 · 길게 눌러 드래그")
            .setItems(arrayOf("위로", "아래로", "왼쪽으로", "오른쪽으로", "기본 위치")) { _, index ->
                subtitleAppearance = when (index) {
                    0 -> subtitleAppearance.copy(verticalOffsetPercent = (subtitleAppearance.verticalOffsetPercent - 3).coerceAtLeast(-80))
                    1 -> subtitleAppearance.copy(verticalOffsetPercent = (subtitleAppearance.verticalOffsetPercent + 3).coerceAtMost(80))
                    2 -> subtitleAppearance.copy(horizontalOffsetPercent = (subtitleAppearance.horizontalOffsetPercent - 3).coerceAtLeast(-80))
                    3 -> subtitleAppearance.copy(horizontalOffsetPercent = (subtitleAppearance.horizontalOffsetPercent + 3).coerceAtMost(80))
                    else -> subtitleAppearance.copy(horizontalOffsetPercent = 0, verticalOffsetPercent = 0)
                }; applySubtitleStyle(); showSubtitlePosition()
            }.setNegativeButton("닫기", null).show()
    }

    /** Held remote keys update only placement; fonts and preferences are applied once per gesture. */
    private fun previewTvSubtitlePosition(x: Int, y: Int) {
        val next = subtitleAppearance.copy(horizontalOffsetPercent = x.coerceIn(-80, 80),
            verticalOffsetPercent = y.coerceIn(-80, 80))
        if (next == subtitleAppearance) return
        subtitleAppearance = next
        if (::subtitleOverlay.isInitialized) subtitleOverlay.appearance = next
        if (::playerView.isInitialized) playerView.subtitleView?.let { view ->
            view.translationX = view.width * next.horizontalOffsetPercent / 100f
            view.translationY = view.height * next.verticalOffsetPercent / 100f
            view.invalidate()
        }
    }

    private fun dismissTvSubtitlePosition() {
        val dialog = tvSubtitlePositionDialog
        tvSubtitlePositionDialog = null
        dialog?.dismiss()
    }

    private fun canAdjustSubtitleOffset(): Boolean = spec.isServerConversion ||
        externalSubtitleId != null || localSubtitleActiveId != null || manualEmbeddedOverlayActive()

    private fun showSubtitleOffset() {
        if (!canAdjustSubtitleOffset()) { toast("텍스트 자막을 선택한 뒤 싱크를 조절할 수 있습니다."); return }
        AlertDialog.Builder(this).setTitle("자막 싱크: ${String.format(Locale.KOREAN, "%+.1f", subtitleOffsetMs / 1000.0)}초")
            .setItems(arrayOf("0.5초 앞당기기", "0.5초 늦추기", "기본값")) { _, index ->
                subtitleOffsetMs = when (index) { 0 -> subtitleOffsetMs + 500; 1 -> subtitleOffsetMs - 500; else -> 0 }
                updateSubtitleText(); showSubtitleOffset()
            }.setNegativeButton("닫기", null).show()
    }

    private fun resynchronize() {
        val active = player ?: return
        val position = active.currentPosition.coerceAtLeast(0)
        val wasPlaying = active.playWhenReady
        active.pause()
        active.stop()
        active.prepare()
        active.seekTo(position)
        active.playWhenReady = wasPlaying
        toast("현재 위치에서 음성과 영상을 다시 맞춥니다.")
    }

    /** A decoder estimate or a renewed fragment cannot shorten this source's full timeline. */
    private fun preserveFullDuration(observedDurationMs: Long) {
        lastDuration = maxOf(0L, lastDuration, spec.durationMs, observedDurationMs)
    }

    private fun capturePosition() {
        if (!visible) suspendPlaybackCandidate?.takeIf { samePlaybackPresenceSource(it, spec) }?.let {
            lastPosition = it.resumeMs
            return
        }
        val active = player ?: return
        if (completed) return
        pendingSeek?.let { lastPosition = it; return }
        if (active.duration != C.TIME_UNSET && active.duration > 0) preserveFullDuration(active.duration)
        if (!gestures.isSeekGestureActive && prepared) {
            lastPosition = active.currentPosition.coerceAtLeast(0)
            completionGate().observe(lastPosition, lastDuration, watchingSince != null || (visible && active.isPlaying))
        }
    }

    private fun settleWatchTime(running: Boolean) {
        val now = SystemClock.elapsedRealtime()
        watchingSince?.let { watchedMs += (now - it).coerceAtLeast(0) }
        watchingSince = if (running) now else null
    }

    private fun enqueueProgress(state: String) = enqueueProgress(state, null)

    private fun enqueueProgress(state: String, positionOverrideMs: Long?) {
        if (endingAfterCompletion || (continuousPlaybackGate.isActive() && completed) ||
            !prepared || !::spec.isInitialized || (completed && state != "completed")) return
        // A renewal target may differ from a seek-preview frame still held by the old decoder.
        if (positionOverrideMs == null) capturePosition() else lastPosition = positionOverrideMs.coerceAtLeast(0)
        settleWatchTime(visible && !exiting && player?.isPlaying == true)
        submitProgress(ProgressUpdate(spec, lastPosition, lastDuration, state, watchedMs))
    }

    private fun watchedKey(value: PlaybackSpec) = "${value.libraryId}:${value.itemId}:${value.viewItemId}"

    private fun completionGate(): PlaybackCompletionGate = completionGates.getOrPut(watchedKey(spec)) {
        PlaybackCompletionGate(lastPosition, watchedKey(spec) in watchedReached)
    }

    private fun submitProgress(update: ProgressUpdate): Boolean {
        if (movieServerConflict && ::spec.isInitialized && samePlaybackPresenceSource(update.spec, spec)) {
            update.acknowledgement?.complete(false)
            return false
        }
        val epoch = playbackAuthentication.captureProgress() ?: run {
            update.acknowledgement?.complete(false)
            return false
        }
        val key = watchedKey(update.spec)
        val isCurrentMovie = update.spec.sourceItem?.type == "movie" && ::spec.isInitialized &&
            samePlaybackPresenceSource(update.spec, spec)
        val confirmedParts = movieParts.takeIf { isCurrentMovie && moviePartsResolved }
        // Until a movie's part list is verified, do not let an older server decide
        // that an intermediate file's position means the whole movie is watched.
        val localOnly = movieProgressLocalOnly(update.spec.sourceItem?.type == "movie", confirmedParts, update.spec.partId,
            update.spec.multipartAutoResume, isCurrentMovie && movieAutomaticResumeConfirmed)
        val reached = !localOnly && (completionGates[key]?.eligible == true || key in watchedReached)
        if (reached) watchedReached.add(key)
        val firstThreshold = reached && key !in watchedConfirmed && watchedQueued.add(key)
        val snapshot = update.copy(thresholdAttempt = firstThreshold, completionEligible = reached, localOnly = localOnly,
            writeLocalFirst = localOnly || (isCurrentMovie && confirmedParts != null && confirmedParts.partIds.size > 1),
            clearLocalOnServerSuccess = isCurrentMovie && confirmedParts != null &&
                confirmedParts.nextAfter(update.spec.partId) == null,
            authenticationEpoch = epoch, accountScope = PlaybackCompletionSignals.scope(client.server, client.token),
            privateGrantRevision = if (update.spec.sourceItem?.isSpoiler == true) SpoilerAccessRegistry.changes.value else null,
            // Activity teardown can enqueue the same EOF after a manual menu choice.
            // All writes from this playback retain the choice revision first captured.
            choiceRevision = progressChoiceRevisions.getOrPut(key) { PlaybackCompletionSignals.choiceRevision() })
        fun enqueue(sequence: Long?): Boolean {
            if (!playbackAuthentication.isCurrent(epoch)) {
                update.acknowledgement?.complete(false)
                return false
            }
            if (sequence != null) localCompletionReceipts.add(sequence)
            val accepted = updates.submit(snapshot.copy(localCompletionSequence = sequence),
                important = firstThreshold || update.acknowledgement != null || update.state in setOf("stopped", "completed"),
                supersedes = if (firstThreshold || update.state == "completed") { older ->
                    update.spec.sessionId != null && older.authenticationEpoch == epoch && older.spec.sessionId == update.spec.sessionId &&
                        watchedKey(older.spec) == key
                } else null)
            if (!accepted && sequence != null) localCompletionReceipts.remove(sequence)
            return accepted
        }
        val accepted = if (update.state == "completed" && reached) {
            val item = update.spec.sourceItem?.takeIf { it.id == update.spec.itemId &&
                it.libraryId == update.spec.libraryId && it.viewItemId == update.spec.viewItemId }
            PlaybackCompletionSignals.acceptPending(snapshot.accountScope, item,
                snapshot.privateGrantRevision, snapshot.choiceRevision, ::enqueue)
        } else enqueue(null)
        if (!accepted && firstThreshold) watchedQueued.remove(key)
        // Presence is optional and must never block progress recording or playback.
        if (accepted && !localOnly && ::spec.isInitialized && samePlaybackPresenceDelivery(update.spec, spec) &&
            (!exiting || update.state in setOf("stopped", "completed"))) {
            presenceLifecycle.update(update.spec, update.position, update.duration, update.state)
        }
        return accepted
    }

    private fun discardLocalCompletion(update: ProgressUpdate) {
        PlaybackCompletionSignals.discardLocal(update.localCompletionSequence)
        update.localCompletionSequence?.let(localCompletionReceipts::remove)
    }

    private fun isProgressChoiceCurrent(update: ProgressUpdate): Boolean =
        PlaybackCompletionSignals.isChoiceCurrent(update.accountScope, update.spec.sourceItem, update.choiceRevision)

    private suspend fun ensureProgressAuthentication(update: ProgressUpdate) {
        currentCoroutineContext().ensureActive()
        if (!playbackAuthentication.isCurrent(update.authenticationEpoch))
            throw kotlinx.coroutines.CancellationException("Playback authentication changed")
        if (!isProgressChoiceCurrent(update))
            throw kotlinx.coroutines.CancellationException("A newer manual watch choice superseded playback")
    }

    private fun finishCompletedPlayback() {
        if (!visible && suspendPlaybackCandidate?.let { samePlaybackPresenceSource(it, spec) } == true) return
        if (exiting || endingAfterCompletion || isDestroyed || movieServerConflict) return
        if (player?.let { maybeRepeatStudy(it) } == true) {
            handler.removeCallbacks(ticker); handler.postDelayed(ticker, 50)
            return
        }
        if (continuousPlaybackGate.isActive()) return
        if (spec.sourceItem?.type == "movie") {
            if (!moviePartsResolved) {
                waitingForMoviePartsAtEnd = true
                showContinuousLoading()
                return
            }
            val parts = movieParts
            if (parts == null) {
                // Unknown server metadata must not mark a possible first disc as watched.
                toast("분할 영상 정보를 확인하지 못해 시청 완료를 저장하지 않았습니다.")
                finishCompletedPlaybackNow()
                return
            }
            val nextPartId = parts.nextAfter(spec.partId)
            if (nextPartId != null && visible && activityStarted && player != null && !closeLockedSpoilerPlayback()) {
                if (spec.multipartServerRevision == null && !movieRevisionFirstPassComplete) {
                    waitingForMovieRevisionAtEnd = true
                    showContinuousLoading()
                    return
                }
                if (continuousPlaybackGate.begin()) startNextMoviePart(nextPartId)
                return
            }
        }
        val shouldContinue = getSharedPreferences("gsy_settings", MODE_PRIVATE).getBoolean("continuous_playback", false) &&
            spec.sourceItem?.type == "episode" && visible && activityStarted && player != null && !closeLockedSpoilerPlayback()
        if (shouldContinue && continuousPlaybackGate.begin()) {
            startContinuousPlayback()
            return
        }
        finishCompletedPlaybackNow()
    }

    /** A later file of the same verified movie is not a watched-complete event. */
    private fun startNextMoviePart(nextPartId: Int) {
        val active = player
        val epoch = playbackAuthentication.captureProgress()
        val source = spec.sourceItem?.takeIf { it.type == "movie" && it.id == spec.itemId &&
            it.libraryId == spec.libraryId && it.viewItemId == spec.viewItemId }
        if (active == null || epoch == null || source == null || movieParts?.nextAfter(spec.partId) != nextPartId) {
            continuousPlaybackGate.reset()
            return
        }
        capturePosition(); settleWatchTime(false)
        completed = true
        if (lastDuration > 0) lastPosition = lastDuration
        val previous = ConversionRestore(specWithCurrentSourceAudioCodec(), lastPosition, false,
            spec.subtitles.firstOrNull { it.id == (embeddedServerSubtitleId ?: externalSubtitleId) },
            selectedTrackPreference(C.TRACK_TYPE_AUDIO),
            if (subtitlesEnabled && externalSubtitleId == null && embeddedServerSubtitleId == null && localSubtitleActiveId == null)
                selectedTrackPreference(C.TRACK_TYPE_TEXT) else null,
            if (spec.isServerConversion) spec.selectedAudioStreamIndex else active.selectedAudioStreamIndex() ?: spec.selectedAudioStreamIndex,
            lastDuration, subtitlesEnabled, subtitleManuallySelected, localSubtitleActiveId)
        continuousPrevious = previous
        // Preserve the first disc locally. The server treats even a paused 90% progress
        // report as watched and cannot represent multipart completion safely.
        val savedPart = CompletableDeferred<Boolean>()
        if (!submitProgress(ProgressUpdate(previous.spec, lastPosition, lastDuration, "paused", watchedMs, savedPart))) {
            continuousPrevious = null; continuousPlaybackGate.reset()
            toast("재생 위치를 저장하지 못해 다음 파일을 재생하지 않았습니다.")
            finishCompletedPlaybackNow(alreadyQueued = true)
            return
        }
        val account = client.token
        handler.removeCallbacks(ticker); cancelPlaybackMetadata(); neighborsJob?.cancel()
        refreshing = true; navigationLoading = true; conversionResumeWhenVisible = true
        active.pause(); playerView.hideController(); hideLockControl(); hideSegmentActions(); updatePlaybackButtons()
        showContinuousLoading()
        neighborsJob = scope.launch {
            var replaced = false
            try {
                if (!withTimeout(PLAYBACK_PROGRESS_HANDOFF_TIMEOUT_MS) { savedPart.await() }) {
                    toast("재생 위치를 저장하지 못해 다음 파일을 재생하지 않았습니다.")
                    return@launch
                }
                val target = source.copy(navigationPartId = nextPartId, playbackPartId = nextPartId, markers = emptyList())
                val next = withTimeout(20_000) {
                    var preparedNext = client.playback(target, partId = nextPartId, deferSubtitles = true, deferHlsTransport = true)
                    if (preparedNext.partId != nextPartId) throw ApiException("다음 파일의 재생 정보가 일치하지 않습니다.")
                    val writtenRevision = previous.spec.sessionId?.let(movieServerRevisions::get)
                    val expectedRevision = if (writtenRevision != null) writtenRevision.takeIf { it.isNotBlank() }
                        else previous.spec.multipartServerRevision
                    if (expectedRevision == null || preparedNext.multipartServerRevision != expectedRevision ||
                        (preparedNext.sourceItem?.watched == true && previous.spec.sourceItem?.watched != true)) {
                        throw ApiException("서버의 시청 기록이 변경되어 다음 파일을 확인할 수 없습니다.")
                    }
                    preparedNext = preparedNext.copy(resumeMs = 0, navigationQuery = previous.spec.navigationQuery,
                        multipartAutoResume = true)
                    preparedNext = applyPlaybackNetworkQuality(preparedNext, currentPlaybackNetwork(this@NativePlayerActivity), previous.spec) { source, height, position ->
                        client.convertInitialPlayback(source, height, position).also(::rememberHlsTransport)
                    }
                    client.preparePlaybackTransport(preparedNext).also(::rememberHlsTransport)
                }
                if (exiting || isDestroyed || !visible || !activityStarted || player !== active || client.token != account ||
                    !playbackAuthentication.isCurrent(epoch) || !samePlaybackPresenceSource(previous.spec, spec) ||
                    closeLockedSpoilerPlayback()) return@launch
                // The first part's threshold must not carry over to the second part.
                val completionKey = watchedKey(previous.spec)
                completionGates.remove(completionKey)
                watchedReached.remove(completionKey)
                watchedConfirmed.remove(completionKey)
                watchedQueued.remove(completionKey)
                conversionRestore = previous; conversionLoading = true; refreshing = false
                replaced = true
                applyConversionPlayback(next, previous.copy(position = 0, playing = true))
                handler.postDelayed(conversionTimeout, 45_000)
            } catch (_: TimeoutCancellationException) {
                if (!exiting && !isDestroyed) toast("서버 응답 시간이 초과되어 다음 파일을 재생하지 못했습니다.")
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Account, private grant and player lifecycle changes cancel the handoff.
            } catch (_: Exception) {
                if (!exiting && !isDestroyed) {
                    if (replaced) restoreConversion("다음 파일을 불러오지 못했습니다.")
                    else toast("다음 파일을 불러오지 못했습니다.")
                }
            } finally {
                navigationLoading = false
                if (!replaced && !exiting && !isDestroyed && player === active && continuousPrevious === previous) {
                    continuousPrevious = null; refreshing = false; conversionResumeWhenVisible = null
                    finishCompletedPlaybackNow(alreadyQueued = true)
                }
                if (!isDestroyed) updatePlaybackButtons()
                retireUnusedHlsTransports()
            }
        }
    }

    private fun finishCompletedPlaybackNow(alreadyQueued: Boolean = false) {
        if (exiting || endingAfterCompletion || isDestroyed) return
        retryEpisodeStart = null
        cancelCloudSourceLifecycle()
        capturePosition()
        completionGate().finish()
        endingAfterCompletion = true; exiting = true; completed = true; resumeWhenVisible = false
        dismissContinuousLoading()
        cancelSpoilerPlaybackReauthentication()
        settleWatchTime(false)
        if (lastDuration > 0) lastPosition = lastDuration
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(conversionTimeout)
        cancelPlaybackMetadata()
        neighborsJob?.cancel(); conversionJob?.cancel()
        playerView.hideController(); hideLockControl()
        hideSegmentActions()
        updatePlaybackButtons()
        // The independent writer drains this critical snapshot after Activity exit.
        // A finished frame must never wait on the server before returning to the caller.
        if (!alreadyQueued) submitProgress(ProgressUpdate(spec, lastPosition, lastDuration, "completed", watchedMs))
        returnToCaller(spec.sourceItem?.takeIf { it.type == "episode" && it.id == spec.itemId &&
            it.libraryId == spec.libraryId && it.viewItemId == spec.viewItemId }?.toJson())
    }

    private suspend fun retryNextEpisode(error: Exception?, step: EpisodeStep = EpisodeStep.START): Boolean {
        if (exiting || isFinishing || isDestroyed || !visible || !activityStarted) return false
        val failure = episodeFailure(step, error)
        if (spec.sourceItem?.isSpoiler == false)
            Log.w("ShyniflexPlayback", "stage=continuous_next step=${failure.step} code=${failure.code}")
        val message = when (error) {
            null -> "다음 회차의 재생을 시작하지 못했습니다."
            is EpisodeLookupIncomplete -> "다음 회차와 재생할 파일을 확인하지 못했습니다."
            is TimeoutCancellationException -> "서버 응답 시간이 초과되었습니다."
            else -> "다음 회차를 불러오지 못했습니다."
        }
        val decision = CompletableDeferred<Boolean>()
        val dialog = AlertDialog.Builder(this)
            .setTitle("연속재생")
            .setMessage("$message\n${failure.display}")
            .setPositiveButton("다시 시도") { _, _ -> decision.complete(true) }
            .setNegativeButton("회차 목록으로") { _, _ -> decision.complete(false) }
            .setOnCancelListener { decision.complete(false) }
            .create()
        return try {
            dialog.show()
            if (television) dialog.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus()
            decision.await()
        } finally {
            dialog.dismiss()
        }
    }

    /** Complete the old item exactly once, then prepare only an independently verified next episode. */
    private fun startContinuousPlayback() {
        val active = player
        val epoch = playbackAuthentication.captureProgress()
        if (active == null || epoch == null) { continuousPlaybackGate.reset(); finishCompletedPlaybackNow(); return }
        capturePosition(); completionGate().finish(); settleWatchTime(false)
        completed = true
        if (lastDuration > 0) lastPosition = lastDuration
        val previous = ConversionRestore(specWithCurrentSourceAudioCodec(), lastPosition, false,
            spec.subtitles.firstOrNull { it.id == (embeddedServerSubtitleId ?: externalSubtitleId) },
            selectedTrackPreference(C.TRACK_TYPE_AUDIO),
            if (subtitlesEnabled && externalSubtitleId == null && embeddedServerSubtitleId == null && localSubtitleActiveId == null)
                selectedTrackPreference(C.TRACK_TYPE_TEXT) else null,
            if (spec.isServerConversion) spec.selectedAudioStreamIndex else active.selectedAudioStreamIndex() ?: spec.selectedAudioStreamIndex,
            lastDuration, subtitlesEnabled, subtitleManuallySelected, localSubtitleActiveId)
        continuousPrevious = previous
        val completionQueued = submitProgress(ProgressUpdate(previous.spec, lastPosition, lastDuration, "completed", watchedMs))
        if (!completionQueued) {
            // A closed queue or changing authentication means the critical write
            // was not accepted; never begin another episode as if it had been.
            continuousPrevious = null
            continuousPlaybackGate.reset()
            toast("시청 기록을 저장하지 못해 연속재생을 중단했습니다.")
            finishCompletedPlaybackNow()
            return
        }
        val account = client.token
        val sourceSize = episodeSourceSize(active) ?: neighborVideoSize
        val currentNeighbors = playbackNeighbors.takeIf { sourceSize == neighborVideoSize }
        handler.removeCallbacks(ticker); cancelPlaybackMetadata(); neighborsJob?.cancel()
        refreshing = true; navigationLoading = true; conversionResumeWhenVisible = true
        active.pause(); playerView.hideController(); hideLockControl(); hideSegmentActions(); updatePlaybackButtons()
        showContinuousLoading()
        retryEpisodeStart = {
            loadNextEpisode(previous, epoch, account, sourceSize, null, failedStart = true)
        }
        loadNextEpisode(previous, epoch, account, sourceSize, currentNeighbors)
    }

    private fun loadNextEpisode(previous: ConversionRestore, epoch: Long, account: String?,
        sourceSize: Pair<Int, Int>?, currentNeighbors: PlaybackNeighbors?, failedStart: Boolean = false) {
        val active = player
        navigationLoading = true
        neighborsJob = scope.launch {
            var replaced = false
            try {
                fun current() = !exiting && !isDestroyed && visible && activityStarted && player === active &&
                    client.token == account && playbackAuthentication.isCurrent(epoch) &&
                    samePlaybackPresenceSource(previous.spec, spec) && !closeLockedSpoilerPlayback() &&
                    getSharedPreferences("gsy_settings", MODE_PRIVATE).getBoolean("continuous_playback", false)
                if (failedStart && (!current() || !retryNextEpisode(null))) return@launch
                var step = EpisodeStep.LOOKUP
                val next = prepareNextEpisode(previous.spec, currentNeighbors, ::current,
                    lookup = {
                        step = EpisodeStep.LOOKUP
                        client.continuousPlaybackNeighbors(previous.spec,
                            decodedHeight = sourceSize?.let { minOf(it.first, it.second) })
                    },
                    retry = { retryNextEpisode(it, step) }) { target ->
                    step = EpisodeStep.PREPARE
                    client.prepareContinuousEpisode(target, previous.spec,
                        { currentPlaybackNetwork(this@NativePlayerActivity) }, ::rememberHlsTransport)
                } ?: return@launch
                if (!current()) return@launch
                if (previous.spec.sourceItem?.isSpoiler == false)
                    Log.i("ShyniflexPlayback", "stage=continuous_next outcome=prepared")
                conversionRestore = previous; conversionLoading = true; refreshing = false
                replaced = true
                applyConversionPlayback(next, previous.copy(position = 0, playing = true))
                if (conversionRestore === previous) handler.postDelayed(conversionTimeout, 45_000)
            } catch (_: TimeoutCancellationException) {
                if (!exiting && !isDestroyed) toast("서버 응답 시간이 초과되어 다음 회차를 재생하지 못했습니다.")
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Leaving or rotating the player invalidates this handoff.
            } catch (_: Exception) {
                if (!exiting && !isDestroyed) {
                    if (replaced) restoreConversion("다음 회차를 불러오지 못했습니다.")
                    else toast("다음 회차를 불러오지 못했습니다.")
                }
            } finally {
                navigationLoading = false
                if (!replaced && !exiting && !isDestroyed && player === active && continuousPrevious === previous) {
                    continuousPrevious = null; refreshing = false; conversionResumeWhenVisible = null
                    finishCompletedPlaybackNow(alreadyQueued = true)
                }
                if (!isDestroyed) updatePlaybackButtons()
                retireUnusedHlsTransports()
            }
        }
    }

    private fun returnToCaller(completedEpisode: String? = null) {
        setResult(RESULT_OK, Intent().apply { if (completedEpisode != null) putExtra("completedEpisode", completedEpisode) })
        finish()
    }

    /** A responsive, cancellable overlay while next-episode network work runs asynchronously. */
    private fun showContinuousLoading() {
        cancelCloudSourceLifecycle()
        if (continuousLoadingOverlay != null || isDestroyed || exiting) return
        val root = playerView.parent as? FrameLayout ?: return
        val overlay = FrameLayout(this).apply {
            tag = "continuous_loading"
            // The current video has ended; consume gestures so a seek cannot race the handoff.
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(12), dp(10))
            setBackgroundColor(0xE51B1B1B.toInt())
        }
        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val label = TextView(this).apply {
            text = if (spec.sourceItem?.type == "movie") "다음 파일을 확인하는 중" else "다음 회차를 불러오는 중"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(12), 0, dp(8), 0)
        }
        val cancel = Button(this).apply {
            tag = "continuous_loading_cancel"
            text = "취소"
            contentDescription = if (spec.sourceItem?.type == "movie") "확인을 취소하고 목록으로 돌아가기"
                else "연속재생 취소하고 회차 목록으로 돌아가기"
            setOnClickListener {
                if (!exiting && (waitingForMoviePartsAtEnd || waitingForMovieRevisionAtEnd)) {
                    waitingForMoviePartsAtEnd = false; waitingForMovieRevisionAtEnd = false
                    moviePartsJob?.cancel(); movieRevisionJob?.cancel(); moviePartsResolved = true; movieParts = null
                    finishCompletedPlaybackNow()
                } else if (continuousPrevious != null && !exiting) leavePlayer()
            }
            if (television) {
                applyControlHighlight(this)
                isFocusable = true
                isFocusableInTouchMode = true
            }
        }
        panel.addView(spinner, LinearLayout.LayoutParams(dp(32), dp(32)))
        panel.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(cancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        overlay.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        continuousLoadingOverlay = overlay
        if (television) cancel.post {
            if (continuousLoadingOverlay === overlay && !exiting && !isDestroyed) cancel.requestFocus()
        }
    }

    private fun dismissContinuousLoading(restoreFocus: Boolean = false) {
        val overlay = continuousLoadingOverlay ?: return
        continuousLoadingOverlay = null
        (overlay.parent as? ViewGroup)?.removeView(overlay)
        if (restoreFocus && television && !exiting && !isDestroyed && ::playerView.isInitialized) playerView.requestFocus()
    }

    private fun finishAfterProgress(acknowledgement: CompletableDeferred<Boolean>) {
        scope.launch {
            // Manual Back gives partial progress a bounded chance to commit first.
            withTimeoutOrNull(4_000) { acknowledgement.await() }
            if (!isDestroyed) {
                finish()
            }
        }
    }

    private fun cancelHdrSliderRestart() {
        hdrSliderRestart?.let(handler::removeCallbacks)
        hdrSliderRestart = null
    }

    private fun releasePlayer() {
        cancelHdrSliderRestart()
        spatialLoad = null
        if (::spec.isInitialized && spec.isHlsConversion) {
            subtitleJob?.cancel()
            subtitleSelectionRevision++
        }
        pendingAudioNotice = null
        engineChoiceDialog?.dismiss()
        engineChoiceDialog = null
        exoAudioNoticeDialog?.dismiss()
        exoAudioNoticeDialog = null
        stopColorSampler()
        cancelCloudSourceLifecycle()
        cancelPendingExoNetworkRecovery()
        exoNetworkRecoveryPolicy.interrupted()
        // An EGL producer and a direct MediaCodec output must not inherit the same
        // BufferQueue when leaving correction. Record this before clearing its owner.
        val recreateDirectExoOutput = player is ExoPlayer && exoPictureOwner === player &&
            enginePreferenceForContent == PlaybackEnginePreference.EXO && !exiting && !isFinishing && !isDestroyed &&
            ::spec.isInitialized && (
                // An SDR shader preference is irrelevant when returning HLG/DV to its decoder surface.
                (exoMidtones?.manualOnly == true && hdrPictureSettings.isNeutral) ||
                exoPictureGraphPlan(renderPictureSettings(),
                    exoPictureEffectsBypassed(subtitlePlaybackContentKey(spec), exoPictureBypassContent)) == ExoPictureGraphPlan.NONE)
        hlsKeepaliveJob?.cancel(); hlsKeepaliveJob = null
        studyDialog?.dismiss(); studyDialog = null
        studyRepeat.resetPending()
        if (::studySecondaryOverlay.isInitialized) {
            studySecondaryOverlay.subtitleText = ""; studySecondaryOverlay.visibility = View.GONE
        }
        exoPictureRedraw?.let(handler::removeCallbacks); exoPictureRedraw = null
        exoPictureFrameTimeout?.let(handler::removeCallbacks); exoPictureFrameTimeout = null
        exoPictureSurfaceRebinder?.close(); exoPictureSurfaceRebinder = null
        exoQualityOutputSurface?.holder?.removeCallback(exoQualitySurfaceCallback); exoQualityOutputSurface = null
        exoPictureRestart?.let(handler::removeCallbacks); exoPictureRestart = null
        exoPictureEffect = null; exoNoiseEffect = null; exoQualityEffect = null
        exoPictureOwner = null; exoPicturePlan = ExoPictureGraphPlan.NONE; exoPictureRestartPending = null
        exoMidtones = null
        chapterCreditsOwner = null
        chapterCreditsEvidence = null
        chapterCreditsRetry?.let(handler::removeCallbacks)
        chapterCreditsRetry = null
        chapterCreditsCaptureGate.reset()
        engineGeneration++
        engineSelectionJob?.cancel(); engineSelectionJob = null
        manualExoSelectionPending = false
        manualExoProbePending = false
        manualExoInUse = false
        manualNativeTextProbePending = false
        manualExoSourceHasAudio = false
        manualExoIgnoreText = false
        liveSubripIdentity = null
        matroskaSubripSeek = null
        recoveringSubripAfterSeek = false
        carriedSubripCue = null
        manualEmbeddedOverlay = null
        headerExoInUse = false
        mpvHeaderHandoffPending = false
        handler.removeCallbacks(engineSelectionTimeout)
        handler.removeCallbacks(engineProbeTimeout)
        mpvProbeJob?.cancel(); mpvProbeJob = null
        finishMpvProbe = null; mpvProbePending = false
        exoValidated = false
        pendingExoTextSeekTarget = null
        pendingExoTextSeekIntent = null
        committedExoTextSeekIntent = null
        exoRestoreSubtitlePending = false
        dismissTvSubtitlePosition()
        cancelPlaybackMetadata()
        subtitleOriginJob?.cancel(); subtitleOriginJob = null
        subtitleListJob?.cancel(); subtitleListJob = null
        subtitleListFailed = false
        spoilerReauthenticationJob?.cancel(); spoilerReauthenticationJob = null
        subtitleDialog?.dismiss(); subtitleDialog = null
        playerGestureActive = false
        hideSegmentActions()
        if (::subtitleOverlay.isInitialized) subtitleOverlay.subtitleText = ""
        if (::gestures.isInitialized) {
            gestures.cancelSeekGesture()?.let { lastPosition = it }
            gestures.attachPlayer(null)
        }
        if (::playerView.isInitialized) playerView.player = null
        val previous = player
        player = null
        pip?.refresh()
        playerTransportSpec = null
        previous?.release()
        if (recreateDirectExoOutput) recreateExoPictureOutputSurface()
        retireUnusedHlsTransports()
        hideSegmentActions()
    }

    private fun recreateExoPictureOutputSurface() {
        if (!::playerView.isInitialized) return
        val surface = playerView.videoSurfaceView as? android.view.SurfaceView ?: return
        val parent = surface.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(surface)
        if (index < 0) return
        val params = surface.layoutParams
        // PlayerView and the released player have already detached their callbacks.
        // Reattach the same view to create a fresh output queue; Media3 will observe
        // its new holder surface without a sleep, a seek or an engine change.
        try {
            parent.removeView(surface)
        } finally {
            if (surface.parent == null) parent.addView(surface, index.coerceAtMost(parent.childCount), params)
        }
    }

    private fun leavePlayer() {
        if (exiting) return
        cancelCloudSourceLifecycle()
        continuousPrevious?.let { previous ->
            neighborsJob?.cancel(); continuousPrevious = null
            spec = previous.spec; lastPosition = previous.duration; lastDuration = previous.duration
            completed = true
            finishCompletedPlaybackNow(alreadyQueued = true)
            return
        }
        gestures.cancelSeekGesture()?.let { lastPosition = it; pendingSeek = it }
        exiting = true; resumeWhenVisible = false
        hideSegmentActions()
        cancelPlaybackMetadata()
        cancelSpoilerPlaybackReauthentication()
        handler.removeCallbacks(ticker)
        capturePosition(); settleWatchTime(false)
        val acknowledgement = CompletableDeferred<Boolean>()
        val sent = prepared && ::spec.isInitialized && submitProgress(ProgressUpdate(
            spec, lastPosition, lastDuration, if (completed) "completed" else "stopped", watchedMs, acknowledgement))
        if (!sent) acknowledgement.complete(false)
        player?.pause()
        finishAfterProgress(acknowledgement)
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        if (::spec.isInitialized && ::client.isInitialized) ensureSpoilerPlaybackReauthentication()
        if (isInPictureInPictureMode && pip != null && !visible) resumeVisiblePlayback()
    }

    override fun onStop() {
        handler.removeCallbacks(pauseWithoutPip)
        if (visible) suspendBackgroundPlayback()
        studyDialog?.dismiss(); studyDialog = null
        dismissPictureSettings()
        dismissTvSubtitlePosition()
        val interruptedSpoilerRotation = spoilerRecovery != null || spoilerRotationJob?.isActive == true
        activityStarted = false
        cancelSpoilerPlaybackReauthentication()
        if (interruptedSpoilerRotation && ::spec.isInitialized && ::client.isInitialized &&
            spec.sourceItem?.isSpoiler == true) {
            client.clearSpoilerGrant()
            closeLockedSpoilerPlayback()
        }
        if (!exiting && !endingAfterCompletion && !isFinishing &&
            suspendPlaybackCandidate?.let { samePlaybackPresenceSource(it, spec) } == true) {
            capturePosition()
            captureTrackPreferencesForReplacement()
            suspendedAudioStreamIndex = if (spec.isServerConversion) spec.selectedAudioStreamIndex else
                player?.selectedAudioStreamIndex() ?: spec.selectedAudioStreamIndex
            needsForegroundReconnect = true
            convertedSubtitleLoad.clear()
            presenceLifecycle.close(endSession = false)
            releasePlayer()
            prepared = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(pauseWithoutPip)
        pip?.onResume()
        if (!isInPictureInPictureMode) hideSystemBars()
        // Expanding a still-visible PiP must preserve a user pause and the same decoder.
        if (!visible) resumeVisiblePlayback()
    }

    private fun resumeVisiblePlayback() {
        visible = true
        if (closeLockedSpoilerPlayback()) return
        if (endingAfterCompletion || exiting) return
        if (suspendPlaybackCandidate?.let { samePlaybackPresenceSource(it, spec) } == true &&
            (player?.playerError != null || player?.playbackState == Player.STATE_ENDED)) needsForegroundReconnect = true
        if (needsForegroundReconnect) {
            suspendPlaybackCandidate?.takeIf { samePlaybackPresenceSource(it, spec) }?.let { lastPosition = it.resumeMs }
            hlsBackgroundAt = null
            reconnectPlaybackAfterSuspension()
            return
        }
        suspendPlaybackCandidate = null
        val backgroundAt = hlsBackgroundAt
        hlsBackgroundAt = null
        if (::spec.isInitialized && spec.isHlsConversion && !refreshing && backgroundAt != null &&
            SystemClock.elapsedRealtime() - backgroundAt >= HlsLeaseTiming(spec.hlsIdleTtlSeconds).backgroundRenewAfterMs) {
            capturePosition()
            handler.removeCallbacks(ticker); handler.post(ticker)
            requestHlsPosition(lastPosition, resumeWhenVisible, recovery = true)
            return
        }
        keepHlsSessionAlive()
        startCloudSourceLifecycle()
        if (!refreshing && playbackEngineSettled(mpvProbePending, player is ExoPlayer && !exoValidated) &&
            player?.let { !isExoEmbeddedSeekPending(it) && !maybeRepeatStudy(it, resumeWhenVisible) && it.reconcilePlaybackCompletion() } == true) {
            finishCompletedPlayback()
            return
        }
        player?.playWhenReady = resumeWhenVisible && !refreshing && !mpvProbePending &&
            (player !is ExoPlayer || exoValidated)
        if (::playerView.isInitialized) { handler.removeCallbacks(ticker); handler.post(ticker) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        pip?.onFocusChanged(hasFocus)
        if (!television) return
        if (!hasFocus) tvSegmentFocusGate.clearHeldKeys()
        else handler.post { if (visible && !exiting) updateSegmentSkipButton() }
    }

    override fun onPause() {
        if (!exiting && !isFinishing && pip?.keepPlayingOnPause == true) {
            if (!isInPictureInPictureMode) handler.postDelayed(pauseWithoutPip, 1000)
        } else if (visible) suspendBackgroundPlayback()
        super.onPause()
    }

    private fun suspendBackgroundPlayback() {
        if (::spec.isInitialized && ::gestures.isInitialized) capturePosition()
        suspendPlaybackCandidate = if (::spec.isInitialized && ::errorPanel.isInitialized) spec.takeIf {
            prepared && player != null && player?.playerError == null && errorPanel.visibility != View.VISIBLE &&
                player?.playbackState in setOf(Player.STATE_READY, Player.STATE_BUFFERING) &&
                !completed && !endingAfterCompletion && !exiting && !refreshing && !navigationLoading &&
                !conversionLoading && !spoilerPreparing && !mpvProbePending &&
                (player !is ExoPlayer || exoValidated)
        }?.copy(resumeMs = lastPosition) else null
        if (suspendPlaybackCandidate != null) {
            captureTrackPreferencesForReplacement()
            suspendedAudioStreamIndex = if (spec.isServerConversion) spec.selectedAudioStreamIndex else
                player?.selectedAudioStreamIndex() ?: spec.selectedAudioStreamIndex
        }
        cancelForegroundReconnect()
        stopColorSampler()
        dismissColorConsistency()
        cancelCloudSourceLifecycle(showFailure = true)
        cancelPendingExoNetworkRecovery(showFailure = true)
        exoNetworkRecoveryPolicy.interrupted()
        studyDialog?.dismiss(); studyDialog = null
        studyRepeat.resetPending()
        if (::studySecondaryOverlay.isInitialized) studySecondaryOverlay.visibility = View.GONE
        diagnosticDialog?.dismiss()
        diagnosticDialog = null
        dismissTvSubtitlePosition()
        tvSegmentFocusGate.clearHeldKeys()
        finishRemoteSeeking()
        visible = false
        hlsBackgroundAt = SystemClock.elapsedRealtime()
        hlsKeepaliveJob?.cancel(); hlsKeepaliveJob = null
        playerGestureActive = false
        unlockKeyPending = false
        handler.removeCallbacks(ticker)
        if (::playerView.isInitialized) playerView.hideController()
        hideLockControl()
        hideSegmentActions()
        if (::gestures.isInitialized) {
            resumeWhenVisible = if (endingAfterCompletion || exiting) false else
                conversionResumeWhenVisible ?: gestures.playWhenReadyBeforeSeek ?:
                    (if (mpvProbePending || (player is ExoPlayer && !exoValidated)) resumeWhenVisible
                        else player?.playWhenReady ?: resumeWhenVisible)
            if (mpvProbePending) finishMpvProbe?.invoke()
            gestures.cancelSeekGesture()?.let { lastPosition = it; pendingSeek = it }
            pendingSeek?.let { target -> player?.seekTo(target) }
            suspendPlaybackCandidate = suspendPlaybackCandidate?.copy(resumeMs = pendingSeek ?: lastPosition)
            capturePosition(); settleWatchTime(false); enqueueProgress(if (completed) "completed" else if (exiting) "stopped" else "paused")
            if (spec.isHlsConversion) pauseForHlsReplacement() else player?.pause()
        }
        pip?.refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("endingAfterCompletion", endingAfterCompletion || continuousPrevious != null)
        if (::spec.isInitialized) {
            captureTrackPreferencesForReplacement()
            fun saveTrack(key: String, preference: PlaybackTrackPreference?) {
                preference?.let { outState.putBundle(key, Bundle().apply {
                    putString("language", it.language); putString("label", it.label)
                }) }
            }
            saveTrack("suspendedAudioPreference", pendingAudioPreference)
            saveTrack("suspendedTextPreference", pendingTextPreference)
            outState.putString("suspendedEngine", enginePreferenceForContent.name)
            if (!needsForegroundReconnect && !refreshing && ::errorPanel.isInitialized && errorPanel.visibility == View.VISIBLE)
                outState.putString("suspendedPlaybackError", errorText.text.toString())
            outState.putInt("suspendedAudioStreamIndex", suspendedAudioStreamIndex ?: player?.selectedAudioStreamIndex() ?: spec.selectedAudioStreamIndex ?: -1)
            capturePosition(); outState.putString("spec", (continuousPrevious?.spec ?: spec).toJson()); outState.putLong("position", lastPosition)
            outState.putLong("duration", lastDuration); outState.putLong("watched", watchedMs); outState.putFloat("speed", speed)
            outState.putStringArrayList("watchedReached", ArrayList(watchedReached + completionGates.filterValues { it.eligible }.keys))
            val desiredPlayback = if (mpvProbePending || (player is ExoPlayer && !exoValidated)) resumeWhenVisible
                else player?.playWhenReady ?: resumeWhenVisible
            outState.putBoolean("playing", conversionResumeWhenVisible ?: if (visible)
                gestures.playWhenReadyBeforeSeek ?: desiredPlayback else resumeWhenVisible)
            outState.putBoolean("subtitles", subtitlesEnabled); outState.putInt("externalSubtitle", externalSubtitleId ?: -1)
            outState.putBoolean("subtitleManuallySelected", subtitleManuallySelected)
            outState.putString("subtitleDefaultAudioLanguage", subtitleDefaultAudioLanguage)
            outState.putBoolean("subtitleAudioDefaultOff", subtitleAudioDefaultOff)
            outState.putString("localSubtitle", localSubtitleActiveId ?: restoredLocalSubtitleId)
            outState.putInt("embeddedSubtitle", embeddedServerSubtitleId ?: -1)
            outState.putLong("subtitleOffset", subtitleOffsetMs)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        pip?.close()
        pip = null
        cancelForegroundReconnect()
        if (needsForegroundReconnect) {
            // The next Activity will own a new transport/context. Do not drain
            // an old paused packet into that newly resumed session.
            playbackAuthentication.beginRotation()
            progressDeliveryJob?.cancel()
        }
        stopColorSampler()
        dismissColorConsistency()
        studyDialog?.dismiss(); studyDialog = null
        studySecondary.release()
        dismissPictureSettings()
        dismissContinuousLoading()
        resizeNotice?.cancel()
        handler.removeCallbacksAndMessages(null); scope.cancel()
        if (::spec.isInitialized) { settleWatchTime(false); if (!isChangingConfigurations) enqueueProgress(if (completed) "completed" else "stopped") }
        presenceLifecycle.close(endSession = !isChangingConfigurations)
        releasePlayer()
        if (!isChangingConfigurations) retireUnusedHlsTransports(keepActive = false)
        updates.close(); super.onDestroy()
    }

    private fun showError(message: String) {
        hideSegmentActions()
        errorText.text = message
        errorPanel.visibility = View.VISIBLE
        pip?.refresh()
        if (television) {
            playerView.hideController()
            finishRemoteSeeking()
            errorPanel.getChildAt(1)?.requestFocus()
        }
    }
    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}
