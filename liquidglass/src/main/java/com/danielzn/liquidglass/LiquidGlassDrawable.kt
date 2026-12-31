package com.danielzn.liquidglass

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import kotlin.math.min

/**
 * Liquid Glass as a [Drawable]: set it as any view's background and that view becomes glass
 * (the lens pipeline: refraction and dispersion at the rim, rim light, blur, tint) over
 * [backdropSource] with [backdropUnderlay] under it. No layout changes needed.
 *
 * - Draws only when something changed: a property, its bounds, the host view's position on
 *   screen (a pre-draw check, only on frames the window draws anyway), [invalidateBackdrop],
 *   or a new frame from a [SurfaceBackdrop] (attached while the host is attached).
 * - No per-frame allocation; the lens parameters are rebuilt only on a property or size change.
 * - API 33+ (AGSL). Otherwise, or with no backdrop, [drawFallback] paints the shape
 *   ([fallbackColor] by default; override it for a richer fallback).
 *
 * The drawable needs its host: the view it is the background of ([getCallback]).
 */
open class LiquidGlassDrawable @JvmOverloads constructor(
    cornerRadius: Float = 0f,
    look: GlassLook = GlassLook()
) : Drawable(), GlassSurface {

    private val look = look.copy()

    /** Corner radius (px); anything over half the short side is a capsule. */
    var cornerRadius: Float = GlassGeometry.radius(cornerRadius)
        set(value) {
            val radius = GlassGeometry.radius(value)
            if (field == radius) return
            field = radius
            paramsDirty = true
            invalidateSelf()
        }

    /** Painted by [drawFallback] when the lens can't draw. */
    var fallbackColor: Int = 0x99202024.toInt()
        set(value) {
            if (field == value) return
            field = value
            updateFallbackPaint()
            invalidateSelf()
        }

    /** The view drawn as the backdrop (null, or the host itself: the host's parent). */
    var backdropSource: View? = null
        set(value) {
            if (field === value) return
            field = value
            invalidateSelf()
        }

    /** Screen-space content under the backdrop (see [SurfaceBackdrop]). */
    var backdropUnderlay: BackdropUnderlay? = null
        set(value) {
            if (field === value) return
            join(null)
            if (Build.VERSION.SDK_INT >= 33) (field as? GlassRimOverlay)?.remove(this)
            field = value
            host?.let {
                if (trackedHost !== it) track(it)
                if (it.isAttachedToWindow) join(it)
            }
            invalidateSelf()
        }

    /** The host that [backdropUnderlay] knows of: where this glass is drawn, null while it isn't. */
    private var joined: View? = null

    private fun join(h: View?) {
        if (joined === h) return
        val underlay = backdropUnderlay as? GlassAttachable
        joined?.let { underlay?.detach(it) }
        joined = h
        if (h != null) underlay?.attach(h)
    }

    /** Re-record when the host moves on screen (default true). */
    var tracksPosition: Boolean = true

    /** Glass off: only [drawFallback] (e.g. Reduce Transparency, or a measurement). */
    var lensEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            invalidateSelf()
        }

    override val glassBackdropSource: View?
        get() = backdropSource?.takeIf { it !== host } ?: host?.parent as? View
    override val glassUnderlay: BackdropUnderlay?
        get() = backdropUnderlay
    override var glassCapturing: Boolean = false

    /** True when the last draw was lens glass (false: the fallback). */
    var isLensActive: Boolean = false
        private set

    protected val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fallbackColor }
    private val shapeRect = RectF()
    private var lens: Any? = null  // GlassLensRenderer on API 33+ (Any so this class loads below 33)
    private var params: GlassLensRenderer.LensParams? = null
    private var paramsDirty = true
    private var paramsDensity = 0f
    private var alpha = 255

    private var trackedHost: View? = null
    private val hostLoc = IntArray(2)
    private val lastPosition = IntArray(6)
    private val nowPosition = IntArray(6)
    private val watch = RedrawWatch(::changed, ::invalidateSelf)

    /** The recording this was last drawn with (a [BackdropNode], API 31+), null if with none. */
    private var behind: Any? = null
    internal val recording: Contents?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) (behind as? BackdropNode)?.contents else null
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            watch.start(v)
            if (host === v) join(v)
        }

        override fun onViewDetachedFromWindow(v: View) {
            watch.stop()
            join(null)
            releaseLens()
        }
    }

    /**
     * The view this is drawn in: the callback, or, inside a container drawable (a
     * StateListDrawable for focus states, a LayerDrawable), the container's own host.
     */
    val host: View?
        get() {
            var cb: Any? = callback
            var depth = 0
            while (cb is Drawable && depth < 8) {
                cb = cb.callback
                depth++
            }
            return cb as? View
        }

    /** Copies [value] into this glass's look and redraws. */
    fun setLook(value: GlassLook) {
        look.set(value)
        paramsDirty = true
        invalidateSelf()
    }

    /** A copy of the current look. */
    fun getLook(): GlassLook = look.copy()

    /** The backdrop's content changed in a way the glass can't see: redraw once. */
    fun invalidateBackdrop() {
        backdropVersion++
        invalidateSelf()
    }

    private var backdropVersion = 0
    override val glassBackdropVersion: Int get() = backdropVersion

    /**
     * Called at the start of every draw: a subclass may set [backdropSource] and
     * [backdropUnderlay] here (e.g. from a registry), without that causing another draw.
     */
    protected open fun onPrepareBackdrop(host: View?) {}

    private var preparing = false

    override fun invalidateSelf() {
        if (!preparing) super.invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (glassCapturing) return
        watch.onDrawn()
        behind = null
        val h = host
        preparing = true
        try {
            onPrepareBackdrop(h)
        } finally {
            preparing = false
        }
        if (h != null && trackedHost !== h) track(h)
        if (h != null && h.isAttachedToWindow) join(h)
        val b = bounds
        if (b.isEmpty) return
        // Live video glass drawn here, in the window: only the rim, one shader over the current picture.
        if (Build.VERSION.SDK_INT >= 33 && lensEnabled && h != null && drawLiveRim(canvas, h)) {
            isLensActive = true
            rememberPosition(h)
            (backdropUnderlay as? GlassAttachable)?.onGlassDrawn()
            return
        }
        // Drawn by an overlay layer (live video glass): only say where we are and what lens; the layer
        // draws the glass itself from each new video picture, without this view being drawn again.
        if (Build.VERSION.SDK_INT >= 33 && lensEnabled && h != null && reportToOverlay(h)) {
            isLensActive = true
            rememberPosition(h)
            (backdropUnderlay as? GlassAttachable)?.onGlassDrawn()
            return
        }
        // A fade (state changes, a parent's StateListDrawable) sets our alpha: the lens honours it
        // through a layer, only while it is under 255.
        val layer = if (alpha < 255 && lensEnabled) canvas.saveLayerAlpha(b.left.toFloat(), b.top.toFloat(),
            b.right.toFloat(), b.bottom.toFloat(), alpha) else -1
        isLensActive = lensEnabled && h != null && drawLens(canvas, h)
        if (layer >= 0) canvas.restoreToCount(layer)
        if (!isLensActive) drawFallback(canvas, cornerRadiusFor(b.width(), b.height()))
        if (h != null) rememberPosition(h)
        (backdropUnderlay as? GlassAttachable)?.onGlassDrawn()
    }

    /** Paints the shape when there is no lens glass; [radius] is already capped (capsules). */
    protected open fun drawFallback(canvas: Canvas, radius: Float) {
        shapeRect.set(bounds)
        canvas.drawRoundRect(shapeRect, radius, radius, fallbackPaint)
    }

    fun cornerRadiusFor(w: Int, h: Int): Float = min(cornerRadius, min(w, h) / 2f).coerceAtLeast(0f)

    private fun drawLens(canvas: Canvas, h: View): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (!canvas.isHardwareAccelerated) return false
        if (glassBackdropSource == null) return false
        val renderer = (lens as? GlassLensRenderer) ?: GlassLensRenderer().also { lens = it }
        if (!renderer.isAvailable) return false
        val b = bounds
        val p = currentParams(b.width(), b.height(), h.resources.displayMetrics.density)
        return renderer.draw(canvas, h, this, b.left, b.top, b.width(), b.height(), p, GlassGeometry.lensMargin(p.blurRadius, GlassGeometry.reach(p)))
            .also { if (it) behind = renderer.backdrop }
    }

    private val windowLoc = IntArray(2)
    private var livePainter: Any? = null   // LiveRim.Painter (API 33+)

    @androidx.annotation.RequiresApi(33)
    private fun drawLiveRim(canvas: Canvas, h: View): Boolean {
        val rim = backdropUnderlay as? LiveRim ?: return false
        if (!canvas.isHardwareAccelerated) return false
        val painter = (livePainter as? LiveRim.Painter) ?: LiveRim.Painter().also { livePainter = it }
        val b = bounds
        val p = currentParams(b.width(), b.height(), h.resources.displayMetrics.density)
        return rim.draw(canvas, h, b, p, alpha / 255f, painter)
    }

    @androidx.annotation.RequiresApi(33)
    private fun reportToOverlay(h: View): Boolean {
        val o = backdropUnderlay as? GlassRimOverlay ?: return false
        val b = bounds
        val p = currentParams(b.width(), b.height(), h.resources.displayMetrics.density)
        o.update(this, h, b.left.toFloat(), b.top.toFloat(), b.width().toFloat(), b.height().toFloat(), p, alpha / 255f)
        return true
    }

    private fun currentParams(w: Int, hgt: Int, density: Float): GlassLensRenderer.LensParams {
        val cached = params
        if (cached != null && !paramsDirty && density == paramsDensity) return cached
        val p = GlassGeometry.lensParams(look, w.toFloat(), hgt.toFloat(), cornerRadius, density)
        params = p
        paramsDensity = density
        paramsDirty = false
        return p
    }

    private var lastW = -1
    private var lastH = -1

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        // Moving (scrolling) keeps the shape: the parameters only depend on the size.
        if (bounds.width() != lastW || bounds.height() != lastH) {
            lastW = bounds.width()
            lastH = bounds.height()
            paramsDirty = true
        }
    }

    /** Hidden with its host, by its container (a StateListDrawable switching to the focused look), or replaced: nothing is copied for it. */
    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        Contents.glassCameOrWent()
        if (!visible) {
            join(null)
            if (Build.VERSION.SDK_INT >= 33) (backdropUnderlay as? GlassRimOverlay)?.remove(this)
        }
        return changed
    }

    override fun getOutline(outline: Outline) {
        val b = bounds
        outline.setRoundRect(b, cornerRadiusFor(b.width(), b.height()))
        outline.alpha = 0f  // the glass is translucent: elevation shadows stay soft
    }

    override fun setAlpha(alpha: Int) {
        if (this.alpha == alpha) return
        this.alpha = alpha
        updateFallbackPaint()
        invalidateSelf()
    }

    /** The paint has one alpha: the colour's own times the drawable's. */
    private fun updateFallbackPaint() {
        fallbackPaint.color = fallbackColor
        fallbackPaint.alpha = fallbackPaint.alpha * alpha / 255
    }

    override fun getAlpha(): Int = alpha

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fallbackPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private fun track(h: View) {
        trackedHost?.let { old ->
            old.removeOnAttachStateChangeListener(attachListener)
            if (old.isAttachedToWindow) attachListener.onViewDetachedFromWindow(old)
        }
        trackedHost = h
        h.addOnAttachStateChangeListener(attachListener)
        if (h.isAttachedToWindow) attachListener.onViewAttachedToWindow(h)
    }

    private fun releaseLens() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) (lens as? GlassLensRenderer)?.release()
        lens = null
        behind = null
    }

    /**
     * Where the glass is: over its source, and, for an underlay (which lies still on the screen), on the
     * screen. The source's own scrolling moves what is behind the glass just as well.
     */
    private fun position(h: View, out: IntArray) {
        val source = glassBackdropSource
        if (source != null) {
            BackdropCapture.offset(h, source, out)
            out[2] = source.scrollX
            out[3] = source.scrollY
        } else {
            out.fill(0)
        }
        if (backdropUnderlay != null) {
            h.getLocationOnScreen(hostLoc)
            out[4] = hostLoc[0]
            out[5] = hostLoc[1]
        }
    }

    private fun rememberPosition(h: View) = position(h, lastPosition)

    private fun changed(h: View): Boolean {
        if (tracksPosition) {
            position(h, nowPosition)
            if (!nowPosition.contentEquals(lastPosition)) return true
        }
        return viewsChanged(h)
    }

    /** The source got, lost, showed or hid a view behind the glass. */
    private fun viewsChanged(h: View): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val source = glassBackdropSource ?: return false
        return (behind as? BackdropNode)?.sourceChanged(source, h) == true
    }
}
