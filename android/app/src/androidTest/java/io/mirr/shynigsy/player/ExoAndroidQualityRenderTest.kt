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

/** Real GLES compilation, sizing and SDR/HDR rendering without a server or account. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class ExoAndroidQualityRenderTest {
    @Test fun everyModeRendersAndReconfiguresWithoutChangingFlatColorOrAlpha() {
        val display = GlUtil.getDefaultEglDisplay()
        val context = GlUtil.createEglContext(display)
        val surface = GlUtil.createFocusedPlaceholderEglSurface(context, display)
        try {
            for (mode in AndroidQualityMode.values()) {
                val targetSize = 32 to 18
                val program = ExoAndroidQualityProgram(mode, useHdr = false, outputSize = targetSize)
                try {
                    // Reuse the same GL program through an adaptive source-size change.
                    val inputs = if (mode == AndroidQualityMode.UPSCALE)
                        listOf(8 to 4, 32 to 18, 5 to 7) else listOf(8 to 4, 5 to 7)
                    for ((width, height) in inputs) {
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(Color.rgb(64, 100, 180))
                        var input = 0
                        var output = 0
                        var fbo = 0
                        try {
                            input = GlUtil.createTexture(bitmap)
                            val size = program.configure(width, height)
                            val expected = androidQualityOutputSize(mode, width, height, targetSize.first, targetSize.second)
                            assertEquals(expected.first, size.width)
                            assertEquals(expected.second, size.height)
                            output = GlUtil.createTexture(size.width, size.height, false)
                            fbo = GlUtil.createFboForTexture(output)
                            GlUtil.focusFramebufferUsingCurrentContext(fbo, size.width, size.height)
                            program.drawFrame(input, 0)
                            val pixels = ByteBuffer.allocateDirect(size.width * size.height * 4)
                            GLES20.glReadPixels(0, 0, size.width, size.height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                            GlUtil.checkGlError()
                            for (i in 0 until pixels.capacity() step 4) {
                                assertTrue("$mode must preserve flat red", kotlin.math.abs((pixels.get(i).toInt() and 255) - 64) <= 2)
                                assertTrue("$mode must preserve flat green", kotlin.math.abs((pixels.get(i + 1).toInt() and 255) - 100) <= 2)
                                assertTrue("$mode must preserve flat blue", kotlin.math.abs((pixels.get(i + 2).toInt() and 255) - 180) <= 2)
                                assertEquals(255, pixels.get(i + 3).toInt() and 255)
                            }
                        } finally {
                            if (fbo != 0) GlUtil.deleteFbo(fbo)
                            if (output != 0) GlUtil.deleteTexture(output)
                            if (input != 0) GlUtil.deleteTexture(input)
                            bitmap.recycle()
                        }
                    }
                } finally {
                    program.release()
                }
            }
        } finally {
            if (surface != EGL14.EGL_NO_SURFACE) GlUtil.destroyEglSurface(display, surface)
            GlUtil.destroyEglContext(display, context)
        }
    }

    @Test fun detailAndDebandAffectFineVariationButPreserveHardEdges() {
        val display = GlUtil.getDefaultEglDisplay()
        val context = GlUtil.createEglContext(display)
        val surface = GlUtil.createFocusedPlaceholderEglSurface(context, display)
        val width = 16
        val height = 16
        var output = 0
        var fbo = 0
        try {
            output = GlUtil.createTexture(width, height, false)
            fbo = GlUtil.createFboForTexture(output)
            fun render(mode: AndroidQualityMode, valueAt: (Int, Int) -> Int): ByteArray {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                for (y in 0 until height) for (x in 0 until width) {
                    val value = valueAt(x, y)
                    bitmap.setPixel(x, y, Color.rgb(value, value, value))
                }
                var input = 0
                val program = ExoAndroidQualityProgram(mode, useHdr = false)
                try {
                    input = GlUtil.createTexture(bitmap)
                    program.configure(width, height)
                    GlUtil.focusFramebufferUsingCurrentContext(fbo, width, height)
                    program.drawFrame(input, 0)
                    val pixels = ByteBuffer.allocateDirect(width * height * 4)
                    GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                    GlUtil.checkGlError()
                    return ByteArray(pixels.capacity()).also { pixels.rewind(); pixels.get(it) }
                } finally {
                    program.release()
                    if (input != 0) GlUtil.deleteTexture(input)
                    bitmap.recycle()
                }
            }
            val detail = render(AndroidQualityMode.DETAIL) { x, y -> 100 + if ((x + y) % 2 == 0) 4 else -4 }
            // A 4-code transition in a dark gradient should be spread, without moving the end levels.
            val ramp = render(AndroidQualityMode.DEBAND) { x, _ -> if (x < 8) 18 else 22 }
            fun rampAt(x: Int, y: Int) = ramp[(y * width + x) * 4].toInt() and 255
            for (y in 0 until height) {
                assertEquals(18, rampAt(0, y))
                assertEquals(22, rampAt(15, y))
            }
            assertTrue((0 until height).sumOf { rampAt(8, it) - rampAt(7, it) } < 3 * height)
            // A clean one-pixel stroke must survive while ±4-code compression ripples next to it diminish.
            for ((background, ink) in listOf(36 to 240, 210 to 12)) {
                val captions = render(AndroidQualityMode.DEBAND) { x, y ->
                    when (kotlin.math.abs(x - 7)) {
                        0 -> ink
                        1, 2 -> background + if ((x + y) % 2 == 0) 4 else -4
                        else -> background
                    }
                }
                var residual = 0
                for (y in 0 until height) for (x in 5..9) {
                    val value = captions[4 * (y * width + x)].toInt() and 255
                    if (x == 7) assertEquals(ink, value) else residual += kotlin.math.abs(value - background)
                }
                assertTrue("Caption noise must decrease without softening the stroke", residual < height * 4 * 4)
            }
            val bands = render(AndroidQualityMode.DEBAND) { x, y -> 100 + if ((x + y) % 2 == 0) 1 else -1 }
            fun deviation(pixels: ByteArray): Int = (pixels.indices step 4).sumOf { kotlin.math.abs((pixels[it].toInt() and 255) - 100) }
            assertTrue("Detail must strengthen low-amplitude texture", deviation(detail) > width * height * 4)
            assertTrue("Deband must soften very small steps", deviation(bands) < width * height)
            for (mode in listOf(AndroidQualityMode.DETAIL, AndroidQualityMode.DEBAND)) {
                val edges = render(mode) { x, _ -> if (x < width / 2) 40 else 200 }
                for (i in edges.indices step 4) {
                    val expected = if ((i / 4) % width < width / 2) 40 else 200
                    assertTrue("$mode must preserve a strong edge", kotlin.math.abs((edges[i].toInt() and 255) - expected) <= 1)
                    assertEquals(255, edges[i + 3].toInt() and 255)
                }
            }
        } finally {
            if (fbo != 0) GlUtil.deleteFbo(fbo)
            if (output != 0) GlUtil.deleteTexture(output)
            if (surface != EGL14.EGL_NO_SURFACE) GlUtil.destroyEglSurface(display, surface)
            GlUtil.destroyEglContext(display, context)
        }
    }

    @Test fun everyHdrModeKeepsOriginalSizeExtendedRangeAndAlpha() {
        val display = GlUtil.getDefaultEglDisplay()
        val context = GlUtil.createEglContext(EGL14.EGL_NO_CONTEXT, display, 3, GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_8888)
        val surface = GlUtil.createFocusedPlaceholderEglSurface(context, display)
        var input = 0
        var output = 0
        var fbo = 0
        try {
            val extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty()
            assumeTrue("Floating-point render targets are required", extensions.contains("GL_EXT_color_buffer_float"))
            input = GlUtil.createTexture(2, 2, true)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, input)
            val pixels = ByteBuffer.allocateDirect(2 * 2 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            repeat(4) { pixels.put(1.5f).put(1.25f).put(1.125f).put(.75f) }
            pixels.flip()
            GLES30.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 2, 2, GLES20.GL_RGBA, GLES20.GL_FLOAT, pixels)
            GlUtil.checkGlError()
            output = GlUtil.createTexture(2, 2, true)
            fbo = GlUtil.createFboForTexture(output)
            for (mode in AndroidQualityMode.values()) {
                val program = ExoAndroidQualityProgram(mode, useHdr = true, outputSize = 3840 to 2160)
                try {
                    val size = program.configure(2, 2)
                    assertEquals(2, size.width)
                    assertEquals(2, size.height)
                    GlUtil.focusFramebufferUsingCurrentContext(fbo, 2, 2)
                    program.drawFrame(input, 0)
                    val result = ByteBuffer.allocateDirect(2 * 2 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    GLES30.glReadPixels(0, 0, 2, 2, GLES20.GL_RGBA, GLES20.GL_FLOAT, result)
                    GlUtil.checkGlError()
                    for (i in 0 until result.capacity() step 4) {
                        assertEquals(1.5f, result.get(i), .005f)
                        assertEquals(1.25f, result.get(i + 1), .005f)
                        assertEquals(1.125f, result.get(i + 2), .005f)
                        assertEquals(.75f, result.get(i + 3), .005f)
                    }
                } finally {
                    program.release()
                }
            }
        } finally {
            if (fbo != 0) GlUtil.deleteFbo(fbo)
            if (output != 0) GlUtil.deleteTexture(output)
            if (input != 0) GlUtil.deleteTexture(input)
            if (surface != EGL14.EGL_NO_SURFACE) GlUtil.destroyEglSurface(display, surface)
            GlUtil.destroyEglContext(display, context)
        }
    }
}
