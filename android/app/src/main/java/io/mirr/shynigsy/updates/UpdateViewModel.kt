package io.mirr.shynigsy.updates

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal enum class UpdatePhase { IDLE, CHECKING, DOWNLOADING, READY, INSTALLING, CURRENT, ERROR }
internal data class UpdateState(val phase: UpdatePhase = UpdatePhase.IDLE, val visible: Boolean = false,
    val percent: Int = 0, val version: String? = null, val message: String = "",
    val automaticInstallPending: Boolean = false, val installAttempt: Long = 0L)

internal fun UpdateState.startDownload(versionName: String, incomplete: Boolean, automatic: Boolean) =
    copy(phase = UpdatePhase.DOWNLOADING, visible = visible || automatic, version = versionName,
        message = if (incomplete) "일부 릴리스를 확인하지 못했습니다. 찾은 새 버전을 내려받고 있습니다."
            else "설치 파일을 내려받고 있습니다.")

internal class UpdateViewModel @JvmOverloads constructor(application: Application,
    private val service: UpdateSource = GitHubUpdates(application)) : AndroidViewModel(application) {
    private val current = installedVersion(application)
    private val mutable = MutableStateFlow(UpdateState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var ready: Pair<UpdateCandidate, File>? = null
    private val schedule = AutomaticUpdateSchedule()
    private var automaticInstallAllowed = false
    private var installSequence = 0L

    private val dialog = MutableStateFlow(UpdateState())
    val dialogState = dialog.asStateFlow()

    suspend fun checkWhileResumed(windows: Flow<UpdateWindow>, install: () -> Unit) =
        schedule.observe(state, windows, SystemClock::elapsedRealtime, { dialog.value = it }, ::checkOnStartup, install)

    fun checkOnStartup() {
        val now = SystemClock.elapsedRealtime()
        if (schedule.waitMs(mutable.value, now, now) != 0L) return
        checkForUpdate(manual = false, installAutomatically = true)
    }

    fun check(manual: Boolean = false) {
        if (!manual) { checkOnStartup(); return }
        checkForUpdate(manual = true, installAutomatically = false)
    }

    private fun checkForUpdate(manual: Boolean, installAutomatically: Boolean) {
        if (manual) automaticInstallAllowed = false
        if (mutable.value.phase == UpdatePhase.INSTALLING) return
        if (ready?.second?.isFile == true) {
            if (manual) mutable.update { it.copy(phase = UpdatePhase.READY, visible = true, automaticInstallPending = false) }
            return
        }
        if (job?.isActive == true) { if (manual) mutable.update { it.copy(visible = true, automaticInstallPending = false) }; return }
        automaticInstallAllowed = installAutomatically
        mutable.value = UpdateState(UpdatePhase.CHECKING, manual, message = "새 버전을 확인하고 있습니다")
        job = viewModelScope.launch {
            try {
                val candidate = service.latest(current)
                if (candidate == null) {
                    schedule.finished(SystemClock.elapsedRealtime(), success = true)
                    mutable.update { it.copy(phase = UpdatePhase.CURRENT, message = "최신 버전을 사용 중입니다") }
                } else {
                    mutable.update { it.startDownload(candidate.versionName, candidate.incompleteScan, automaticInstallAllowed) }
                    val file = service.download(candidate) { percent -> mutable.update { it.copy(percent = percent) } }
                    ready = candidate to file
                    schedule.finished(SystemClock.elapsedRealtime(), success = true)
                    mutable.value = UpdateState(UpdatePhase.READY, mutable.value.visible, 100, candidate.versionName,
                        if (candidate.incompleteScan) "일부 릴리스를 확인하지 못했습니다. 찾은 새 버전을 설치할 수 있습니다."
                        else if (automaticInstallAllowed) "곧 설치 화면이 열립니다. 미루려면 ‘나중에’를 선택하세요."
                        else "설치하면 계정과 설정이 유지됩니다.",
                        automaticInstallPending = automaticInstallAllowed)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                schedule.finished(SystemClock.elapsedRealtime(), success = false)
                mutable.update { it.copy(phase = UpdatePhase.ERROR,
                    message = updateFailureMessage(it.phase)) }
            }
        }
    }

    fun dismiss() {
        automaticInstallAllowed = false
        mutable.update { it.copy(visible = false, automaticInstallPending = false,
            message = if (it.phase == UpdatePhase.READY) "업데이트 메뉴에서 설치할 수 있습니다." else it.message,
            phase = if (it.phase == UpdatePhase.INSTALLING) UpdatePhase.READY else it.phase) }
    }

    /** Consume before opening Android settings/installer so returning or cancelling cannot loop. */
    fun beginInstall(automatic: Boolean): Long? {
        val snapshot = mutable.value
        if (snapshot.phase != UpdatePhase.READY ||
            (automatic && !snapshot.automaticInstallPending)) return null
        // Android may reclaim cacheDir while the installer or the player is open.
        if (ready?.second?.isFile != true) {
            archiveUnavailable()
            return null
        }
        automaticInstallAllowed = false
        val attempt = ++installSequence
        mutable.value = snapshot.copy(phase = UpdatePhase.INSTALLING, visible = true,
            automaticInstallPending = false, installAttempt = attempt, message = "설치 파일을 확인하고 있습니다")
        return attempt
    }

    fun activeInstallAttempt(): Long? = mutable.value.takeIf { it.phase == UpdatePhase.INSTALLING }?.installAttempt
    fun isInstallCurrent(attempt: Long): Boolean = activeInstallAttempt() == attempt
    fun installerOpened(attempt: Long) { if (isInstallCurrent(attempt)) mutable.update { it.copy(visible = false) } }

    /** Only preparation may be deferred. Once an Android screen has opened, its result owns the attempt. */
    fun deferInstall(attempt: Long) {
        if (isInstallCurrent(attempt)) mutable.update { it.copy(phase = UpdatePhase.READY, visible = false,
            automaticInstallPending = true) }
    }

    fun installerReturned() {
        if (mutable.value.phase == UpdatePhase.INSTALLING) mutable.update { it.copy(phase = UpdatePhase.READY,
            visible = false, automaticInstallPending = false,
            message = "설치하지 않았다면 업데이트 메뉴에서 다시 설치할 수 있습니다.") }
    }

    fun installError(message: String, attempt: Long? = null) {
        if (attempt != null && !isInstallCurrent(attempt)) return
        mutable.update { it.copy(phase = if (ready?.second?.isFile == true) UpdatePhase.READY else UpdatePhase.ERROR,
            visible = true, automaticInstallPending = false, message = message) }
    }

    private fun archiveUnavailable() {
        ready = null
        automaticInstallAllowed = false
        schedule.finished(SystemClock.elapsedRealtime(), success = false)
        mutable.value = UpdateState(UpdatePhase.ERROR, true, message = "설치 파일을 다시 받아야 합니다. 다시 확인해 주세요.")
    }

    suspend fun verifiedFile(): File? = withContext(Dispatchers.Main.immediate) {
        val pending = ready
        if (pending == null) {
            if (mutable.value.phase == UpdatePhase.INSTALLING) archiveUnavailable()
            return@withContext null
        }
        val (candidate, file) = pending
        val valid = withContext(Dispatchers.IO) {
            try { service.verify(file, candidate); true }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { file.delete(); false }
        }
        // Invalidate the cached reference and the UI together, even after rotation.
        if (pending !== ready) return@withContext null
        if (!valid) archiveUnavailable()
        file.takeIf { valid }
    }
}
