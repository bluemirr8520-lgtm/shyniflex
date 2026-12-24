package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.PictureSettings
import io.mirr.shynigsy.player.SpatialLoadMode
import io.mirr.shynigsy.player.HdrMidtones
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MpvShaderChainTest {
    @Test fun hdrAndProtectedVideoBypassPictureCorrectionsThenRestoreStoredSdrValues() {
        val saved = PictureSettings(brightness = 8, contrast = 3, saturation = 7, sharpness = 42,
            redTone = -8, darkNoise = 2, libraryShaderId = "plezy/quality_detail", balanced = true)
        val props = mutableMapOf<String, String>()
        fun effective(eligible: Boolean = true) = effectiveMpvPictureSettings(saved, eligible, props::get)
        assertEquals(saved, effective())
        assertFalse(mpvBalancedSdrApplies(true, true, props::get)) // unknown transfer
        props["video-params/primaries"] = "bt.2020"
        props["video-params/colormatrix"] = "bt.2020-ncl"
        props["video-params/gamma"] = "pq"
        assertEquals(PictureSettings(), effective())
        assertEquals(PictureSettings(), effective(false))
        props["video-params/gamma"] = "hlg"
        assertEquals(PictureSettings(), effective())
        props["video-params/colormatrix"] = "dolbyvision"
        props["video-params/gamma"] = "bt.1886"
        assertEquals(PictureSettings(), effective()) // Dolby Vision independently disables corrections
        props["video-params/colormatrix"] = "bt.709"
        props["video-params/primaries"] = "bt.709"
        assertEquals(saved, effective())
        assertTrue(mpvBalancedSdrApplies(true, true, props::get))
        assertEquals(PictureSettings(), effective(false))
        assertEquals(saved, effective()) // bypass never rewrites the saved settings
    }
    @get:Rule val folder = TemporaryFolder()
    private val first = "shaders/plezy/fixture/first.glsl"
    private val second = "shaders/plezy/fixture/second.glsl"
    private val assets = mutableMapOf(first to "first", second to "second")
    private val catalog = mutableMapOf("chain" to listOf(second, first, second), "single" to listOf(first))
    private val posted = LinkedBlockingQueue<() -> Unit>()
    private val applied = mutableListOf<List<File>>()
    private val failed = mutableListOf<String>()
    private fun newChain() = MpvShaderChain(folder.root, { catalog[it].orEmpty() },
        { assets[it]?.byteInputStream() ?: throw FileNotFoundException() }, { MpvShaderGpu() },
        { posted.add(it) }, { applied.add(it) }, { failed.add(it) })
    private fun next() = requireNotNull(posted.poll(5, TimeUnit.SECONDS))

    @Test fun sdrControlsOnlyBlockProtectedOrLoadedHdrSources() {
        assertFalse(mpvManualSdrBlocked(false, false) { error("Unloaded") })
        assertTrue(mpvManualSdrBlocked(true, true) { error("Protected") })
        assertFalse(mpvManualSdrBlocked(true, false) { "bt.709" })
        for (transfer in listOf("pq", "hlg")) {
            assertTrue(mpvManualSdrBlocked(true, false) { transfer })
        }
        assertTrue(mpvManualSdrBlocked(true, false) { if (it.endsWith("colormatrix")) "dolbyvision" else "unknown" })
    }

    @Test fun liveHdrShaderSwapsRetainPqUntilTheLastGainIsReady() {
        val chain = newChain()
        try {
            val automatic = HdrMidtones.Profile(24)
            chain.setHdrMidtones(automatic)
            next()()
            val firstFile = applied.single().single()
            chain.setHdrMidtones(HdrMidtones.Profile(40))
            val stale = next()
            chain.setHdrMidtones(HdrMidtones.Profile(0))
            stale()
            assertTrue(chain.activeHdrMidtones)
            assertEquals(firstFile, applied.single().single())
            next()()
            assertEquals(2, applied.size)
            assertTrue(chain.activeHdrMidtones)
            assertEquals(mpvMidtoneSource(HdrMidtones.Profile(0)), applied.last().single().readText())
            chain.setHdrMidtones(automatic)
            next()()
            assertEquals(firstFile, applied.last().single())
            assertTrue(applied.all { it.size == 1 })
            chain.setHdrMidtones(HdrMidtones.Profile(12))
            val late = next()
            chain.setHdrMidtones(null)
            late()
            assertFalse(chain.activeHdrMidtones)
            assertTrue(applied.last().isEmpty())
        } finally { chain.close() }
    }

    @Test fun hdrMidtonesAreExclusiveAndDropLateOrFailedShaders() {
        val chain = newChain()
        val profile = HdrMidtones.Profile(24)
        try {
            chain.setHdrMidtones(profile)
            val stale = next()
            chain.setHdrMidtones(null)
            chain.setHdrMidtones(profile)
            stale()
            assertFalse(chain.activeHdrMidtones)
            assertTrue(applied.isEmpty())
            next()()
            assertTrue(chain.activeHdrMidtones)
            assertEquals(mpvMidtoneSource(profile), applied.last().single().readText())
            chain.setHdrMidtones(profile)
            chain.setSpatialEffects(2, sharpness = 35)
            next()()
            assertEquals(1, applied.size)
            chain.setSpatialEffects(0)
            chain.rendererFailed()
            next()()
            assertFalse(chain.activeHdrMidtones)
            assertTrue(applied.last().isEmpty())
            assertTrue(failed.isEmpty())
            chain.setHdrMidtones(null)
            chain.select("single")
            next()()
            assertEquals("first", applied.last().single().readText())
        } finally { chain.close() }
    }

    @Test fun onlyRepeatSharpnessStepsAreCoalescedAndTheyNeverPostponeResetOrOtherControls() {
        val first = PictureSettings(sharpness = 1)
        val next = first.copy(sharpness = 2)
        assertFalse(deferMpvSharpness(PictureSettings(), first, 100, 200))
        assertTrue(deferMpvSharpness(first, next, 125, 200))
        assertTrue(deferMpvSharpness(next, next.copy(sharpness = 3), 199, 200))
        assertFalse(deferMpvSharpness(next, first, 200, 200))
        assertFalse(deferMpvSharpness(next, PictureSettings(), 130, 200))
        assertFalse(deferMpvSharpness(first, next.copy(contrast = 20), 135, 200))
    }

    @Test fun sharpnessIsIndependentOfTheRedToneRangeAndWaitsForEligibleSdr() {
        val props = mutableMapOf<String, String>()
        fun detail() = mpvSdrSharpness(50, true, props::get)
        assertEquals(0, detail())
        assertEquals(0, mpvSdrSharpness(40, false) { error("No protected metadata") })
        assertEquals(0, mpvSdrSharpness(0, true) { error("Disabled") })
        for (gamma in listOf("pq", "hlg", "unknown", "v-log")) {
            props["video-params/gamma"] = gamma
            assertEquals(0, detail())
        }
        props["video-params/gamma"] = "bt.1886"
        assertEquals(50, detail())
        assertEquals(50, mpvSdrSharpness(999, true, props::get))
        assertEquals(23, mpvSdrSharpness(23, true, props::get))
        for (matrix in listOf("dolbyvision", "bt.2020-ncl")) {
            props["video-params/colormatrix"] = matrix
            assertEquals(0, detail())
        }
        props["video-params/colormatrix"] = "bt.709"
        assertEquals(50, detail())
    }

    @Test fun spatialLoadModesSwitchThreeAndFiveSamplesWithoutReplacingTheLibrary() {
        val chain = newChain()
        try {
            chain.select("single"); next().invoke()
            val library = applied.last().single()
            chain.setSpatialEffects(2, sharpness = 25)
            next().invoke()
            val full = applied.last().first()
            assertEquals(4, full.readText().split("HOOKED_texOff(").size - 1)
            chain.setSpatialEffects(2, sharpness = 25, mode = SpatialLoadMode.LIGHT)
            assertEquals(listOf(full, library), applied.last())
            next().invoke()
            val light = applied.last().first().readText()
            assertEquals(2, light.split("HOOKED_texOff(").size - 1)
            assertEquals(1, light.split("HOOKED_tex(").size - 1)
            assertTrue("lightSpatialSdr(c.rgb, left, right, 0.7, 25.0 / 50.0)" in light)
            assertTrue("return vec4(filtered, c.a);" in light)
            assertEquals(library, applied.last().last())
            chain.setSpatialEffects(2, sharpness = 25, mode = SpatialLoadMode.BYPASS)
            assertEquals(listOf(library), applied.last())
            chain.setSpatialEffects(2, sharpness = 25, mode = SpatialLoadMode.FULL)
            next().invoke()
            assertEquals(listOf(full, library), applied.last())
            assertTrue(failed.isEmpty())
        } finally { chain.close() }
    }

    @Test fun spatialBypassInvalidatesPendingJobsAndRestoresOnlyTheLatestSliderValues() {
        val chain = newChain()
        try {
            chain.setSpatialEffects(1, sharpness = 21)
            val pendingFull = next()
            chain.setSpatialEffects(1, sharpness = 21, mode = SpatialLoadMode.LIGHT)
            val pendingLight = next()
            chain.setSpatialEffects(1, sharpness = 21, mode = SpatialLoadMode.BYPASS)
            chain.setSpatialEffects(2, sharpness = 36, mode = SpatialLoadMode.BYPASS)
            pendingLight(); pendingFull()
            assertTrue(applied.isEmpty())
            chain.setSpatialEffects(2, sharpness = 36, mode = SpatialLoadMode.LIGHT)
            next().invoke()
            fun source() = applied.last().single().readText()
            assertTrue("right, 0.7, 36.0 / 50.0)" in source())
            chain.setSpatialEffects(1, sharpness = 0, mode = SpatialLoadMode.LIGHT)
            next().invoke()
            assertTrue("right, 0.4, 0.0 / 50.0)" in source())
            chain.setSpatialEffects(0, sharpness = 100, mode = SpatialLoadMode.LIGHT)
            next().invoke()
            assertTrue("right, 0.0, 50.0 / 50.0)" in source())
            chain.setSpatialEffects(0, sharpness = 0, mode = SpatialLoadMode.LIGHT)
            assertTrue(applied.last().isEmpty())
            assertTrue(failed.isEmpty())
        } finally { chain.close() }
    }

    @Test fun sharpnessAndDenoiseShareOneHookWithoutReplacingTheLibraryOrFlashingBetweenSteps() {
        val chain = newChain()
        try {
            chain.select("single"); next().invoke()
            val library = applied.last().single()
            chain.setSpatialEffects(0, sharpness = 14); next().invoke()
            val detail = applied.last().first()
            assertEquals(listOf(detail, library), applied.last())
            assertTrue("down, 14.0 / 50.0)" in detail.readText())
            assertFalse("sampleNeighbor(" in detail.readText())
            val changes = applied.size
            chain.setSpatialEffects(0, sharpness = 15)
            val stale = next()
            chain.setSpatialEffects(2, sharpness = 50)
            val latest = next()
            stale()
            assertEquals(changes, applied.size)
            latest()
            assertEquals(changes + 1, applied.size)
            val combined = applied.last().first().readText()
            assertEquals(2, applied.last().size)
            assertEquals(library, applied.last().last())
            assertEquals(1, combined.lineSequence().count { it.startsWith("//!HOOK ") })
            assertEquals(5, Regex("HOOKED_tex").findAll(combined).count())
            assertTrue("dark * 0.70" in combined)
            assertTrue("sharpenSdr(filtered, left, right, up, down, 50.0 / 50.0)" in combined)
            assertTrue("return vec4(filtered, c.a)" in combined)
            chain.setSpatialEffects(2, sharpness = 50)
            assertNull(posted.poll())
            chain.setSpatialEffects(2); next().invoke()
            assertFalse("sharpenSdr" in applied.last().first().readText())
            chain.setSpatialEffects(0, sharpness = 45)
            val pending = next()
            chain.setSpatialEffects(0)
            assertEquals(listOf(library), applied.last())
            pending()
            assertEquals(listOf(library), applied.last())
        } finally { chain.close() }
    }

    @Test fun failedSharpnessBypassesTheHookAndKeepsLibraryUntilAChangedStrengthIsRequested() {
        val chain = newChain()
        try {
            chain.select("single"); next().invoke()
            val library = applied.last().single()
            chain.setSpatialEffects(0, sharpness = 15); next().invoke()
            chain.rendererFailed(); next().invoke()
            assertEquals(listOf(library), applied.last())
            assertTrue(failed.isEmpty())
            chain.setSpatialEffects(0, sharpness = 15)
            assertNull(posted.poll())
            chain.setSpatialEffects(0, sharpness = 16); next().invoke()
            assertEquals(2, applied.last().size)
            assertEquals(library, applied.last().last())
        } finally { chain.close() }
    }

    @Test fun darkNoiseKeepsTheExistingShaderAndIsRemovedIndependently() {
        val chain = newChain()
        try {
            chain.select("single"); next().invoke()
            val preset = applied.last().single()
            chain.setSpatialEffects(1); next().invoke()
            val noise = applied.last().first()
            assertTrue(noise.readText().contains("SDR dark-area spatial noise reduction"))
            assertEquals(listOf(noise, preset), applied.last())
            chain.setSpatialEffects(2); next().invoke()
            assertNotEquals(noise, applied.last().first())
            assertEquals(preset, applied.last().last())
            chain.setSpatialEffects(0)
            assertEquals(listOf(preset), applied.last())
        } finally { chain.close() }
    }

    @Test fun darkNoiseSkipsHdrAndUnknownTransfers() {
        val props = mutableMapOf<String, String>()
        assertEquals(0, sdrDarkNoise(2, props::get))
        props["video-params/gamma"] = "bt.1886"
        assertEquals(2, sdrDarkNoise(2, props::get))
        props["video-params/primaries"] = "bt.2020"
        assertEquals(0, sdrDarkNoise(2, props::get))
        props.clear(); props["video-params/gamma"] = "pq"
        assertEquals(0, sdrDarkNoise(2, props::get))
    }

    @Test fun balancedAndNoiseWaitForKnownSdrAndNeverRunOnHdrOrProtectedFrames() {
        val props = mutableMapOf("video-params/gamma" to "pq")
        for (gamma in listOf("pq", "hlg", "unknown", "v-log")) {
            props["video-params/gamma"] = gamma
            assertFalse(mpvBalancedSdrApplies(true, true, props::get))
            assertEquals(0, sdrDarkNoise(2, props::get))
        }
        props["video-params/gamma"] = "bt.1886"
        props["video-params/primaries"] = "bt.709"
        assertTrue(mpvBalancedSdrApplies(true, true, props::get))
        assertFalse(mpvBalancedSdrApplies(true, false, props::get))
        assertFalse(mpvBalancedSdrApplies(false, true, props::get))
        props["video-params/primaries"] = "bt.2020"
        assertFalse(mpvBalancedSdrApplies(true, true, props::get))
        props.remove("video-params/primaries")
        props["video-params/colormatrix"] = "dolbyvision"
        assertFalse(mpvBalancedSdrApplies(true, true, props::get))
        assertEquals(0, sdrDarkNoise(2, props::get))
        props.clear()
        assertFalse(mpvBalancedSdrApplies(true, true, props::get))
    }

    @Test fun noiseAndBalancedUseOneFiveSampleShaderAndCanBeDisabledIndependently() {
        val chain = newChain()
        try {
            chain.select("single"); next().invoke()
            val preset = applied.last().single()
            chain.setSpatialEffects(0, balanced = true); next().invoke()
            val balancedOnly = applied.last().first()
            assertEquals(listOf(balancedOnly, preset), applied.last())
            val source = balancedOnly.readText()
            assertEquals(1, Regex("HOOKED_tex\\(").findAll(source).count())
            assertEquals(4, Regex("HOOKED_texOff\\(").findAll(source).count())
            assertFalse(source.contains("sampleNeighbor("))
            assertTrue(source.contains("balancedSdr(filtered, left, right, up, down)"))
            assertTrue(source.contains("return vec4(filtered, c.a)"))
            chain.setSpatialEffects(1, balanced = true); next().invoke()
            assertEquals(2, applied.last().size)
            assertNotEquals(balancedOnly, applied.last().first())
            assertTrue(applied.last().first().readText().contains("dark * 0.40"))
            chain.setSpatialEffects(1, balanced = false); next().invoke()
            assertEquals(2, applied.last().size)
            assertFalse(applied.last().first().readText().contains("balancedSdr("))
            chain.setSpatialEffects(0)
            assertEquals(listOf(preset), applied.last())
        } finally { chain.close() }
    }

    @Test fun aStaleBalancedJobCannotReplaceANewerIdenticalChoiceOrRestoreDisabledFilters() {
        val chain = newChain()
        try {
            chain.select("single"); next().invoke()
            val preset = applied.last().single()
            chain.setSpatialEffects(0, balanced = true)
            val first = next()
            chain.setSpatialEffects(1, balanced = true)
            val middle = next()
            chain.setSpatialEffects(0, balanced = true)
            val latest = next()
            first(); middle()
            assertEquals(listOf(preset), applied.last())
            latest()
            assertEquals(2, applied.last().size)
            chain.setSpatialEffects(2, balanced = true)
            val pending = next()
            chain.setSpatialEffects(0, balanced = false)
            pending()
            assertEquals(listOf(preset), applied.last())
        } finally { chain.close() }
    }

    @Test fun failedDarkNoiseRestoresRedToneAndPreservesTheSelectedPreset() {
        val chain = newChain()
        try {
            chain.select("single"); next().invoke()
            val preset = applied.last().single()
            chain.setRedTone(-8); next().invoke()
            val tone = applied.last().last()
            chain.setSpatialEffects(1); next().invoke()
            chain.rendererFailed(); next().invoke() // Retry without tone first.
            chain.rendererFailed(); next().invoke() // Retry without noise, restoring tone.
            assertEquals(listOf(preset, tone), applied.last())
        } finally { chain.close() }
    }

    @Test fun aFailingLibraryShaderRestoresBothIndependentEffects() {
        val chain = newChain()
        try {
            chain.select("single"); next().invoke()
            val preset = applied.last().single()
            chain.setRedTone(-8); next().invoke()
            val tone = applied.last().last()
            chain.setSpatialEffects(1); next().invoke()
            val noise = applied.last().first()
            // Renderer errors identify the whole chain, not the faulty element.
            chain.rendererFailed(); next().invoke()
            chain.rendererFailed(); next().invoke()
            chain.rendererFailed(); next().invoke()
            assertEquals(listOf(preset), applied.last())
            chain.rendererFailed(); next().invoke()
            assertEquals(listOf(noise, tone), applied.last())
            assertEquals(listOf("single"), failed)
        } finally { chain.close() }
    }

    @Test fun upscaleSkipsNativeAndLetterboxedSizesButStaysAvailableForCropping() {
        val native = ShaderFrameSize(1920, 1080, 1920, 1080)
        val up = native.copy(outputWidth = 3840, outputHeight = 2160)
        val id = "plezy/quality_upscale"
        assertTrue(native.allPassesInactive(id, mayCropOrZoom = false))
        assertFalse(native.allPassesInactive(id, mayCropOrZoom = true))
        assertFalse(up.allPassesInactive(id, mayCropOrZoom = false))
        assertTrue(native.copy(outputWidth = 2400).allPassesInactive(id, mayCropOrZoom = false))
        assertFalse(native.copy(width = 0).allPassesInactive(id, mayCropOrZoom = false))
        assertFalse(native.allPassesInactive("plezy/quality_detail", mayCropOrZoom = false))
        assertFalse(native.allPassesInactive("plezy/quality_deband", mayCropOrZoom = false))
    }

    @Test fun androidQualityWaitsForDecodedSdrAndResumesAfterHdr() {
        val props = mutableMapOf<String, String>()
        for (id in listOf("plezy/quality_upscale", "plezy/quality_detail", "plezy/quality_deband")) {
            props.clear()
            assertNull(effectivePlezyShader(id, props::get))
            props["video-params/gamma"] = "bt.1886"
            assertEquals(id, effectivePlezyShader(id, props::get))
            for (hdr in listOf("pq", "hlg", "unknown")) {
                props["video-params/gamma"] = hdr
                assertNull(effectivePlezyShader(id, props::get))
            }
            props["video-params/gamma"] = "bt.1886"
            props["video-params/primaries"] = "bt.2020"
            assertNull(effectivePlezyShader(id, props::get))
            props["video-params/primaries"] = "bt.709"
            props["video-params/colormatrix"] = "bt.2020-ncl"
            assertNull(effectivePlezyShader(id, props::get))
            props["video-params/colormatrix"] = "bt.709"
            assertEquals(id, effectivePlezyShader(id, props::get))
        }
    }

    @Test fun redBalanceChangesOnlyKnownSdrAndResumesWhenTheStreamChangesBack() {
        val props = mutableMapOf<String, String>()
        fun tone() = sdrRedTone(-8, props::get)
        assertEquals(0, tone())
        props["video-params/gamma"] = "bt.1886"
        assertEquals(-8, tone())
        for (transfer in listOf("pq", "hlg", "v-log", "unknown")) {
            props["video-params/gamma"] = transfer
            assertEquals(0, tone())
        }
        props["video-params/gamma"] = "srgb"
        for (key in listOf("primaries", "colormatrix")) {
            props["video-params/$key"] = "bt.2020-ncl"
            assertEquals(0, tone())
            props.remove("video-params/$key")
        }
        assertEquals(-8, tone())
        assertEquals(30, sdrRedTone(200, props::get))
        assertEquals(0, sdrRedTone(0) { error("Neutral should not inspect metadata") })
    }

    @Test fun sdrBalanceAndPresetsCanEachBeAdjustedOrRemovedWithoutLosingTheOther() {
        val chain = newChain()
        try {
            chain.setRedTone(-8)
            next().invoke()
            val cool = applied.last().single()
            assertTrue(cool.readText().contains("c.r = clamp(c.r + (8.0 / 100.0) * (dot(c.gb, vec2(0.75, 0.25)) - c.r), 0.0, 1.0)"))
            chain.select("single")
            next().invoke()
            val preset = applied.last().first()
            assertEquals(listOf(preset, cool), applied.last())
            chain.setRedTone(10)
            val outdated = next()
            chain.setRedTone(20)
            val current = next()
            outdated()
            assertEquals(listOf(preset, cool), applied.last())
            current()
            val warm = applied.last().last()
            assertTrue(warm.readText().contains("(-20.0 / 100.0)"))
            chain.select(null)
            assertEquals(listOf(warm), applied.last())
            chain.setRedTone(0)
            assertTrue(applied.last().isEmpty())
        } finally { chain.close() }
    }

    @Test fun anonymousBalanceErrorRetriesThePresetBeforeReportingLibraryFailure() {
        val chain = newChain()
        try {
            chain.select("single")
            next().invoke()
            val preset = applied.last().single()
            chain.setRedTone(-8)
            next().invoke()
            val balance = applied.last().last()
            chain.rendererFailed()
            next().invoke()
            assertEquals(listOf(preset), applied.last())
            assertTrue(failed.isEmpty())
            chain.rendererFailed()
            next().invoke()
            assertEquals(listOf("single"), failed)
            assertEquals(listOf(balance), applied.last())
            chain.rendererFailed()
            next().invoke()
            assertTrue(applied.last().isEmpty())
            assertEquals(listOf("single"), failed)
        } finally { chain.close() }
    }

    @Test fun disabledAndRetiredShadersRemainOffEvenForDecodedSdr() {
        assertNull(effectivePlezyShader(null) { error("Off should not inspect video metadata") })
        assertNull(effectivePlezyShader("plezy/nvscaler", mapOf("video-params/gamma" to "bt.1886")::get))
    }

    @Test fun originalChainOrderAndRepeatedPathsSurviveLiveEnableAndDisable() {
        val chain = newChain()
        try {
            chain.select("chain")
            assertTrue(applied.isEmpty())
            next().invoke()
            val custom = applied.single()
            assertEquals(listOf("second", "first", "second"), custom.map { it.readText() })
            assertEquals(custom[0], custom[2])
            repeat(10) { chain.select("chain") }
            assertNull(posted.poll())
            assertEquals(1, applied.size)
            assertEquals(custom, applied.last())
            chain.select(null)
            assertTrue(applied.last().isEmpty())
            assertTrue(failed.isEmpty())
        } finally { chain.close() }
    }

    @Test fun rapidlyChangedAndReleasedSelectionsIgnoreAlreadyPostedResults() {
        val chain = newChain()
        try {
            chain.select("single")
            val old = next()
            chain.select("chain")
            val replacement = next()
            old()
            assertTrue(applied.isEmpty())
            chain.select(null)
            replacement()
            assertTrue(applied.isEmpty())
            chain.select("chain")
            val afterRelease = next()
            chain.close()
            afterRelease()
            assertTrue(applied.isEmpty())
            assertTrue(failed.isEmpty())
        } finally { chain.close() }
    }

    @Test fun missingObsoleteOrUnsafePathsNeverApplyAPartialChain() {
        catalog["missing"] = listOf(first, "shaders/plezy/missing.glsl")
        catalog["unsafe"] = listOf("shaders/plezy/../escape.glsl")
        assets["shaders/plezy/../escape.glsl"] = "unsafe"
        catalog["obsolete"] = listOf("shaders/previous/old.glsl")
        assets["shaders/previous/old.glsl"] = "old content"
        val chain = newChain()
        try {
            for (id in listOf("missing", "unsafe", "obsolete", "unknown")) {
                chain.select(id)
                next().invoke()
            }
            assertEquals(listOf("missing", "unsafe", "obsolete", "unknown"), failed)
            assertTrue(applied.isEmpty())
        } finally { chain.close() }
    }

    @Test fun replacementApkContentGetsANewImmutablePathAndRepairsACorruptCopy() {
        fun install(): File {
            val chain = newChain()
            return try {
                chain.select("single")
                next().invoke()
                applied.last().single()
            } finally { chain.close() }
        }
        val old = install()
        assets[first] = "new revision"
        val updated = install()
        assertNotEquals(old, updated)
        assertEquals("first", old.readText())
        updated.writeText("bad revision")
        assertEquals(updated, install())
        assertEquals("new revision", updated.readText())
    }

    @Test fun upgradeRemovesOnlyThePreviousPlayerGeneratedFiles() {
        val oldDirectory = folder.newFolder("mpv-shader-library")
        val generated = oldDirectory.resolve("a".repeat(64) + ".glsl").apply { writeText("old") }
        val other = oldDirectory.resolve("unrelated.txt").apply { writeText("keep") }
        val previous = folder.newFolder("mpv-plezy-shaders")
        previous.resolve("b".repeat(64) + ".glsl").writeText("obsolete")
        previous.resolve("shader-987654.tmp").writeText("incomplete")
        val previousV2 = folder.newFolder("mpv-plezy-shaders-v2")
        previousV2.resolve("d".repeat(64) + ".glsl").writeText("obsolete")
        val active = folder.newFolder(MPV_SHADER_CACHE_DIR).resolve("c".repeat(64) + ".glsl")
        active.writeText("current")
        val oldDenoise = folder.newFile("playback-denoise-3.glsl")
        val chain = newChain()
        try {
            chain.discardPreviousShaderCache(folder.root)
            chain.select("single")
            next().invoke()
            assertFalse(generated.exists())
            assertFalse(previous.exists())
            assertFalse(previousV2.exists())
            assertEquals("current", active.readText())
            assertFalse(oldDenoise.exists())
            assertTrue(other.isFile)
            assertTrue(applied.single().single().isFile)
        } finally { chain.close() }
    }

    @Test fun compilerFailureDisablesOnlyTheCurrentLibraryAndObsoleteDiagnosticsAreIgnored() {
        val chain = newChain()
        try {
            chain.select("chain")
            next().invoke()
            chain.rendererFailed()
            val stale = next()
            chain.select("single")
            next().invoke()
            stale()
            assertTrue(failed.isEmpty())
            chain.rendererFailed()
            next().invoke()
            assertTrue(applied.last().isEmpty())
            assertEquals(listOf("single"), failed)
        } finally { chain.close() }
    }

    @Test fun textureAllocationFailureRemovesOnlyTheLibraryShader() {
        val preset = "single"
        val chain = newChain()
        try {
            chain.setSpatialEffects(1)
            next().invoke()
            val noise = applied.last().single()
            chain.select(preset)
            next().invoke()
            assertEquals("first", applied.last().last().readText())
            val failure = mpvShaderFailure("OpenGL error OUT_OF_MEMORY.")
            assertEquals(MpvShaderFailure.TEXTURE_ALLOCATION, failure)
            assertEquals(failure, mpvShaderFailure("Error: texture could not be created."))
            assertEquals(MpvShaderFailure.SHADER, mpvShaderFailure("shader compile log (status=0):"))
            assertNull(mpvShaderFailure("unrelated renderer diagnostic"))
            chain.rendererFailed(requireNotNull(failure))
            next().invoke()
            assertEquals(listOf(noise), applied.last())
            assertEquals(listOf(preset), failed)
        } finally { chain.close() }
    }

    @Test fun shaderRequirementsUseTheRealWorkgroupLimitsTextureSizeAndRequiredExtensions() {
        val gpu = MpvShaderGpu(3, 128, 128, 128, 4096, 256)
        gpu.checkRequirements("//!COMPUTE 16 8")
        gpu.checkRequirements("#extension GL_EXT_optional : enable")
        gpu.checkRequirements("//!TEXTURE LUT\n//!SIZE 4 64\n//!FORMAT rgba32f\n//!FILTER NEAREST")
        for (source in listOf("//!COMPUTE 32 24 256 1", "//!COMPUTE 16 16", "//!SIZE 2 2 512",
                "#extension GL_EXT_required : require", "//!TEXTURE LUT\n//!SIZE 4 64\n//!FORMAT rgba32f\n//!FILTER LINEAR")) {
            assertThrows(IllegalArgumentException::class.java) { gpu.checkRequirements(source) }
        }
        assertThrows(IllegalArgumentException::class.java) { MpvShaderGpu().checkRequirements("textureGatherOffset(tex, pos, off, 0)") }
    }
}
