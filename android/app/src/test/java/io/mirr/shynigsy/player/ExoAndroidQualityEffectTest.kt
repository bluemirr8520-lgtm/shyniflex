package io.mirr.shynigsy.player

import org.junit.Assert.*
import org.junit.Test

class ExoAndroidQualityEffectTest {
    @Test fun upscaleSkipsReconstructionOnlyWhenTheDisplayCannotEnlargeTheSource() {
        val output = 3840 to 2160
        val effect = ExoAndroidQualityEffect(AndroidQualityMode.UPSCALE, output)
        for ((width, height) in listOf(3840 to 2160, 7680 to 4320, 4320 to 7680)) {
            assertTrue(effect.isNoOp(width, height))
            assertTrue(exoAndroidQualityCopiesInput(AndroidQualityMode.UPSCALE, width, height, output))
        }
        assertFalse(effect.isNoOp(1920, 1080))
        assertFalse(effect.isNoOp(1280, 720))
        assertFalse(effect.isNoOp(720, 1280))
        for (mode in listOf(AndroidQualityMode.DETAIL, AndroidQualityMode.DEBAND)) {
            assertFalse(ExoAndroidQualityEffect(mode).isNoOp(3840, 2160))
        }
    }

    @Test fun upscaleUsesTheDisplayWithoutFixedResolutionOrScaleLimits() {
        assertEquals(3840 to 2160,
            exoAndroidQualityOutputSize(AndroidQualityMode.UPSCALE, 640, 360, false, 3840 to 2160))
        assertEquals(7680 to 4320,
            exoAndroidQualityOutputSize(AndroidQualityMode.UPSCALE, 1920, 1080, false, 7680 to 4320))
        assertEquals(2160 to 3840,
            exoAndroidQualityOutputSize(AndroidQualityMode.UPSCALE, 360, 640, false, 2160 to 3840))
        assertEquals(3840 to 1600,
            exoAndroidQualityOutputSize(AndroidQualityMode.UPSCALE, 960, 400, false, 3840 to 2160))
    }

    @Test fun outputTargetFollowsTheRealBufferIncludingRotationAndInitialLayout() {
        assertEquals(3840 to 2160, exoAndroidQualityOutputTarget(3840, 2160, 1920, 1080, 1920, 1080))
        assertEquals(1920 to 1080, exoAndroidQualityOutputTarget(1920, 1080, 1920, 1080, 3840, 2160))
        assertEquals(1080 to 1920, exoAndroidQualityOutputTarget(1080, 1920, 1920, 1080, 1920, 1080))
        assertEquals(960 to 540, exoAndroidQualityOutputTarget(0, 0, 960, 540, 3840, 2160))
        assertEquals(3840 to 2160, exoAndroidQualityOutputTarget(0, 0, 0, 0, 3840, 2160))
    }

    @Test fun layoutSettlingDoesNotRestartWhenFittedOutputPixelsAreUnchanged() {
        val landscape = ExoAndroidQualityGeometry(640, 360, 1920 to 1080, useHdr = false)
        assertTrue(exoAndroidQualitySameOutput(AndroidQualityMode.UPSCALE, landscape, 2400 to 1080))
        assertTrue(exoAndroidQualitySameOutput(AndroidQualityMode.UPSCALE, landscape, 1920 to 1080))
        assertFalse(exoAndroidQualitySameOutput(AndroidQualityMode.UPSCALE, landscape, 3840 to 2160))
        val portrait = ExoAndroidQualityGeometry(360, 640, 1080 to 1920, useHdr = false)
        assertTrue(exoAndroidQualitySameOutput(AndroidQualityMode.UPSCALE, portrait, 1200 to 1920))
        assertFalse(exoAndroidQualitySameOutput(AndroidQualityMode.UPSCALE, portrait, 2160 to 3840))
        val original = ExoAndroidQualityGeometry(3840, 2160, 3840 to 2160, useHdr = false)
        assertTrue(exoAndroidQualitySameOutput(AndroidQualityMode.UPSCALE, original, 1920 to 1080))
        assertFalse(exoAndroidQualitySameOutput(AndroidQualityMode.UPSCALE, original, 7680 to 4320))
    }

    @Test fun hdrHasNoQualityKernelAndNeverResizesTheFrame() {
        for (mode in AndroidQualityMode.values()) {
            val shader = exoAndroidQualityFragmentShader(mode, useHdr = true)
            assertTrue(shader.contains("gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord)"))
            assertFalse(shader.contains("uTexelSize"))
            assertFalse(shader.contains("clamp("))
            for ((width, height) in listOf(640 to 360, 1280 to 720, 3840 to 2160, 720 to 1280)) {
                assertEquals(width to height, exoAndroidQualityOutputSize(mode, width, height, useHdr = true, outputSize = 3840 to 2160))
            }
        }
    }

    @Test fun sdrUsesTheSharedMpvKernelAndSizingPolicy() {
        for (mode in AndroidQualityMode.values()) {
            assertEquals(androidQualityExoFragmentShader(mode), exoAndroidQualityFragmentShader(mode, useHdr = false))
            for ((width, height) in listOf(640 to 360, 1280 to 720, 3840 to 2160, 720 to 1280)) {
                assertEquals(androidQualityOutputSize(mode, width, height, 3840, 2160),
                    exoAndroidQualityOutputSize(mode, width, height, useHdr = false, outputSize = 3840 to 2160))
            }
        }
    }
}
