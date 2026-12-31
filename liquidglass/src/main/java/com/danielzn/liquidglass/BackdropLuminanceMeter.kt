package com.danielzn.liquidglass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.ViewTreeObserver
import kotlin.math.abs

/**
 * How bright the backdrop of a [LiquidGlassView] is, for switching the foreground (and, where the lens does
 * not tint every pixel by itself, the tint) between a light and a dark appearance.
 *
 * At most once per [intervalMs] the backdrop is drawn into 24 x 24 pixels, and only after the window drew
 * something: over a still window the meter settles and then does nothing at all.
 */
internal class BackdropLuminanceMeter(
    private val view: LiquidGlassView,
    private val onLuminance: (Float) -> Unit
) {
    var intervalMs = 350L

    /** Whether the backdrop counts as light. */
    val isOverLight: Boolean get() = level.isOverLight

    private val level = LuminanceLevel()
    private var sample = Float.NaN
    private var running = false
    private var scheduled = false
    private var drawn = true  // the window drew since the last sample
    private var bitmap: Bitmap? = null
    private val pixels = IntArray(SIZE * SIZE)
    private val offset = IntArray(2)
    private val capture = BackdropCapture()

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        drawn = true
        schedule()
        true
    }

    private val tick = Runnable {
        scheduled = false
        if (!running || !view.isShown) return@Runnable  // shown again, the window draws
        if (drawn) {
            drawn = false
            sample = measure()
        }
        if (sample.isNaN()) return@Runnable
        level.submit(sample)
        onLuminance(level.smoothed)
        // Another window's drawing goes unnoticed here, so that one is sampled all the time
        val elsewhere = view.backdropView?.rootView !== view.rootView
        if (elsewhere) drawn = true
        if (elsewhere || !level.isSettled(sample)) schedule()
    }

    fun start() {
        if (running) return
        running = true
        drawn = true
        view.viewTreeObserver.addOnPreDrawListener(preDraw)
        schedule()
    }

    fun stop() {
        if (!running) return
        running = false
        scheduled = false
        view.viewTreeObserver.removeOnPreDrawListener(preDraw)
        view.removeCallbacks(tick)
        bitmap?.recycle()
        bitmap = null
    }

    private fun schedule() {
        if (scheduled || !running) return
        scheduled = true
        view.postDelayed(tick, intervalMs)
    }

    /** Mean luminance behind the glass, NaN when it cannot be drawn. */
    private fun measure(): Float {
        val source = view.backdropView ?: return Float.NaN
        if (view.width <= 0 || view.height <= 0) return Float.NaN
        val target = bitmap ?: Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888).also { bitmap = it }
        target.eraseColor(Color.GRAY)  // where the source draws nothing
        val canvas = Canvas(target)
        canvas.scale(SIZE.toFloat() / view.width, SIZE.toFloat() / view.height)
        BackdropCapture.offset(view, source, offset)
        canvas.translate(-offset[0].toFloat(), -offset[1].toFloat())
        view.isCapturingBackdrop = true
        try {
            capture.draw(canvas, source, view, view.glassUnderlay, noGlass = true)
        } catch (_: Exception) {
            return Float.NaN
        } finally {
            view.isCapturingBackdrop = false
        }
        target.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        return LuminanceLevel.mean(pixels)
    }

    private companion object {
        const val SIZE = 24
    }
}

/** Smooths luminance samples (0..1) and tells light from dark, with a gap between the two thresholds. */
internal class LuminanceLevel {
    var smoothed = 0.5f
        private set
    var isOverLight = false
        private set

    fun submit(sample: Float) {
        // Lands on the sample at last, instead of approaching it for ever
        smoothed = if (isSettled(sample)) sample else smoothed + (sample - smoothed) * SMOOTHING
        if (smoothed > LIGHT) isOverLight = true
        else if (smoothed < DARK) isOverLight = false
    }

    /** Whether submitting [sample] again would change nothing worth seeing. */
    fun isSettled(sample: Float): Boolean = abs(sample - smoothed) < 1f / 512f

    companion object {
        private const val SMOOTHING = 0.35f
        const val LIGHT = 0.60f
        const val DARK = 0.45f

        /** Mean luminance of opaque ARGB [pixels]. */
        fun mean(pixels: IntArray): Float {
            var r = 0L
            var g = 0L
            var b = 0L
            for (p in pixels) {
                r += p shr 16 and 255
                g += p shr 8 and 255
                b += p and 255
            }
            val full = 255f * pixels.size
            return (0.2126f * r + 0.7152f * g + 0.0722f * b) / full
        }

        /** The tint over a backdrop of [luminance]: white lifts a dark one, black calms a light one. */
        fun tint(luminance: Float): Int {
            val s = ((luminance - 0.35f) / 0.40f).coerceIn(0f, 1f)
            val light = s * s * (3f - 2f * s)
            val channel = ((1f - light) * 255f).toInt()
            val alpha = ((0.14f + 0.08f * light) * 255f).toInt()
            return alpha shl 24 or (channel shl 16) or (channel shl 8) or channel
        }
    }
}
