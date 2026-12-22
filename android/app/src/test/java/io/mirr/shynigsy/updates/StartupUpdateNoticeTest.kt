package io.mirr.shynigsy.updates

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class StartupUpdateNoticeTest {
    private val checking = UpdateState(UpdatePhase.CHECKING)
    private val download = checking.startDownload("1.2.3", incomplete = false, automatic = true)
    private val ready = download.copy(phase = UpdatePhase.READY, automaticInstallPending = true, percent = 100)

    @Test fun onlyADetectedUpdateInterruptsStartupAndIncludesItsVersion() {
        assertFalse(checking.visible)
        assertTrue(download.visible)
        assertEquals(UpdatePhase.DOWNLOADING, download.phase)
        assertEquals("1.2.3", download.version)
        assertTrue(download.copy(percent = 35).visible)
        assertTrue(checking.startDownload("1.2.3", incomplete = true, automatic = true).visible)
    }

    @Test fun manualCheckCanBeDismissedBeforeTheVersionArrives() {
        assertFalse(checking.startDownload("1.2.3", false, automatic = false).visible)
        assertTrue(checking.copy(visible = true).startDownload("1.2.3", false, automatic = false).visible)
    }

    @Test fun mobileAndTvWaitForPlaybackPipWritesAndAccountPromptsButNotArtwork() {
        assertEquals(UpdateWindow.IDLE, updateWindow(false, false, false, false, false))
        assertEquals(UpdateWindow.NOTICE, updateWindow(false, false, false, true, false))
        assertEquals(UpdateWindow.BLOCKED, updateWindow(true, false, false, false, false))
        assertEquals(UpdateWindow.BLOCKED, updateWindow(false, true, false, false, false))
        assertEquals(UpdateWindow.BLOCKED, updateWindow(false, false, true, true, false))
        assertEquals(UpdateWindow.BLOCKED, updateWindow(false, false, false, false, true))
    }

    @Test fun showsProgressWhileLoadingAndDefersUntilPlayerCloses() = runBlocking {
        val state = MutableStateFlow(UpdateState())
        val window = MutableStateFlow(UpdateWindow.NOTICE)
        val dialog = Channel<UpdateState>(Channel.UNLIMITED)
        val task = launch {
            AutomaticUpdateSchedule().observe(state, window, { 0L }, { dialog.trySend(it) },
                { state.value = download }, { error("No installation during download") })
        }
        withTimeout(5_000) {
            assertFalse(dialog.receive().visible)
            assertEquals(download, dialog.receive())
            window.value = UpdateWindow.BLOCKED
            assertFalse(dialog.receive().visible)
            state.value = download.copy(percent = 73)
            assertFalse(dialog.receive().visible)
            window.value = UpdateWindow.IDLE
            assertEquals(73, dialog.receive().percent)
            task.cancelAndJoin()
            assertFalse(dialog.receive().visible)
        }
    }

    @Test fun laterCancelsAutomaticLaunchEvenWithCachedApk() = runBlocking {
        val state = MutableStateFlow(ready)
        val window = MutableStateFlow(UpdateWindow.IDLE)
        val dialog = Channel<UpdateState>(Channel.UNLIMITED)
        val task = launch {
            AutomaticUpdateSchedule().observe(state, window, { 0L }, { dialog.trySend(it) },
                { error("No second download") }, { error("Later must prevent install") })
        }
        withTimeout(5_000) {
            assertEquals(ready, dialog.receive())
            state.value = ready.copy(visible = false, automaticInstallPending = false)
            assertFalse(dialog.receive().visible)
            window.value = UpdateWindow.BLOCKED
            assertFalse(dialog.receive().visible)
            window.value = UpdateWindow.IDLE
            assertFalse(dialog.receive().visible)
            task.cancelAndJoin()
        }
    }

    @Test fun cachedUpdateShowsNoticeBeforeOneSafeAutomaticInstall() = runBlocking {
        val state = MutableStateFlow(ready)
        val window = MutableStateFlow(UpdateWindow.NOTICE)
        val dialog = Channel<UpdateState>(Channel.UNLIMITED)
        var installs = 0
        val task = launch {
            AutomaticUpdateSchedule().observe(state, window, { 0L }, { dialog.trySend(it) },
                { error("Do not look up an already verified APK again") }, {
                    installs++
                    state.value = ready.copy(phase = UpdatePhase.INSTALLING, automaticInstallPending = false)
                })
        }
        withTimeout(8_000) {
            assertEquals(ready, dialog.receive())
            window.value = UpdateWindow.IDLE
            assertEquals(ready, dialog.receive())
            assertEquals(0, installs)
            window.value = UpdateWindow.BLOCKED
            assertFalse(dialog.receive().visible)
            window.value = UpdateWindow.IDLE
            assertEquals(ready, dialog.receive())
            assertEquals(UpdatePhase.INSTALLING, dialog.receive().phase)
            assertEquals(1, installs)
            task.cancelAndJoin()
        }
    }
}
