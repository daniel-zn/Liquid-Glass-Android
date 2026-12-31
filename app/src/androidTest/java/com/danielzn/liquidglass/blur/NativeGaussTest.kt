package com.danielzn.liquidglass.blur

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/**
 * The JNI layer on a device: bitmaps in, bitmaps out, and what it refuses. The kernels themselves have
 * their property tests in verify/native, which run on any machine.
 */
@RunWith(AndroidJUnit4::class)
class NativeGaussTest {

    private fun noise(w: Int, h: Int): Bitmap {
        val random = Random(1)
        return Bitmap.createBitmap(IntArray(w * h) { random.nextInt() or (0xFF shl 24) }, w, h, Bitmap.Config.ARGB_8888)
            .copy(Bitmap.Config.ARGB_8888, true)
    }

    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    @Test
    fun aPlainColourStaysExactlyThatColour() {
        for (sigma in listOf(0.3f, 1.98f, 8f, 50f)) for (linear in listOf(false, true)) {
            val b = Bitmap.createBitmap(130, 70, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF80C1FE.toInt()) }
            NativeGauss.blur(b, b, sigma, linear)
            assertTrue("sigma $sigma, linear $linear", pixels(b).all { it == 0xFF80C1FE.toInt() })
        }
    }

    @Test
    fun inPlaceIsTheSameAsIntoAnotherBitmap() {
        val source = noise(131, 77)
        val result = Bitmap.createBitmap(131, 77, Bitmap.Config.ARGB_8888)
        NativeGauss.blur(source, result, 3.3f, false)
        NativeGauss.blur(source, source, 3.3f, false)
        assertArrayEquals(pixels(result), pixels(source))
    }

    @Test
    fun noDisplacementMovesNothing() {
        val source = noise(64, 48)
        val map = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF808080.toInt()) }
        val result = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        NativeGauss.aberrate(source, map, result, 70f, 0f, -0.05f, -0.1f)
        assertArrayEquals(pixels(source), pixels(result))
    }

    @Test
    fun whatItCannotWriteToIsRefused() {
        val source = noise(16, 16)
        val fixed = source.copy(Bitmap.Config.ARGB_8888, false)
        assertThrows(IllegalStateException::class.java) { NativeGauss.blur(source, fixed, 2f, false) }
        val other = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565)
        assertThrows(IllegalArgumentException::class.java) { NativeGauss.blur(source, other, 2f, false) }
        val small = Bitmap.createBitmap(8, 16, Bitmap.Config.ARGB_8888)
        assertThrows(IllegalArgumentException::class.java) { NativeGauss.blur(source, small, 2f, false) }
        assertEquals(16, source.width)
    }
}
