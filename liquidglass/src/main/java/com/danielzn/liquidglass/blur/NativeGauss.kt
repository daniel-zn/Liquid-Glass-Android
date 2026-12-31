package com.danielzn.liquidglass.blur

import android.graphics.Bitmap

/**
 * CPU kernels of the classic pipeline (glass.cpp). Every bitmap is ARGB_8888, and the ones named result or
 * map are mutable; anything else throws. Safe to call from any thread, one bitmap at a time.
 */
object NativeGauss {
    init {
        System.loadLibrary("nativegauss")
    }

    /**
     * Gaussian blur with clamped edges. [result] has [source]'s size and may be [source] itself, or is half,
     * a quarter ... a sixteenth of it (rounded up): a blur of 1.5 to 3 of its pixels loses nothing there.
     *
     * @param sigma standard deviation in pixels: below 0.25 copies, above 50 blurs like 50
     * @param linear average in linear light (brighter highlights) instead of on the stored values
     */
    external fun blur(source: Bitmap, result: Bitmap, sigma: Float, linear: Boolean)

    /** Fills [map] with a displacement field; [mode] is the ordinal of a DisplacementMode. R/G 128 = no shift. */
    external fun displacementMap(map: Bitmap, mode: Int)

    /** Moves every pixel by [map] times [scale] pixels, and each channel its own offset further the same way. */
    external fun aberrate(
        source: Bitmap, map: Bitmap, result: Bitmap, scale: Float, red: Float, green: Float, blue: Float
    )

    /** Bends the edges like a slab of glass of refractive index [factor], splitting the channels by [gain]. */
    external fun disperse(
        source: Bitmap, result: Bitmap, thickness: Float, factor: Float, gain: Float, reach: Float
    )
}
