package io.mirr.shynigsy.player.mpv

import io.mirr.shynigsy.player.PictureSettings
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
            redTone = -8, darkNoise = 2, libraryShaderId = "plezy/nvscaler", balanced = true)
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

    @Test fun realtimeProfileKeepsTheRequestedIdAndCanReturnToTheExactOriginalChain() {
        catalog[PLEZY_NVSCALER_ID] = catalog.getValue("chain")
        val chain = newChain()
        try {
            chain.setRedTone(-8); next().invoke()
            val color = applied.last().single()
            chain.select(PLEZY_NVSCALER_ID); next().invoke()
            val original = applied.last()
            chain.select(PLEZY_NVSCALER_ID, useRealtime = true); next().invoke()
            assertEquals(2, applied.last().size)
            assertTrue(applied.last().first().readText().contains("Android realtime luminance detail"))
            assertEquals(color, applied.last().last())
            chain.select(PLEZY_NVSCALER_ID); next().invoke()
            assertEquals(original, applied.last())
            assertTrue(failed.isEmpty())
        } finally { chain.close() }
    }

    @Test fun lightweightStartupNeverReadsHeavyAssetsAndRepeatedSelectionsDoNotReapply() {
        val id = PLEZY_NVSCALER_ID
        var opened = 0
        val chain = MpvShaderChain(folder.root, { if (it == id) listOf(first, second) else emptyList() },
            { opened++; assets.getValue(it).byteInputStream() }, { MpvShaderGpu() },
            { posted.add(it) }, { applied.add(it) }, { failed.add(it) })
        try {
            chain.select(id, useRealtime = true); next().invoke()
            assertTrue(applied.last().single().readText().contains("Android realtime luminance detail"))
            val count = applied.size
            repeat(10) { chain.select(id, useRealtime = true) }
            assertEquals(count, applied.size)
            assertNull(posted.poll())
            assertEquals(0, opened)
            val previous = applied.toList()
            chain.select(id, useRealtime = false)
            assertEquals(previous, applied)
            next().invoke()
            assertEquals(previous.size + 1, applied.size)
            assertEquals(2, opened)
            assertEquals(listOf("first", "second"), applied.last().map { it.readText() })
            assertTrue(failed.isEmpty())
        } finally { chain.close() }
    }

    @Test fun realtimePolicyKeepsInactiveUpscalersOffAndAcceptsCroppedFhd() {
        val native = ShaderFrameSize(1920, 1080, 1920, 1080)
        val up = native.copy(outputWidth = 3840, outputHeight = 2160)
        val id = PLEZY_NVSCALER_ID
        assertTrue(native.allPassesInactive(id, mayCropOrZoom = false))
        assertFalse(native.allPassesInactive(id, mayCropOrZoom = true))
        assertFalse(up.allPassesInactive(id, mayCropOrZoom = false))
        assertFalse(shouldUseRealtimeShader(id, native, true))
        assertTrue(shouldUseRealtimeShader(id, up, true))
        assertTrue(shouldUseRealtimeShader(id, native, true, mayCropOrZoom = true))
        assertFalse(shouldUseRealtimeShader(null, up, true))
        assertFalse(shouldUseRealtimeShader("unknown", up, true))
        assertFalse(shouldUseRealtimeShader(PLEZY_NVSCALER_ID, ShaderFrameSize(0, 0, 2400, 1080), true))
    }

    @Test fun androidQualityKeepsItsOwnKernelAndWaitsForDecodedSdr() {
        val props = mutableMapOf<String, String>()
        val native = ShaderFrameSize(1920, 1080, 1920, 1080)
        assertTrue(native.allPassesInactive("plezy/quality_upscale", false))
        for (id in listOf("plezy/quality_upscale", "plezy/quality_detail", "plezy/quality_deband")) {
            assertFalse(shouldUseRealtimeShader(id, native.copy(outputWidth=3840, outputHeight=2160), true))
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
        }
    }

    @Test fun nvScalerStartsLightAt480And720AndExplicitOriginalNeverChangesMode() {
        val id = PLEZY_NVSCALER_ID
        val geometries = listOf(ShaderFrameSize(854, 480, 2400, 1080), ShaderFrameSize(1280, 720, 1920, 1080),
            ShaderFrameSize(854, 480, 1080, 2400), ShaderFrameSize(1920, 1080, 3840, 2160))
        for (size in geometries) repeat(3) {
            assertTrue(shouldUseRealtimeShader(id, size, enabled = true))
            assertFalse(shouldUseRealtimeShader(id, size, enabled = false))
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

    @Test fun nvScalerTemporarilySkipsDecodedHdrAndResumesOnSdrWithoutChangingTheRequest() {
        val properties = mutableMapOf<String, String>()
        val id = PLEZY_NVSCALER_ID
        assertEquals(id, effectivePlezyShader(id, properties::get))
        for ((key, value) in listOf("colormatrix" to "bt.2020-ncl", "primaries" to "bt.2020",
                "gamma" to "pq", "gamma" to "hlg")) {
            properties["video-params/$key"] = value
            assertNull(effectivePlezyShader(id, properties::get))
            properties.clear()
            properties["video-params/primaries"] = "bt.709"
            assertEquals(id, effectivePlezyShader(id, properties::get))
        }
        assertNull(effectivePlezyShader(null) { error("Off should not inspect video metadata") })
        assertNull(effectivePlezyShader("plezy/quality_detail", mapOf("video-params/gamma" to "hlg")::get))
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
            chain.select("chain")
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

    @Test fun nvScalerUsesTheFragmentShaderWhenSharedMemoryIsInsufficient() {
        val gpu = MpvShaderGpu(3, 1024, 1024, 1024, 8192, 2048, maxSharedMemoryBytes = 16_384)
        val chain = MpvShaderChain(folder.root, { listOf(PLEZY_NVSCALER_ASSET) },
            { File("src/main/assets", it).inputStream() }, { gpu },
            { posted.add(it) }, { applied.add(it) }, { failed.add(it) })
        try {
            chain.nativeComputeStorage = true
            chain.select(PLEZY_NVSCALER_ID)
            next().invoke()
            val raw = File("src/main/assets", PLEZY_NVSCALER_ASSET).readText()
            assertEquals(plezyNvScalerGles(raw), applied.single().single().readText().substringAfter('\n'))
            assertTrue(failed.isEmpty())
        } finally { chain.close() }
    }

    @Test fun allocationFailureRemovesNvScalerWithoutRetryingTheTextures() {
        val preset = PLEZY_NVSCALER_ID
        val path = PLEZY_NVSCALER_ASSET
        val gpu = MpvShaderGpu(3, 1024, 1024, 1024, 8192, 2048, maxSharedMemoryBytes = 32_768)
        val chain = MpvShaderChain(folder.root, { listOf(path) }, { File("src/main/assets", it).inputStream() },
            { gpu }, { posted.add(it) }, { applied.add(it) }, { failed.add(it) })
        try {
            chain.nativeComputeStorage = true
            chain.setSpatialEffects(1)
            next().invoke()
            val noise = applied.last().single()
            chain.select(preset)
            next().invoke()
            assertTrue("//!COMPUTE " in applied.last().last().readText())

            val failure = mpvShaderFailure("after dispatching compute shader: OpenGL error OUT_OF_MEMORY.")
            assertEquals(MpvShaderFailure.TEXTURE_ALLOCATION, failure)
            assertEquals(failure, mpvShaderFailure("Error: texture could not be created."))
            assertNull(mpvShaderFailure("unrelated renderer diagnostic"))
            chain.rendererFailed(requireNotNull(failure))
            next().invoke()
            assertEquals(listOf(noise), applied.last())
            assertEquals(listOf(preset), failed)
        } finally { chain.close() }
    }

    @Test fun nativeComputeUsesTheOriginalKernelAndRetriesDriverFailuresWithTheSameAlgorithm() {
        val gpu = MpvShaderGpu(3, 1024, 1024, 1024, 8192, 2048, maxSharedMemoryBytes = 32_768)
        val assetPath = PLEZY_NVSCALER_ASSET
        val original = File("src/main/assets", assetPath).readText()
        val chain = MpvShaderChain(folder.root, { listOf(assetPath) }, { name -> File("src/main/assets", name).inputStream() },
            { gpu }, { posted.add(it) }, { applied.add(it) }, { failed.add(it) })
        try {
            chain.nativeComputeStorage = true
            chain.select(PLEZY_NVSCALER_ID)
            next().invoke()
            val expected = plezyComputeGles(assetPath, original) { name -> File("src/main/assets", name).readBytes() }
            assertArrayEquals(expected, applied.last().single().readBytes())
            val hook = applied.last().single().readText()
            assertTrue("//!COMPUTE " in hook)
            assertFalse("#extension " in hook)
            assertEquals(2, hook.lineSequence().count { it.trim() == "//!SIZE 8 64" })
            assertEquals(2, hook.lineSequence().count { it.trim() == "//!FORMAT rgba8" })
            assertFalse("//!FORMAT rgba32f" in hook)
            chain.rendererFailed(requireNotNull(mpvShaderFailure("shader compile log (status=0):")))
            next().invoke()
            next().invoke()
            val compatible = applied.last().single().readText()
            assertFalse("//!COMPUTE " in compatible)
            assertFalse("Android realtime luminance detail" in compatible)
            assertTrue(failed.isEmpty())
            chain.select(null)
            chain.select(PLEZY_NVSCALER_ID)
            next().invoke()
            assertEquals(compatible, applied.last().single().readText())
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
