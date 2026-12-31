package com.danielzn.liquidglass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import com.danielzn.liquidglass.blur.NativeGauss
import kotlin.math.ceil

/** Shape of the classic pipeline's edge distortion. */
enum class DisplacementMode { STANDARD, POLAR, PROMINENT }

/**
 * The classic pipeline (below API 31, dispersion, or a custom backdrop): the backdrop is drawn in software
 * at one scale, blurred down to a smaller one and refracted there. Drawing [result] with [scale] undone puts
 * every backdrop pixel back where it was.
 *
 * What was computed last is keyed by value, so nothing has to be marked dirty: [render] redoes the pixel
 * work only when the captured pixels or a parameter really differ.
 */
internal class CpuGlass {

    sealed interface Effect
    data class Aberration(
        val mode: DisplacementMode, val scale: Float, val red: Float, val green: Float, val blue: Float
    ) : Effect

    data class Dispersion(val thickness: Float, val factor: Float, val gain: Float) : Effect

    /**
     * Everything but the backdrop the result depends on. Lengths in view pixels. The backdrop is drawn at
     * [captureScale]; [scale], that of the result, is the same or up to four times half of it.
     */
    data class Look(
        val sigma: Float, val linear: Boolean, val effect: Effect?, val captureScale: Float, val scale: Float
    )

    /** The last rendered glass; one of the bitmaps below, valid until the next [render] or [release]. */
    var result: Bitmap? = null
        private set
    var look: Look? = null
        private set

    /** How much smaller than the view [result] is. */
    val scale: Float get() = look?.scale ?: 1f

    // What the last render took; 0 for a stage that had nothing to do
    var captureNs = 0L
        private set
    var blurNs = 0L
        private set
    var effectNs = 0L
        private set

    private var backdrop: Bitmap? = null  // the capture [result] was made from
    private var next: Bitmap? = null      // where the next capture goes
    private var blurred: Bitmap? = null   // only with an effect
    private var output: Bitmap? = null
    private var map: Bitmap? = null
    private var mapMode: DisplacementMode? = null
    private val scaler = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * Renders [look] over the [width] x [height] pixels that [capture] draws (into a canvas in view
     * coordinates). [fresh]: nothing behind the glass changed since the last call, so what was captured
     * then is still good.
     *
     * @return whether the pixels changed (false: [result] is still right)
     */
    fun render(width: Int, height: Int, look: Look, fresh: Boolean, capture: (Canvas) -> Unit): Boolean {
        captureNs = 0L
        blurNs = 0L
        effectNs = 0L
        val w = bufferSize(width, look.captureScale)
        val h = bufferSize(height, look.captureScale)
        val old = backdrop
        var same = fresh && old != null && old.width == w && old.height == h
        if (!same) {
            val start = System.nanoTime()
            val target = fit(next, w, h)
            next = target
            draw(target, look.captureScale, capture)
            same = old != null && target.sameAs(old)
            if (!same) {
                backdrop = target
                next = old
            }
            captureNs = System.nanoTime() - start
        }
        if (same && look == this.look && result != null) return false
        this.look = look
        result = process(backdrop!!, look, bufferSize(width, look.scale), bufferSize(height, look.scale))
        return true
    }

    private fun draw(target: Bitmap, scale: Float, capture: (Canvas) -> Unit) {
        target.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(target)
        canvas.scale(scale, scale)
        try {
            capture(canvas)
        } catch (e: Exception) {
            Log.e(TAG, "Backdrop capture failed", e)
            target.eraseColor(CAPTURE_FAILED)
        }
    }

    private fun process(backdrop: Bitmap, look: Look, w: Int, h: Int): Bitmap {
        val sigma = look.sigma * look.captureScale
        val effect = look.effect
        val blurs = sigma > MIN_SIGMA
        if (effect == null && !blurs) return backdrop
        val out = fit(output, w, h).also { output = it }
        val start = System.nanoTime()
        var source = backdrop
        if (blurs) {
            source = if (effect == null) out else fit(blurred, w, h).also { blurred = it }
            NativeGauss.blur(backdrop, source, sigma, look.linear)
        }
        val blurredAt = System.nanoTime()
        if (blurs) blurNs = blurredAt - start
        when (effect) {
            is Aberration -> NativeGauss.aberrate(
                source, map(effect.mode, w, h), out,
                effect.scale * look.scale, effect.red * look.scale, effect.green * look.scale, effect.blue * look.scale
            )
            is Dispersion -> NativeGauss.disperse(
                source, out, effect.thickness * DISPERSION_BAND, effect.factor, effect.gain, DISPERSION_REACH * look.scale
            )
            null -> return out
        }
        effectNs = System.nanoTime() - blurredAt
        return out
    }

    /** The displacement field of [mode] at [w] x [h], made on first use. */
    fun map(mode: DisplacementMode, w: Int, h: Int): Bitmap {
        val old = map
        val fitted = fit(old, w, h)
        if (fitted !== old || mapMode != mode) {
            NativeGauss.displacementMap(fitted, mode.ordinal)
            map = fitted
            mapMode = mode
        }
        return fitted
    }

    /** Draws a custom backdrop into a capture canvas, stretched over [bounds]. */
    fun drawCustom(canvas: Canvas, bitmap: Bitmap?, bounds: RectF) {
        if (bitmap == null || bitmap.isRecycled) canvas.drawColor(CAPTURE_FAILED)
        else canvas.drawBitmap(bitmap, null, bounds, scaler)
    }

    /** Drops every bitmap; the next [render] starts over. */
    fun release() {
        releaseImages()
        map?.recycle()
        map = null
        mapMode = null
    }

    /** Like [release], but keeps the [map] (the GPU pipeline uses it too). */
    fun releaseImages() {
        for (b in arrayOf(backdrop, next, blurred, output)) b?.recycle()
        backdrop = null
        next = null
        blurred = null
        output = null
        result = null
        look = null
    }

    /** [old] when it has the size, else a new bitmap in its place */
    private fun fit(old: Bitmap?, w: Int, h: Int): Bitmap {
        if (old != null && old.width == w && old.height == h) return old
        old?.recycle()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    companion object {
        private const val TAG = "CpuGlass"
        private const val CAPTURE_FAILED = 0xC8FFFFFF.toInt()
        private const val MIN_SIGMA = 0.25f

        // The look the effect had at its default half scale, now the same at every scale
        private const val DISPERSION_BAND = 0.5f
        private const val DISPERSION_REACH = 10f

        /** Standard deviation of a blur [radius], both in view pixels; radii end at 25. */
        fun sigma(radius: Float): Float = radius.coerceIn(0f, 25f) * 0.33f

        /** Pixels of a buffer that covers [size] view pixels at [scale]. */
        fun bufferSize(size: Int, scale: Float): Int = ceil(size * scale).toInt().coerceAtLeast(1)
    }
}
