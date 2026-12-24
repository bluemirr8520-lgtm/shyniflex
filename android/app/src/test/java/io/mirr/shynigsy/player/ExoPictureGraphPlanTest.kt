package io.mirr.shynigsy.player

import org.junit.Assert.*
import org.junit.Test

class ExoPictureGraphPlanTest {
    @Test fun liveColorCalibrationCrossesZeroAndRestoresTheMinimalGraphAfterDismissal() {
        val frame = 1920 to 1080
        val neutral = PictureSettings()
        val initial = neutral.copy(colorMatching = true)
        val graph = exoPictureGraphIdentity(initial)
        assertEquals(ExoPictureGraphPlan.COLOR, graph.plan)
        val effect = requireNotNull(ExoPicturePipeline(initial, graph.plan, frame).color)
        for (value in listOf(-10, -1, 0, 1, 10, 0)) {
            val profile = DeviceColorCalibration(value, value, value, value, -value)
            val next = neutral.copy(deviceColor = profile)
            val preview = exoPreviewGraph(graph, next, frame, editingSdr = true)
            assertFalse(exoPictureGraphRequiresRestart(graph, preview))
            effect.update(next)
            assertArrayEquals(deviceColorMatrix(profile), effect.getMatrix(0, false), 0f)
            assertArrayEquals(identityColorMatrix(), effect.getMatrix(0, true), 0f)
        }
        assertEquals(graph, exoPreviewGraph(graph, initial, frame, editingSdr = false))
        assertEquals(ExoPictureGraphPlan.NONE, exoPreviewGraph(graph, neutral, frame, editingSdr = false).plan)
    }

    @Test fun editingSdrRetainsTheInstalledPassAcrossNeutralUntilDismissed() {
        val frame = 1920 to 1080
        val neutral = PictureSettings()
        val color = PictureSettings(brightness = 8)
        val sharp = PictureSettings(sharpness = 9)
        val upscale = PictureSettings(libraryShaderId = "plezy/quality_upscale")
        for ((initial, reduced) in listOf(color to neutral, sharp to neutral, sharp to color,
            upscale.copy(sharpness = 4) to upscale)) {
            val graph = exoPictureGraphIdentity(initial, outputSize = frame)
            val preview = exoPreviewGraph(graph, reduced, frame, editingSdr = true)
            assertSame(graph, preview)
            assertFalse(exoPictureGraphRequiresRestart(graph, preview))
            val pipeline = ExoPicturePipeline(initial, graph.plan, frame)
            val effect = requireNotNull(pipeline.color)
            effect.update(reduced)
            pipeline.noise?.update(reduced)
            assertArrayEquals(exoPictureColorMatrix(reduced), effect.getMatrix(100, false), 0f)
            pipeline.noise?.let { assertEquals(SpatialPicture(0), it.settings) }
            assertEquals(graph, exoPreviewGraph(graph, initial, frame, editingSdr = true))
            assertEquals(exoPictureGraphIdentity(reduced, outputSize = frame),
                exoPreviewGraph(graph, reduced, frame, editingSdr = false))
        }
    }

    @Test fun editingNeverReusesChangedQualityOrBypassedOrHdrGraphs() {
        val frame = 1920 to 1080
        val initial = PictureSettings(sharpness = 9, libraryShaderId = "plezy/quality_upscale")
        val reduced = initial.copy(sharpness = 0)
        val installed = exoPictureGraphIdentity(initial, outputSize = frame)
        val neutral = PictureSettings()
        val direct = exoPictureGraphIdentity(neutral)
        val hdr = ExoPictureGraphIdentity(ExoPictureGraphPlan.HDR_MIDTONES, null)
        for ((change, size) in listOf(reduced to (1280 to 720),
            reduced.copy(libraryShaderId = "plezy/quality_detail") to frame, neutral to frame)) {
            val plan = exoPreviewGraph(installed, change, size, editingSdr = true)
            assertEquals(exoPictureGraphIdentity(change, outputSize = size), plan)
            assertTrue(exoPictureGraphRequiresRestart(installed, plan))
        }
        val color = exoPictureGraphIdentity(PictureSettings(brightness = 6))
        assertEquals(direct, exoPreviewGraph(color, initial, frame, editingSdr = true, bypassed = true))
        assertEquals(direct, exoPreviewGraph(hdr, neutral, frame, editingSdr = true))
        assertEquals(direct, exoPreviewGraph(direct, neutral, frame, editingSdr = true))
        assertEquals(installed, exoPreviewGraph(direct, initial, frame, editingSdr = true))
    }

    @Test fun pausedLivePreviewOnlyQueuesOneRedrawWithoutStarvingRepeatInput() {
        assertNull(exoPausedRedrawDelay(ready = false, playWhenReady = false, pending = false, editing = true))
        assertNull(exoPausedRedrawDelay(ready = true, playWhenReady = true, pending = false, editing = true))
        assertEquals(80L, exoPausedRedrawDelay(ready = true, playWhenReady = false, pending = false, editing = false))
        var due: Long? = null
        val frames = mutableListOf<Long>()
        for (now in 0L..240L step 10) {
            val delay = exoPausedRedrawDelay(true, false, due != null, editing = true)
            if (delay != null) due = now + delay
            if (now == due) {
                frames.add(now)
                due = null
            }
        }
        assertEquals(listOf(50L, 110L, 170L, 230L), frames)
    }

    @Test fun spatialLoadChangesKeepTheGraphAndManualValues() {
        val initial = PictureSettings(brightness = 7, darkNoise = 2, sharpness = 25)
        val pipeline = ExoPicturePipeline(initial, exoPictureGraphPlan(initial))
        val effect = requireNotNull(pipeline.noise)
        assertEquals(SpatialLoadMode.FULL, effect.loadMode)
        for (mode in listOf(SpatialLoadMode.LIGHT, SpatialLoadMode.BYPASS, SpatialLoadMode.FULL)) {
            effect.setSpatialLoadMode(mode)
            assertSame(effect, pipeline.effects.first())
            assertEquals(SpatialPicture(2, sharpness = 25), effect.settings)
            effect.update(initial.copy(sharpness = 35))
            assertEquals(mode, effect.loadMode)
            assertEquals(SpatialPicture(2, sharpness = 35), effect.settings)
            effect.update(initial)
        }
    }

    @Test fun onlySdrSelectsSpatialLoadBeforeSamplingNeighbors() {
        val hdr = exoNoiseFragmentShader(true)
        assertFalse(hdr.contains("uSpatialMode"))
        assertFalse(hdr.contains("lightSpatialSdr"))
        val sdr = exoNoiseFragmentShader(false)
        assertTrue(sdr.contains(LIGHT_SPATIAL_GLSL))
        val bypass = sdr.indexOf("if (uSpatialMode < 0.5")
        val horizontal = sdr.indexOf("vec3 left = texture2D")
        val light = sdr.indexOf("if (uSpatialMode < 1.5")
        val vertical = sdr.indexOf("vec3 up = texture2D")
        assertTrue(bypass >= 0 && bypass < horizontal && horizontal < light && light < vertical)
    }

    @Test fun neutralAndRetiredShaderPreferencesDoNotInstallAnExoGraph() {
        for (settings in listOf(PictureSettings(), PictureSettings(redTone = 20), PictureSettings(balanced = true),
            PictureSettings(libraryShaderId = "plezy/nvscaler"))) {
            val plan = exoPictureGraphPlan(settings)
            val pipeline = ExoPicturePipeline(settings, plan)
            assertEquals(ExoPictureGraphPlan.NONE, plan)
            assertTrue(pipeline.effects.isEmpty())
            assertNull(pipeline.color)
            assertNull(pipeline.noise)
            assertNull(pipeline.quality)
        }
    }

    @Test fun colorChangesHaveOneMatrixAndNoFullFrameNoisePass() {
        for (settings in listOf(PictureSettings(brightness = 8), PictureSettings(contrast = -10),
            PictureSettings(saturation = 12), PictureSettings(8, 10, 12), PictureSettings(brightness = 8, balanced = true))) {
            val pipeline = ExoPicturePipeline(settings, exoPictureGraphPlan(settings))
            assertEquals(ExoPictureGraphPlan.COLOR, pipeline.plan)
            assertEquals(1, pipeline.effects.size)
            assertSame(pipeline.color, pipeline.effects.single())
            assertNull(pipeline.noise)
            assertArrayEquals(exoPictureColorMatrix(settings), pipeline.color!!.getMatrix(0, false), 0f)
        }
    }

    @Test fun spatialControlsAddOnlyTheirNeededPassBeforeTheColorMatrix() {
        for (settings in listOf(PictureSettings(darkNoise = 1), PictureSettings(darkNoise = 2),
            PictureSettings(brightness = 8, darkNoise = 1, balanced = true))) {
            val pipeline = ExoPicturePipeline(settings, exoPictureGraphPlan(settings))
            assertEquals(ExoPictureGraphPlan.SPATIAL, pipeline.plan)
            assertEquals(2, pipeline.effects.size)
            assertSame(pipeline.noise, pipeline.effects[0])
            assertSame(pipeline.color, pipeline.effects[1])
        }
    }

    @Test fun sharpnessUpdatesTheSpatialPassWithoutRebuildingOrChangingContrast() {
        for (id in listOf(null, "plezy/quality_upscale", "plezy/quality_detail", "plezy/quality_deband")) {
            val initial = PictureSettings(libraryShaderId = id, sharpness = 1)
            val pipeline = ExoPicturePipeline(initial, exoPictureGraphPlan(initial))
            val spatial = requireNotNull(pipeline.noise)
            assertSame(spatial, pipeline.effects.first())
            assertEquals(SpatialPicture(0, sharpness = 1), spatial.settings)
            assertEquals(1, pipeline.effects.count { it is ExoDarkNoiseEffect })
            spatial.update(initial.copy(sharpness = Int.MAX_VALUE))
            assertEquals(50, spatial.settings.sharpness)
            spatial.update(initial.copy(sharpness = Int.MIN_VALUE))
            assertEquals(0, spatial.settings.sharpness)
            val color = requireNotNull(pipeline.color)
            assertArrayEquals(exoPictureColorMatrix(PictureSettings()), color.getMatrix(0, false), 0f)
            for (amount in listOf(5, 25, 50, 0)) {
                val adjusted = initial.copy(sharpness = amount, darkNoise = 2, contrast = 15)
                assertEquals(pipeline.identity, exoPictureGraphIdentity(adjusted))
                spatial.update(adjusted)
                color.update(adjusted)
                assertEquals(SpatialPicture(2, sharpness = amount), spatial.settings)
                assertArrayEquals(exoPictureColorMatrix(PictureSettings(contrast = 15)), color.getMatrix(0, false), 0f)
            }
        }
    }

    @Test fun sharpnessRemainsInactiveForUnsupportedContent() {
        val request = PictureSettings(sharpness = 30)
        assertEquals(ExoPictureGraphPlan.SPATIAL, exoPictureGraphPlan(request))
        for (reason in ExoPictureUnsupportedReason.values()) {
            assertTrue(shouldCheckExoPictureRoute(request, reason, "film", null))
        }
        assertEquals(ExoPictureGraphPlan.NONE, exoPictureGraphPlan(request, bypassed = true))
        assertFalse(exoNoiseFragmentShader(true).contains("uSharpness"))
        assertTrue(exoNoiseFragmentShader(false).contains(SHARPNESS_GLSL))
        assertEquals(ExoPictureGraphPlan.NONE, exoPictureGraphPlan(request.copy(sharpness = 0)))
    }

    @Test fun changingSliderValuesKeepsTheInstalledLiveMatrix() {
        val initial = PictureSettings(brightness = 8)
        val pipeline = ExoPicturePipeline(initial, exoPictureGraphPlan(initial))
        val effects = pipeline.effects
        val matrix = requireNotNull(pipeline.color)
        for (settings in listOf(initial.copy(brightness = 20), PictureSettings(contrast = 10),
            PictureSettings(saturation = -15), PictureSettings(15, 3, 4))) {
            assertEquals(pipeline.plan, exoPictureGraphPlan(settings))
            matrix.update(settings)
            assertSame(effects, pipeline.effects)
            assertSame(matrix, pipeline.effects.single())
            assertArrayEquals(exoPictureColorMatrix(settings), matrix.getMatrix(1, false), 0f)
        }
        assertEquals(ExoPictureGraphPlan.NONE, exoPictureGraphPlan(PictureSettings()))
    }

    @Test fun spatialGraphKeepsItsMatrixWhenColorSlidersReturnToZero() {
        val initial = PictureSettings(brightness = 10, darkNoise = 1)
        val pipeline = ExoPicturePipeline(initial, exoPictureGraphPlan(initial))
        val neutralColors = initial.copy(brightness = 0)
        assertEquals(pipeline.plan, exoPictureGraphPlan(neutralColors))
        pipeline.color!!.update(neutralColors)
        assertArrayEquals(exoPictureColorMatrix(PictureSettings()), pipeline.color.getMatrix(0, false), 0f)
        assertEquals(2, pipeline.effects.size)
    }

    @Test fun temporaryBypassDoesNotOverwriteTheUsersSavedChoices() {
        val requested = PictureSettings(12, 5, 7, libraryShaderId = "plezy/quality_detail", darkNoise = 2, balanced = true)
        val saved = encodePictureSettings(requested)
        val pipeline = ExoPicturePipeline(requested, exoPictureGraphPlan(requested, bypassed = true))
        assertTrue(pipeline.effects.isEmpty())
        assertEquals(saved, encodePictureSettings(requested))
        assertEquals(ExoPictureGraphPlan.QUALITY_SPATIAL, exoPictureGraphPlan(requested))
    }

    @Test fun androidQualityShadersInstallExactlyOneQualityPassAndKeepColorSlidersLive() {
        for ((id, mode) in listOf("plezy/quality_upscale" to AndroidQualityMode.UPSCALE,
                "plezy/quality_detail" to AndroidQualityMode.DETAIL, "plezy/quality_deband" to AndroidQualityMode.DEBAND)) {
            val selected = PictureSettings(libraryShaderId = id)
            val pipeline = ExoPicturePipeline(selected, exoPictureGraphPlan(selected))
            val quality = requireNotNull(pipeline.quality)
            val color = requireNotNull(pipeline.color)
            assertEquals(ExoPictureGraphPlan.QUALITY, pipeline.plan)
            assertEquals(mode, quality.mode)
            assertEquals(listOf(quality, color), pipeline.effects)
            assertNull(pipeline.noise)
            assertEquals(exoPictureGraphIdentity(selected), pipeline.identity)
            for (adjusted in listOf(selected.copy(brightness = 10), selected.copy(contrast = -12),
                    selected.copy(saturation = 15))) {
                assertEquals(pipeline.identity, exoPictureGraphIdentity(adjusted))
                color.update(adjusted)
                assertSame(quality, pipeline.effects.first())
                assertArrayEquals(exoPictureColorMatrix(adjusted), color.getMatrix(0, false), 0f)
            }
            val noise = selected.copy(darkNoise = 1)
            val combined = ExoPicturePipeline(noise, exoPictureGraphPlan(noise))
            assertEquals(ExoPictureGraphPlan.QUALITY_SPATIAL, combined.plan)
            assertEquals(listOf(combined.noise, combined.quality, combined.color), combined.effects)
        }
    }

    @Test fun qualityModeChangesRequireANewEffectButRetiredChoicesDoNot() {
        val modes = listOf("plezy/quality_upscale", "plezy/quality_detail", "plezy/quality_deband")
        for (noise in listOf(0, 1)) {
            val identities = modes.map { exoPictureGraphIdentity(PictureSettings(libraryShaderId = it, darkNoise = noise)) }
            assertEquals(3, identities.distinct().size)
            assertEquals(1, identities.map { it.plan }.distinct().size)
        }
        val color = PictureSettings(brightness = 10)
        assertEquals(exoPictureGraphIdentity(color), exoPictureGraphIdentity(color.copy(libraryShaderId = "plezy/nvscaler")))
        assertEquals(exoPictureGraphIdentity(PictureSettings()),
            exoPictureGraphIdentity(PictureSettings(libraryShaderId = "plezy/fsrcnnx")))
    }

    @Test fun onlyUpscaleGraphIdentityChangesWhenTheOutputDisplayChanges() {
        val smallDisplay = 1920 to 1080
        val largeDisplay = 3840 to 2160
        val upscale = PictureSettings(libraryShaderId = "plezy/quality_upscale")
        assertNotEquals(exoPictureGraphIdentity(upscale, outputSize = smallDisplay),
            exoPictureGraphIdentity(upscale, outputSize = largeDisplay))
        for (id in listOf(null, "plezy/quality_detail", "plezy/quality_deband")) {
            val settings = PictureSettings(brightness = 8, libraryShaderId = id)
            assertEquals(exoPictureGraphIdentity(settings, outputSize = smallDisplay),
                exoPictureGraphIdentity(settings, outputSize = largeDisplay))
        }
    }

    @Test fun qualityGraphChangesRestartSafelyWhileColorSlidersStayLive() {
        val modes = listOf("plezy/quality_upscale", "plezy/quality_detail", "plezy/quality_deband")
        for (id in modes) {
            val settings = PictureSettings(libraryShaderId = id, brightness = 6)
            val installed = exoPictureGraphIdentity(settings, outputSize = 1920 to 1080)
            assertFalse(exoPictureGraphRequiresRestart(installed,
                exoPictureGraphIdentity(settings.copy(brightness = 12), outputSize = 1920 to 1080)))
            for (other in modes.filter { it != id }) {
                assertTrue(exoPictureGraphRequiresRestart(installed,
                    exoPictureGraphIdentity(settings.copy(libraryShaderId = other), outputSize = 1920 to 1080)))
            }
            assertTrue(exoPictureGraphRequiresRestart(installed,
                exoPictureGraphIdentity(settings.copy(darkNoise = 1), outputSize = 1920 to 1080)))
            assertTrue(exoPictureGraphRequiresRestart(installed, exoPictureGraphIdentity(PictureSettings())))
        }
        val color = exoPictureGraphIdentity(PictureSettings(brightness = 6))
        val noise = exoPictureGraphIdentity(PictureSettings(brightness = 6, darkNoise = 1))
        assertFalse(exoPictureGraphRequiresRestart(color, noise))
        assertTrue(exoPictureGraphRequiresRestart(exoPictureGraphIdentity(PictureSettings()), color))
    }

    @Test fun qualityFailureBypassRemovesAllPassesWithoutChangingTheSelectedShader() {
        for (id in listOf("plezy/quality_upscale", "plezy/quality_detail", "plezy/quality_deband")) {
            val selected = PictureSettings(brightness = 6, darkNoise = 1, libraryShaderId = id)
            val encoded = encodePictureSettings(selected)
            val graph = exoPictureGraphIdentity(selected, bypassed = true)
            val pipeline = ExoPicturePipeline(selected, graph.plan)
            assertEquals(ExoPictureGraphIdentity(ExoPictureGraphPlan.NONE, null), graph)
            assertEquals(graph, pipeline.identity)
            assertTrue(pipeline.effects.isEmpty())
            assertEquals(encoded, encodePictureSettings(selected))
            for (reason in ExoPictureUnsupportedReason.values()) {
                assertTrue(shouldCheckExoPictureRoute(selected, reason, "first", null))
                assertFalse(shouldCheckExoPictureRoute(selected, reason, "first", "first"))
            }
        }
    }
}
