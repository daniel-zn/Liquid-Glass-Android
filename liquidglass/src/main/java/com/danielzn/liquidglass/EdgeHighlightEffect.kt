package com.danielzn.liquidglass

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.RuntimeXfermode
import android.graphics.Shader
import android.os.Build
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The lit border of the pipelines without a lens shader: a ring along the shape with a gradient across it
 * that follows the finger. Paths and gradients are kept until something they depend on changes.
 */
class EdgeHighlightEffect {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shape = Path()
    private val ring = Path()
    private val inner = Path()

    // What the paths and gradients were made for
    private val bounds = RectF()
    private val radii = FloatArray(8)
    private var borderWidth = Float.NaN
    private val touch = PointF(Float.NaN, Float.NaN)
    private var screenShader: Shader? = null
    private var overlayShader: Shader? = null

    // API 36+: both passes in one, adapted to the luminance under every pixel; null falls back to two passes
    private var rimBlender: RuntimeXfermode? = null
    private var rimBlenderTried = false

    /**
     * @param cornerRadii 8 values in the order of [Path.addRoundRect]
     * @param mouseOffset touch position, -100..100 across the bounds (further out counts as at the border)
     * @param borderWidth in pixels
     * @param opacity 0..100
     * @param apiLevelCap see [LiquidGlassView.debugApiLevelCap]
     */
    fun draw(
        canvas: Canvas,
        bounds: RectF,
        cornerRadii: FloatArray,
        mouseOffset: PointF = PointF(0f, 0f),
        overLight: Boolean = false,
        borderWidth: Float = 1.5f,
        opacity: Float = 100f,
        apiLevelCap: Int = Int.MAX_VALUE
    ) {
        val strength = (opacity / 100f).coerceIn(0f, 1f)
        if (strength <= 0f) return
        update(bounds, cornerRadii, borderWidth, mouseOffset)
        if (overLight) {
            paint.shader = null
            paint.color = Color.argb((0.2f * strength * 255).toInt(), 0, 0, 0)
            canvas.drawPath(shape, paint)
            paint.color = Color.argb((strength * 255).toInt(), 0, 0, 0)
            paint.xfermode = OVERLAY
            canvas.drawPath(shape, paint)
        }
        if (canvas.isHardwareAccelerated && GlassRuntimeEffects.isSupported && apiLevelCap >= Build.VERSION_CODES.BAKLAVA) {
            if (!rimBlenderTried) {
                rimBlenderTried = true
                rimBlender = GlassRuntimeEffects.createRimBlender()
            }
            val blender = rimBlender
            if (blender != null) {
                // The gradient of the overlay pass; the blender adds the share of the screen one
                paint.shader = overlayShader
                paint.alpha = (strength * 255).toInt()
                paint.xfermode = blender
                canvas.drawPath(ring, paint)
                paint.xfermode = null
                return
            }
        }
        paint.shader = screenShader
        paint.alpha = (0.2f * strength * 255).toInt()
        paint.xfermode = SCREEN
        canvas.drawPath(ring, paint)
        paint.shader = overlayShader
        paint.alpha = (strength * 255).toInt()
        paint.xfermode = OVERLAY
        canvas.drawPath(ring, paint)
        paint.xfermode = null
    }

    private fun update(b: RectF, r: FloatArray, width: Float, t: PointF) {
        val moved = b != bounds
        if (moved || width != borderWidth || !r.contentEquals(radii)) {
            shape.reset()
            shape.addRoundRect(b, r, Path.Direction.CW)
            inner.reset()
            val innerRadii = FloatArray(8) { max(r[it] - width, 0f) }
            inner.addRoundRect(
                RectF(b.left + width, b.top + width, b.right - width, b.bottom - width), innerRadii, Path.Direction.CW
            )
            ring.set(shape)
            ring.op(inner, Path.Op.DIFFERENCE)
            r.copyInto(radii)
            borderWidth = width
        }
        val x = t.x.coerceIn(-100f, 100f)
        val y = t.y.coerceIn(-100f, 100f)
        if (moved || touch.x != x || touch.y != y) {
            screenShader = gradient(b, x, y, 0.12f, 0.4f)
            overlayShader = gradient(b, x, y, 0.32f, 0.6f)
            touch.set(x, y)
        }
        bounds.set(b)
    }

    private fun gradient(b: RectF, x: Float, y: Float, first: Float, second: Float): Shader {
        val angle = Math.toRadians(135.0 + x * 1.2).toFloat()
        val reach = max(b.width(), b.height()) / 2f
        val dx = reach * cos(angle)
        val dy = reach * sin(angle)
        return LinearGradient(
            b.centerX() - dx, b.centerY() - dy, b.centerX() + dx, b.centerY() + dy,
            intArrayOf(
                0x00FFFFFF, Color.argb(alpha(first, 0.008f, x), 255, 255, 255),
                Color.argb(alpha(second, 0.012f, x), 255, 255, 255), 0x00FFFFFF
            ),
            floatArrayOf(0f, firstStop(y), secondStop(y), 1f),
            Shader.TileMode.CLAMP
        )
    }

    internal companion object {
        private val SCREEN = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
        private val OVERLAY = PorterDuffXfermode(PorterDuff.Mode.OVERLAY)

        /** Alpha (0..255) of a gradient stop: brighter the further the finger is from the middle. */
        fun alpha(base: Float, gain: Float, x: Float): Int = (min(base + abs(x) * gain, 1f) * 255).toInt()

        fun firstStop(y: Float): Float = max(0.1f, 0.33f + y * 0.003f)
        fun secondStop(y: Float): Float = min(0.9f, 0.66f + y * 0.004f)
    }
}
