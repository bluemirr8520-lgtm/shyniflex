package io.mirr.shynigsy.updates

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UpdateReadyCacheTest {
    @Test fun evictedApkOffersRetryAndOnlyTheNewFileCanBeInstalled() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as Application
        check(app.packageName.endsWith(".spoilerqa") || app.packageName.endsWith(".debug"))
        val fixture = File.createTempFile("update-eviction-", ".fixture", app.cacheDir)
        val store = ViewModelStore()
        var downloads = 0
        val source = object : UpdateSource {
            override suspend fun latest(installed: Long) = UpdateCandidate(app.packageName, installed + 1L,
                "fixture", "0".repeat(64), UpdateAsset("test.apk", "https://example.invalid/test.apk", 1L))
            override suspend fun download(candidate: UpdateCandidate, progress: (Int) -> Unit): File {
                fixture.writeBytes(byteArrayOf((++downloads).toByte()))
                return fixture
            }
            override fun verify(file: File, candidate: UpdateCandidate) {
                check(file.readBytes().single().toInt() == 2)
            }
        }
        lateinit var model: UpdateViewModel
        try {
            instrumentation.runOnMainSync {
                model = ViewModelProvider(store, object : ViewModelProvider.Factory {
                    override fun <T : ViewModel> create(modelClass: Class<T>): T =
                        modelClass.cast(UpdateViewModel(app, source))!!
                })[UpdateViewModel::class.java]
                model.checkOnStartup()
                assertEquals(UpdatePhase.READY, model.state.value.phase)
                assertTrue(model.state.value.visible)
                assertEquals("fixture", model.state.value.version)
                assertTrue(model.state.value.automaticInstallPending)
            }
            assertTrue(fixture.delete())
            instrumentation.runOnMainSync {
                assertNull(model.beginInstall(automatic = true))
                assertEquals(UpdatePhase.ERROR, model.state.value.phase)
                assertTrue(model.state.value.visible)
                assertFalse(model.state.value.automaticInstallPending)
                assertNull(model.activeInstallAttempt())
                model.check(manual = true)
                assertEquals(2, downloads)
                assertEquals(UpdatePhase.READY, model.state.value.phase)
                assertNull(model.beginInstall(automatic = true))
                assertNotNull(model.beginInstall(automatic = false))
            }
            assertEquals(fixture, runBlocking { model.verifiedFile() })
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            fixture.delete()
        }
    }
}
