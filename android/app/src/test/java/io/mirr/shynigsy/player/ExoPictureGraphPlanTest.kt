package io.mirr.shynigsy.player

import org.junit.Assert.*
import org.junit.Test

class ExoPictureGraphPlanTest {
    @Test fun neutralAndMpvOnlyShaderPreferencesDoNotInstallAnExoGraph() {
        for (settings in listOf(PictureSettings(), PictureSettings(redTone = 20), PictureSettings(balanced = true),
            PictureSettings(libraryShaderId = "plezy/nvscaler"))) {
            val plan = exoPictureGraphPlan(settings)
            val pipeline = ExoPicturePipeline(settings, plan)
            assertEquals(ExoPictureGraphPlan.NONE, plan)
            assertTrue(pipeline.effects.isEmpty())
            assertNull(pipeline.color)
            assertNull(pipeline.noise)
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
        val requested = PictureSettings(12, 5, 7, libraryShaderId = "plezy/nvscaler", darkNoise = 2, balanced = true)
        val saved = encodePictureSettings(requested)
        val pipeline = ExoPicturePipeline(requested, exoPictureGraphPlan(requested, bypassed = true))
        assertTrue(pipeline.effects.isEmpty())
        assertEquals(saved, encodePictureSettings(requested))
        assertEquals(ExoPictureGraphPlan.SPATIAL, exoPictureGraphPlan(requested))
    }
}
