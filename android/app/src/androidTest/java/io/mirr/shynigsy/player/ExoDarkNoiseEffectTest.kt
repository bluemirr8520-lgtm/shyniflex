package io.mirr.shynigsy.player

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.GLES30
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the real GLES program against synthetic pixels, without an account or media server. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class ExoDarkNoiseEffectTest {
    @Test fun sdrDenoisesDarkPixelsPreservesBrightPixelsAndCanBeDisabled() {
        val display = GlUtil.getDefaultEglDisplay()
        val context = GlUtil.createEglContext(display)
        val surface = GlUtil.createFocusedPlaceholderEglSurface(context, display)
        val width = 16
        val height = 8
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) for (x in 0 until width) {
            val value = when {
                y < height / 2 -> 17 + if ((x + y) % 2 == 0) 3 else -3
                x == width / 2 -> 216
                else -> 200
            }
            bitmap.setPixel(x, y, Color.rgb(value, value, value))
        }
        var input = 0
        var output = 0
        var fbo = 0
        var program: ExoDarkNoiseProgram? = null
        try {
            input = GlUtil.createTexture(bitmap)
            output = GlUtil.createTexture(width, height, false)
            fbo = GlUtil.createFboForTexture(output)
            var strength = 0
            var sharpness = 0
            var mode = SpatialLoadMode.FULL
            val renderer = ExoDarkNoiseProgram(false, { mode }) { SpatialPicture(strength, sharpness = sharpness) }
            program = renderer
            renderer.configure(width, height)
            fun render(): ByteArray {
                GlUtil.focusFramebufferUsingCurrentContext(fbo, width, height)
                renderer.drawFrame(input, 0)
                val pixels = ByteBuffer.allocateDirect(width * height * 4)
                GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                GlUtil.checkGlError()
                return ByteArray(pixels.capacity()).also { pixels.rewind(); pixels.get(it) }
            }
            val original = render()
            strength = 2
            val filtered = render()
            var originalDeviation = 0
            var filteredDeviation = 0
            var darkPixels = 0
            for (i in original.indices step 4) {
                val before = original[i].toInt() and 0xff
                val after = filtered[i].toInt() and 0xff
                if (before < 64) {
                    originalDeviation += kotlin.math.abs(before - 17)
                    filteredDeviation += kotlin.math.abs(after - 17)
                    darkPixels++
                } else {
                    assertTrue("Bright regions must pass through", kotlin.math.abs(before - after) <= 1)
                }
                assertEquals("Alpha must not change", original[i + 3], filtered[i + 3])
            }
            assertTrue(darkPixels > 0)
            assertTrue("The dark checkerboard should be smoothed", filteredDeviation < originalDeviation)
            mode = SpatialLoadMode.LIGHT
            val light = render()
            var lightDeviation = 0
            for (i in original.indices step 4) {
                val before = original[i].toInt() and 0xff
                val after = light[i].toInt() and 0xff
                if (before < 64) lightDeviation += kotlin.math.abs(after - 17)
                else assertTrue(kotlin.math.abs(before - after) <= 1)
                assertEquals(original[i + 3], light[i + 3])
            }
            assertTrue("Three taps must still reduce dark noise", lightDeviation < originalDeviation)
            mode = SpatialLoadMode.FULL
            // The subtle bright line should respond to sharpness with or without denoising.
            fun lineSum(frame: ByteArray) = original.indices.step(4)
                .filter { (original[it].toInt() and 0xff) == 216 }
                .sumOf { frame[it].toInt() and 0xff }
            sharpness = 25
            val medium = render()
            assertTrue(lineSum(medium) > lineSum(filtered))
            sharpness = 50
            val maximum = render()
            assertTrue(lineSum(maximum) > lineSum(medium))
            for (i in original.indices step 4) assertEquals(original[i + 3], maximum[i + 3])
            mode = SpatialLoadMode.LIGHT
            assertTrue("Three taps must still sharpen the bright line", lineSum(render()) > lineSum(light))
            mode = SpatialLoadMode.BYPASS
            assertTrue("Bypass must restore all source pixels", original.contentEquals(render()))
            mode = SpatialLoadMode.FULL
            assertTrue("Restoring full mode must reuse the requested values", maximum.contentEquals(render()))
            strength = 0
            assertEquals(lineSum(maximum), lineSum(render()))
            sharpness = 0
            assertTrue("Disabling the effect must restore the original frame", original.contentEquals(render()))
        } finally {
            program?.release()
            if (fbo != 0) GlUtil.deleteFbo(fbo)
            if (output != 0) GlUtil.deleteTexture(output)
            if (input != 0) GlUtil.deleteTexture(input)
            bitmap.recycle()
            if (surface != EGL14.EGL_NO_SURFACE) GlUtil.destroyEglSurface(display, surface)
            GlUtil.destroyEglContext(display, context)
        }
    }

    @Test fun hdrKeepsExtendedRangeBrightPixelsWithoutClipping() {
        val display = GlUtil.getDefaultEglDisplay()
        val context = GlUtil.createEglContext(EGL14.EGL_NO_CONTEXT, display, 3, GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_8888)
        val surface = GlUtil.createFocusedPlaceholderEglSurface(context, display)
        var input = 0
        var output = 0
        var fbo = 0
        var program: ExoDarkNoiseProgram? = null
        try {
            val extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty()
            assumeTrue("Floating-point render targets are required", extensions.contains("GL_EXT_color_buffer_float"))
            input = GlUtil.createTexture(2, 2, true)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, input)
            val pixels = ByteBuffer.allocateDirect(2 * 2 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            repeat(4) { pixels.put(1.5f).put(1.25f).put(1.125f).put(1f) }
            pixels.flip()
            GLES30.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 2, 2, GLES20.GL_RGBA, GLES20.GL_FLOAT, pixels)
            GlUtil.checkGlError()
            output = GlUtil.createTexture(2, 2, true)
            fbo = GlUtil.createFboForTexture(output)
            GlUtil.focusFramebufferUsingCurrentContext(fbo, 2, 2)
            val renderer = ExoDarkNoiseProgram(true) { SpatialPicture(2, balanced = true, sharpness = 50) }
            program = renderer
            renderer.configure(2, 2)
            renderer.drawFrame(input, 0)
            val result = ByteBuffer.allocateDirect(2 * 2 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            GLES30.glReadPixels(0, 0, 2, 2, GLES20.GL_RGBA, GLES20.GL_FLOAT, result)
            GlUtil.checkGlError()
            assertEquals(1.5f, result.get(0), 0.005f)
            assertEquals(1.25f, result.get(1), 0.005f)
            assertEquals(1.125f, result.get(2), 0.005f)
        } finally {
            program?.release()
            if (fbo != 0) GlUtil.deleteFbo(fbo)
            if (output != 0) GlUtil.deleteTexture(output)
            if (input != 0) GlUtil.deleteTexture(input)
            if (surface != EGL14.EGL_NO_SURFACE) GlUtil.destroyEglSurface(display, surface)
            GlUtil.destroyEglContext(display, context)
        }
    }
}
