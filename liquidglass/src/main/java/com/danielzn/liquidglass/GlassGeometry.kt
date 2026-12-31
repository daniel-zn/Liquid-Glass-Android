package com.danielzn.liquidglass

import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/** Pure geometry for [GlassPane] (no Android types, unit-tested on the JVM) for [LiquidGlassDrawable]. */
internal object GlassGeometry {

    /** Shapes under this short side (dp) get a proportionally smaller bend. */
    const val REF_DP = 110f

    /** The lens parameters for a [w] x [h] px pane with [cornerRadius] px corners. */
    fun lensParams(look: GlassLook, w: Float, h: Float, cornerRadius: Float, density: Float): GlassLensRenderer.LensParams {
        val hw = max(w / 2f, 1f)
        val hh = max(h / 2f, 1f)
        val r = cornerRadius.coerceIn(0f, min(hw, hh))
        val shortSide = max(min(w, h), 1f)
        // A convex lip reaches far in on long shapes (pills, shelves, panels: tvOS's wide bending band) but
        // stops a third of the way on round and square controls, so the middle stays calm behind the icon.
        // Never half the control: top and bottom rims stay apart.
        val elongated = max(w, h) > 2f * min(w, h)
        val bevel = bevel(look.bevel, shortSide, if (!look.convex) 0.3f else if (elongated) 0.46f else 0.34f)
        val refract = max(0f, min(look.refraction, refractCap(shortSide, density)))
        return GlassLensRenderer.LensParams(
            blurRadius = (max(look.blurRadius, 0f) * 2f).toInt() / 2f,
            shape1CX = hw, shape1CY = hh, shape1HW = hw, shape1HH = hh,
            radius1TL = r, radius1TR = r, radius1BR = r, radius1BL = r,
            lens1CX = hw, lens1CY = hh, lens1HW = hw, lens1HH = hh,
            rimSoft = 0f,
            shape2CX = 0f, shape2CY = 0f, shape2HW = 0f, shape2HH = 0f, radius2 = 0f,
            blendK = 0f,
            bevel = bevel,
            refract = refract,
            falloff = max(look.falloff, 0f),
            outward = look.convex,
            rimBandMax = rimBand(shortSide),
            dispersion = look.dispersion.coerceIn(0f, 0.9f),
            lightX = look.lightX, lightY = look.lightY,
            spec = max(look.specular, 0f),
            tint = look.tint,
            adaptiveTint = false,
            glassTint = look.glassTint,
            dim = look.dim.coerceIn(0f, 1f),
            saturation = look.saturation,
            press = 0f,
            touchX = 0f, touchY = 0f, touchAmp = 0f,
            backdropScale = look.backdropScale.coerceIn(0.1f, 1f),
            clearInterior = look.clearInterior,
            clearVeil = look.clearVeil.coerceIn(0f, 0.5f),
            convex = look.convex,
            frost = look.frost.coerceIn(0f, 1f)
        )
    }

    /** Widest glow at the lit edge (px). */
    const val RIM_BAND_PX = 6f

    /** Bevel width of a shape [shortSide] px across: [wanted], but no more than [cap] of it (and at least 2). */
    fun bevel(wanted: Float, shortSide: Float, cap: Float = 0.3f): Float = min(wanted, shortSide * cap).coerceAtLeast(2f)

    /** The longest bend a shape [shortSide] px across takes; under [REF_DP] it shrinks with the square. */
    fun refractCap(shortSide: Float, density: Float): Float = 0.7f * shortSide * min(1f, shortSide / (REF_DP * density))

    fun rimBand(shortSide: Float): Float = min(RIM_BAND_PX, shortSide * 0.05f).coerceAtLeast(2f)

    /**
     * How far, as a share of the refraction, the lens samples towards the inside at depth [t] of the bevel
     * (0 the edge, 1 its inner end): the inverse power profile for [falloff] > 0, else a square one. The
     * same formula is in the lens shader.
     */
    fun bend(t: Float, falloff: Float): Float {
        if (falloff <= 0.001f) return (1f - t) * (1f - t)
        val end = 5f.pow(-falloff)
        return ((1f + 4f * t).pow(-falloff) - end) / (1f - end)
    }

    /**
     * The largest refraction that keeps depth + bend increasing with depth, so that the edge stretches the
     * picture but never mirrors it: 1 over the slope of [bend] at the edge. [press] (0..1) makes the shader
     * bend 60 % further.
     */
    fun noFoldCap(bevel: Float, falloff: Float, press: Float): Float {
        val cap = if (falloff > 0.001f) bevel * (1f - 5f.pow(-falloff)) / (4f * falloff) else bevel * 0.5f
        return cap / (1f + 0.6f * press)
    }

    /**
     * Where a view would start without its own [scale] about [pivot], given where it starts now (a whole
     * pixel, as getLocationOnScreen reports it).
     */
    fun unscaledOrigin(origin: Int, scale: Float, pivot: Float): Int =
        if (scale == 1f) origin else (origin - (1f - scale) * pivot).roundToInt()

    /** Standard deviation of RenderEffect's blur of [radius] px (HWUI's radius to sigma conversion). */
    fun effectSigma(radius: Float): Float = if (radius > 0f) 0.57735f * radius + 0.5f else 0f

    /**
     * The radius that, blurring at [scale] and taken in full size pixels, spreads as far as [radius] does at
     * full size (the conversion's constant half pixel does not scale by itself).
     */
    fun scaledBlurRadius(radius: Float, scale: Float): Float =
        if (scale >= 1f) radius else max((effectSigma(radius) * scale - 0.5f) / 0.57735f, 0f) / scale

    /** The smallest power of two scale that holds a picture blurred by [sigma] px: the blur is still 1.5 pixels wide. */
    fun blurScale(sigma: Float): Float = halved(sigma, 3f)

    /**
     * The smallest power of two scale to draw a backdrop at that is blurred by [sigma] px afterwards. Drawn small,
     * a hard edge lands up to half a pixel off and jumps by one while it scrolls. Under a blur of 6 of these
     * pixels that is 0.2 / 6 of the edge's contrast; at [blurScale] it would be a visible flicker.
     */
    fun recordScale(sigma: Float): Float = halved(sigma, 12f)

    /** A corner radius that can be drawn: infinity is a capsule like any other huge one, NaN and negatives are square. */
    fun radius(r: Float): Float = if (r.isNaN()) 0f else r.coerceIn(0f, 1e5f)

    private fun halved(sigma: Float, limit: Float): Float {
        var scale = 1f
        while (scale > 1f / 16f && sigma * scale >= limit) scale /= 2f
        return scale
    }

    /**
     * How far a convex lip samples along its outward normal, in px. [t] is 0 at the outer edge and
     * 1 at the inner end of [bevel]; [thick] is the lip's thickness. The slope rises with the cube
     * of the distance from the inner end and is capped at 1.15, then Snell's law at index 1.5,
     * so the bend is a bezel: strong at the outer edge, reaching well in, gone at the inner end. A cap of
     * 4 across the whole bevel translated a strip of the picture (a second copy of whatever sat
     * there). A cap of 64 put the whole curve into the outer pixel. The same formula is in the shader of
     * [GlassLensRenderer]; keep them identical. Over a live video the lip has another profile ([RimShader]).
     */
    fun snellShift(t: Float, thick: Float, bevel: Float): Float {
        if (thick <= 0f || bevel <= 0f) return 0f
        val u = 1f - t.coerceIn(0f, 1f)
        val u2 = u * u
        val slope = min(u2 * u * 2f * (thick / max(bevel, 1f)), 1.15f)
        val th1 = atan(slope)
        val th2 = asin((sin(th1) / 1.5f).coerceIn(-1f, 1f))
        return thick * tan(th1 - th2)
    }

    /**
     * Depth from the edge (px) where a convex lip has all but stopped bending: further in [snellShift] is under
     * a tenth of a pixel, so showing the picture as it is from there on leaves no seam. For small slopes the
     * shift is at most thick * slope / 3; this solves that for 0.1.
     */
    fun convexLip(thick: Float, bevel: Float): Float {
        if (thick <= 0f || bevel <= 0f) return 0f
        return bevel * (1f - (0.15f * max(bevel, 1f) / (thick * thick)).pow(1f / 3f)).coerceAtLeast(0f)
    }

    /** How far past its shape a lens samples (px): 0 unless it samples outward. */
    fun reach(p: GlassLensRenderer.LensParams): Float {
        if (!p.outward) return 0f
        if (!p.convex) return p.refract * (1f + p.dispersion) + p.rimSoft
        val shift = snellShift(0f, p.refract, p.bevel)
        return shift * (1f + p.dispersion * shift / max(p.refract, 1f)) + p.rimSoft
    }

    /**
     * Margin recorded around the pane: what its blur sees past it (three standard deviations), or its lip when it
     * samples outward ([reach]). In steps of 8 px, so that small changes keep the size of the recording. More would
     * only be blurred, and other glass drawn in it, for nothing: a small control's margin is most of its pixels.
     */
    fun lensMargin(p: GlassLensRenderer.LensParams): Int {
        val scale = scaleOf(p)
        val blur = if (p.blurRadius > 0.01f) 3f * effectSigma(p.blurRadius * scale) / scale else 0f
        return (ceil(max(blur, if (p.outward) reach(p) + 8f else 1f)).toInt() + 7) / 8 * 8
    }

    /** The scale that the backdrop is recorded and blurred at. */
    fun scaleOf(p: GlassLensRenderer.LensParams): Float =
        if (p.backdropScale < 0.99f && p.backdropScale > 0f) p.backdropScale else 1f

    /**
     * Where samples may go along one axis of a recording [recSize] px long, into [out] (low, high): a pixel
     * inside the content, which starts at [start] and is [size] long, and inside the recording. Ends inside
     * the recording are rounded to [quantum] towards the content, so that a slow scroll does not build a new
     * effect for every pixel. Always low <= high; content too small for that is sampled in its middle.
     */
    fun sampleRange(start: Float, size: Float, recSize: Int, out: FloatArray, quantum: Int = 4) {
        val end = start + size
        val lo = if (start <= 0f) 1f else ceil((start + 1f) / quantum) * quantum
        val hi = if (end >= recSize) recSize - 1f else floor((end - 1f) / quantum) * quantum
        if (lo <= hi) {
            out[0] = lo
            out[1] = hi
        } else {
            val middle = ((max(start, 0f) + min(end, recSize.toFloat())) / 2f).coerceIn(0f, recSize.toFloat())
            out[0] = middle
            out[1] = middle
        }
    }

    /**
     * Crop of a glass layer, in buffer pixels (left, top, right, bottom), or null when nothing is
     * drawn. [rects] are x, y, w, h of the panes and the scrim. Padded, snapped outward to [quantum]
     * pixels, and clamped to the surface, so a menu blends its own rectangle and a one-pixel slide
     * does not recrop. A full-screen scrim still returns the whole surface.
     */
    fun layerCrop(
        surfaceW: Int,
        surfaceH: Int,
        rects: List<FloatArray>,
        pad: Float = 48f,
        quantum: Int = 64
    ): IntArray? {
        if (surfaceW <= 0 || surfaceH <= 0) return null
        var l = Float.POSITIVE_INFINITY
        var t = Float.POSITIVE_INFINITY
        var r = Float.NEGATIVE_INFINITY
        var b = Float.NEGATIVE_INFINITY
        for (q in rects) {
            if (q.size < 4 || q[2] <= 0f || q[3] <= 0f) continue
            l = min(l, q[0])
            t = min(t, q[1])
            r = max(r, q[0] + q[2])
            b = max(b, q[1] + q[3])
        }
        if (l > r || t > b) return null
        val step = quantum.coerceAtLeast(1).toFloat()
        val ql = (floor((l - pad) / step) * step).toInt().coerceIn(0, surfaceW)
        val qt = (floor((t - pad) / step) * step).toInt().coerceIn(0, surfaceH)
        val qr = (ceil((r + pad) / step) * step).toInt().coerceIn(0, surfaceW)
        val qb = (ceil((b + pad) / step) * step).toInt().coerceIn(0, surfaceH)
        if (qr <= ql || qb <= qt) return null
        return intArrayOf(ql, qt, qr, qb)
    }

    /** Delay before the next copy of a [SurfaceBackdrop] (ms); [fps] <= 0 means at once (one-shot). */
    fun nextCopyDelay(fps: Float, lastRequestAt: Long, now: Long): Long {
        if (fps <= 0f) return 0L
        val interval = (1000f / fps).toLong()
        return (lastRequestAt + interval - now).coerceAtLeast(0L)
    }

    /** Delay before a copy is tried again after [failures] tries in a row that gave nothing: 100 ms, doubling up to 2 s. */
    fun retryDelay(failures: Int, lastRequestAt: Long, now: Long): Long {
        if (failures <= 0) return 0L
        val wait = 100L shl (failures - 1).coerceAtMost(5)
        return (lastRequestAt + wait.coerceAtMost(2000L) - now).coerceAtLeast(0L)
    }
}
