package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.DeviceColorCalibration
import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.deviceColorMatrix
import java.io.File
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MpvDeviceColorTest {
    @get:Rule val folder = TemporaryFolder()
    private val posted = LinkedBlockingQueue<() -> Unit>()
    private val applied = mutableListOf<List<File>>()
    private val unavailable = mutableListOf<String>()
    private var calibrationFailures = 0
    private val cool = DeviceColorCalibration(temperature = -8, tint = 3)
    private val warm = DeviceColorCalibration(temperature = 7, brightness = 2)
    private fun chain(directory: File = folder.root) = MpvShaderChain(directory,
        { listOf("shaders/plezy/example.glsl") }, { "library".byteInputStream() }, { MpvShaderGpu() },
        { posted.add(it) }, { applied.add(it) }, { unavailable.add(it) },
        deviceColorUnavailable = { calibrationFailures++ })
    private fun next() = requireNotNull(posted.poll(5, TimeUnit.SECONDS))
    private fun sdr() = mutableMapOf("video-params/gamma" to "bt.1886",
        "video-params/primaries" to "bt.709", "video-params/colormatrix" to "bt.709")

    @Test fun onlyConfirmedEligibleSdrAppliesTheStoredDeviceCalibration() {
        val properties = sdr()
        fun effective(eligible: Boolean = true, protectedContent: Boolean = false) =
            effectiveMpvDeviceColor(cool, eligible, protectedContent, properties::get)
        assertNull(mpvColorMatchingSupportNote(true, false, properties::get))
        assertEquals(cool, effective())
        assertTrue(effective(false).isNeutral)
        assertTrue(effective(protectedContent = true).isNeutral)
        for (gamma in listOf("pq", "hlg", "unknown", "v-log")) {
            properties["video-params/gamma"] = gamma
            assertTrue(effective().isNeutral)
            assertNotNull(mpvColorMatchingSupportNote(true, false, properties::get))
        }
        properties["video-params/gamma"] = "bt.1886"
        for (primaries in listOf("bt.2020", "display-p3", "dci-p3", "unknown")) {
            properties["video-params/primaries"] = primaries
            assertTrue(effective().isNeutral)
        }
        properties.remove("video-params/primaries")
        assertTrue(effective().isNeutral)
        properties.putAll(sdr())
        properties["video-params/colormatrix"] = "dolbyvision"
        assertTrue(effective().isNeutral)
        properties["video-params/colormatrix"] = "bt.2020-ncl"
        assertTrue(effective().isNeutral)
        properties.putAll(sdr())
        assertEquals(cool, effective()) // HDR bypass never rewrites the stored profile.
    }

    @Test fun hdrBypassesAllSdrCorrectionsAndRestoresThemWhenSdrResumes() {
        val properties = sdr()
        val saved = PictureSettings(brightness = 7, contrast = 4, saturation = -15, sharpness = 8,
            darkNoise = 2, libraryShaderId = "plezy/quality_detail", deviceColor = cool, colorMatching = true)
        for ((transfer, matrix) in listOf("pq" to "bt.2020-ncl", "hlg" to "bt.2020-ncl", "bt.1886" to "dolbyvision")) {
            properties["video-params/gamma"] = transfer
            properties["video-params/colormatrix"] = matrix
            assertTrue(mpvHdrVideo(properties::get))
            assertEquals(PictureSettings(), effectiveMpvPictureSettings(saved, true, properties::get))
            assertNull(effectivePlezyShader(saved.libraryShaderId, properties::get))
            assertEquals(0, mpvSdrSharpness(saved.sharpness, true, properties::get))
            assertEquals(0, sdrDarkNoise(saved.darkNoise, properties::get))
            assertTrue(effectiveMpvDeviceColor(cool, true, false, properties::get).isNeutral)
        }
        properties.putAll(sdr())
        assertEquals(saved, effectiveMpvPictureSettings(saved, true, properties::get))
        assertEquals(saved.libraryShaderId, effectivePlezyShader(saved.libraryShaderId, properties::get))
    }

    @Test fun outputShaderUsesTheSharedAffineMatrixWithoutChangingAlphaGeometryOrLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val source = mpvDeviceColorShaderSource(cool)
            assertTrue(source.startsWith("//!HOOK OUTPUT\n//!BIND HOOKED\n"))
            assertEquals(1, Regex("HOOKED_tex\\(").findAll(source).count())
            assertFalse(source.contains("//!WIDTH"))
            assertFalse(source.contains("//!HEIGHT"))
            assertFalse(source.contains("//!PARAM"))
            assertTrue(source.contains("return vec4(clamp(calibrated, 0.0, 1.0), c.a)"))
            val values = Regex("mat4\\(([^)]*)\\)").find(source)!!.groupValues[1]
                .split(',').map { it.trim().toFloat() }.toFloatArray()
            assertArrayEquals(deviceColorMatrix(cool), values, 0f)
        } finally { Locale.setDefault(previous) }
    }

    @Test fun calibrationIsLastAndUnchangedProfileNeverRebuildsTheShaderChain() {
        val chain = chain()
        try {
            chain.select("example"); next().invoke()
            val library = applied.last().single()
            chain.setSpatialEffects(1, true); next().invoke()
            val noise = applied.last().first()
            chain.setRedTone(-3); next().invoke()
            val tone = applied.last().last()
            chain.setDeviceColor(cool)
            assertFalse(chain.deviceColorReady(cool))
            next().invoke()
            assertTrue(chain.deviceColorReady(cool))
            val calibration = applied.last().last()
            assertEquals(listOf(noise, library, tone, calibration), applied.last())
            assertTrue(calibration.readText().startsWith("//!HOOK OUTPUT"))
            val changes = applied.size
            repeat(10) { chain.setDeviceColor(cool) }
            assertEquals(changes, applied.size)
            assertNull(posted.poll(100, TimeUnit.MILLISECONDS))
            chain.setDeviceColor(DeviceColorCalibration())
            assertEquals(listOf(noise, library, tone), applied.last())
            assertTrue(chain.deviceColorReady(DeviceColorCalibration()))
            assertFalse(chain.deviceColorReady(cool))
        } finally { chain.close() }
    }

    @Test fun liveDeviceColorCoalescesOnlyRepeatedProfileEdits() {
        val off = PictureSettings()
        val initial = off.copy(deviceColor = cool)
        val next = initial.copy(deviceColor = warm)
        assertFalse(deferMpvDeviceColor(off, initial, 110, 200))
        assertTrue(deferMpvDeviceColor(initial, next, 110, 200))
        assertTrue(deferMpvDeviceColor(next, initial, 199, 200))
        assertFalse(deferMpvDeviceColor(initial, next, 200, 200))
        assertFalse(deferMpvDeviceColor(initial, off, 125, 200))
        assertFalse(deferMpvDeviceColor(initial, next.copy(contrast = 3), 125, 200))
    }

    @Test fun liveCalibrationReplacesAtomicallyAndReadinessTracksTheInstalledProfile() {
        val chain = chain()
        try {
            chain.setDeviceColor(cool)
            next()()
            val before = applied.single().single()
            chain.setDeviceColor(warm)
            val install = next()
            assertFalse(chain.deviceColorReady(cool))
            assertFalse(chain.deviceColorReady(warm))
            assertEquals(before, applied.single().single())
            install()
            assertEquals(2, applied.size)
            assertEquals(mpvDeviceColorShaderSource(warm), applied.last().single().readText())
            assertTrue(chain.deviceColorReady(warm))

            chain.setDeviceColor(cool)
            val replace = next()
            chain.rendererFailed()
            next()() // The failure belongs to the installed warm hook.
            assertEquals(0, calibrationFailures)
            assertFalse(chain.deviceColorReady(cool))
            replace()
            assertTrue(chain.deviceColorReady(cool))
            assertEquals(before, applied.last().single())
        } finally { chain.close() }
    }

    @Test fun liveDeviceColorCacheIsBoundedAndRebuildsEvictedProfiles() {
        val dir = folder.newFolder("device-color-v1")
        val unrelated = File(dir, "f".repeat(64) + ".glsl").apply { writeText("unrelated") }
        unrelated.setLastModified(1000L)
        val chain = chain()
        fun profile(index: Int) = DeviceColorCalibration(temperature = index % 41 - 20, brightness = 1 + index / 41)
        try {
            for (index in 0..MPV_DEVICE_COLOR_CACHE_LIMIT) {
                chain.setDeviceColor(profile(index))
                next()()
                assertTrue(chain.deviceColorReady(profile(index)))
            }
            val first = applied.first().single()
            assertFalse(first.exists())
            chain.setDeviceColor(profile(0))
            next()()
            assertEquals(first, applied.last().single())
            assertEquals(mpvDeviceColorShaderSource(profile(0)), first.readText())
            assertEquals("unrelated", unrelated.readText())
            assertEquals(MPV_DEVICE_COLOR_CACHE_LIMIT, dir.listFiles()!!.count { it != unrelated })
        } finally { chain.close() }
    }

    @Test fun oldAsyncResultsCannotOverrideNewerProfileDisableOrClosure() {
        val chain = chain()
        try {
            chain.select("example"); next().invoke()
            val library = applied.last().single()
            chain.setDeviceColor(cool); val oldCool = next()
            chain.setDeviceColor(warm); val oldWarm = next()
            chain.setDeviceColor(cool); val latestCool = next()
            oldCool(); oldWarm()
            assertEquals(listOf(library), applied.last())
            latestCool()
            assertEquals(2, applied.last().size)
            chain.setDeviceColor(warm); val pending = next()
            chain.setDeviceColor(DeviceColorCalibration())
            pending()
            assertEquals(listOf(library), applied.last())
            chain.setDeviceColor(cool); val closing = next()
            chain.close()
            val changes = applied.size
            closing()
            assertEquals(changes, applied.size)
        } finally { chain.close() }
    }

    @Test fun rendererFailureBypassesCalibrationOnceAndKeepsTheSelectedLibrary() {
        val chain = chain()
        try {
            chain.select("example"); next().invoke()
            val library = applied.last().single()
            chain.setDeviceColor(cool); next().invoke()
            chain.rendererFailed(); next().invoke()
            assertEquals(listOf(library), applied.last())
            assertFalse(chain.deviceColorReady(cool))
            assertEquals(1, calibrationFailures)
            assertTrue(unavailable.isEmpty())
            chain.setDeviceColor(cool)
            chain.select("example")
            assertEquals(listOf(library), applied.last())
            assertNull(posted.poll(100, TimeUnit.MILLISECONDS))
            chain.setDeviceColor(warm); next().invoke()
            assertEquals(2, applied.last().size) // An explicit different profile can be tried.
        } finally { chain.close() }
    }

    @Test fun anUnwritableCalibrationCacheIsReportedWithoutInstallingAnyBrokenPath() {
        val chain = chain(folder.newFile("not-a-directory"))
        try {
            chain.setDeviceColor(cool); next().invoke()
            assertEquals(1, calibrationFailures)
            assertTrue(applied.isEmpty())
            chain.setDeviceColor(cool)
            assertNull(posted.poll(100, TimeUnit.MILLISECONDS))
        } finally { chain.close() }
    }
}
