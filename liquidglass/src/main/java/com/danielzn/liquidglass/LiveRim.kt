package com.danielzn.liquidglass

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi

/**
 * Live glass drawn in the window itself: each glass view paints only its rim, with one shader that
 * samples the current video picture (a GPU buffer, [setFrame]) and what lies over the video behind the
 * glass ([setLayer]: a scrim, a dim, the copy of the window underneath). No extra compositor layer, no
 * capture of the view tree, no blur at run time (the video source comes softened); a new picture
 * invalidates only the glass views that use this.
 *
 * As the [LiquidGlassDrawable.backdropUnderlay], the drawable draws with [draw] instead of its lens.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class LiveRim(val name: String) : BackdropUnderlay, GlassAttachable {

    private val hosts = ArrayList<View>()

    /** The video's rectangle in this window's coordinates (the picture is stretched over it). */
    var videoX = 0f
    var videoY = 0f
    var videoW = 1f
    var videoH = 1f

    private var video: BitmapShader? = null
    private var frameBitmap: Bitmap? = null
    @Volatile var frames = 0; private set
    private var version = 0

    /** Called once (main thread) at the first picture since [resetFirstFrame]. */
    var onFirstFrame: Runnable? = null
    private var firstSeen = false
    fun resetFirstFrame() { firstSeen = false }

    /**
     * Staggered: a new picture redraws one glass view per display frame (the next on the next vsync), so each
     * frame's damage is one small region (HWUI redraws a single damage rectangle: the dock and the top buttons
     * together would span the screen). They take turns: pictures that come faster than all have been redrawn
     * don't start over with the first.
     */
    var stagger = true
    private val turns = Turns()
    private var stepPosted = false
    private val staggerStep = Runnable { stepPosted = false; redrawNext() }

    private fun redrawNext() {
        while (true) {
            val i = turns.next(hosts.size)
            if (i < 0) return
            val h = hosts[i]
            if (!h.isShown) continue
            h.invalidate()
            if (turns.left > 0) {
                stepPosted = true
                h.postOnAnimation(staggerStep)
            }
            return
        }
    }

    /** Whose turn it is among a number of glass views: a round for all of them, continued where the last one was. */
    internal class Turns {
        private var at = 0
        /** Views still to be redrawn in this round. */
        var left = 0; private set

        /** Everyone is due (again). */
        fun start(count: Int) { left = count }

        /** The next one of [count], or -1 when everyone had a turn. */
        fun next(count: Int): Int {
            if (left <= 0 || count <= 0) { left = 0; return -1 }
            left--
            if (at >= count) at = 0
            return at++
        }
    }

    private fun redrawAll() {
        for (i in hosts.indices) if (hosts[i].isShown) hosts[i].invalidate()
    }

    /** Frozen: keeps the picture it has (another window's glass is up over this one). */
    var frozen = false

    /** Glass in another window: the copy of the window underneath (kept copying while this glass is shown). */
    var windowCopy: PixelCopyBackdrop? = null

    /** A new video picture (main thread): only the glass views using this redraw. */
    fun setFrame(bmp: Bitmap) {
        if (frozen && video != null) return
        frameBitmap = bmp
        val s = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        s.setLocalMatrix(Matrix().apply {
            setScale(videoW / bmp.width, videoH / bmp.height)
            postTranslate(videoX, videoY)
        })
        video = s
        frames++
        GlassStats.rimFrames++
        version++
        if (stagger) {
            turns.start(hosts.size)
            if (!stepPosted) redrawNext()
        } else redrawAll()
        if (!firstSeen) {
            firstSeen = true
            onFirstFrame?.run()
        }
    }

    // ---- what lies over the video behind the glass, bottom up (up to LAYERS) ----------------------

    private class Layer(val shader: Shader, val x: Float, val y: Float, val w: Float, val h: Float, val alphaOf: View?)

    private val layers = arrayOfNulls<Layer>(LAYERS)

    /**
     * Layer [i] (0 = lowest): [view]'s background, as the glass sees it (the view keeps drawing itself;
     * its live alpha and visibility count). Its position is the view's in this window, offset by [dx], [dy]
     * (a view of another window: where that window is in this one).
     */
    fun setLayer(i: Int, view: View, dx: Float = 0f, dy: Float = 0f) {
        val bg = view.background ?: return clearLayer(i)
        if (view.width <= 0 || view.height <= 0) return
        val color = (bg as? ColorDrawable)?.color
        val bmp: Bitmap
        if (color != null) {
            bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        } else {
            val bw = (view.width / 2).coerceAtLeast(1)
            val bh = (view.height / 2).coerceAtLeast(1)
            bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.scale(bw / view.width.toFloat(), bh / view.height.toFloat())
            val old = Rect(bg.bounds)
            bg.setBounds(0, 0, view.width, view.height)
            bg.draw(c)
            bg.bounds = old
        }
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        setBitmapLayer(i, bmp, loc[0] + dx, loc[1] + dy, view.width.toFloat(), view.height.toFloat(), view)
    }

    /** Layer [i]: a picture covering x, y, w, h (e.g. the copy of the window underneath), alpha from [alphaOf] or 1. */
    fun setBitmapLayer(i: Int, bmp: Bitmap, x: Float, y: Float, w: Float, h: Float, alphaOf: View? = null) {
        val s = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        s.setLocalMatrix(Matrix().apply { setScale(w / bmp.width, h / bmp.height); postTranslate(x, y) })
        layers[i] = Layer(s, x, y, w, h, alphaOf)
        version++
        redrawAll()
    }

    fun clearLayer(i: Int) {
        if (layers[i] == null) return
        layers[i] = null
        version++
        redrawAll()
    }

    // ---- drawing (called by LiquidGlassDrawable) ---------------------------------------------------

    private val loc = IntArray(2)
    private val empty = BitmapShader(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)

    /** One drawable's shader; it keeps the lens's uniforms, which change far less often than the picture. */
    internal class Painter {
        val shader = RuntimeShader(AGSL)
        val paint = Paint()
        var lens: GlassLensRenderer.LensParams? = null
        var width = 0
        var height = 0
    }

    /** Draws [host]'s glass in bounds [b]: the rim and the clear inside's veil; false before the first picture. */
    internal fun draw(canvas: Canvas, host: View, b: Rect, p: GlassLensRenderer.LensParams, alpha: Float, painter: Painter): Boolean {
        val v = video ?: return false
        val shader = painter.shader
        if (painter.lens !== p || painter.width != b.width() || painter.height != b.height()) {
            painter.lens = p
            painter.width = b.width()
            painter.height = b.height()
            shader.setFloatUniform("size", b.width().toFloat(), b.height().toFloat())
            shader.setFloatUniform("shape", p.lens1CX, p.lens1CY, p.lens1HW, p.lens1HH)
            shader.setFloatUniform("radii", p.radius1TL, p.radius1TR, p.radius1BR, p.radius1BL)
            shader.setFloatUniform("bevel", p.bevel)
            shader.setFloatUniform("refractPx", p.refract)
            shader.setFloatUniform("falloff", p.falloff)
            shader.setFloatUniform("refractDir", if (p.outward) 1f else -1f)
            shader.setFloatUniform("dispersion", p.dispersion)
            shader.setFloatUniform("lightDir", p.lightX, p.lightY)
            shader.setFloatUniform("specStrength", p.spec)
            shader.setFloatUniform("rimBandMax", p.rimBandMax)
            shader.setFloatUniform("satFactor", p.saturation / 100f)
            shader.setFloatUniform("dimAmount", p.dim)
            shader.setFloatUniform("clearInterior", if (p.clearInterior) 1f else 0f)
            shader.setFloatUniform("clearVeil", p.clearVeil)
            shader.setFloatUniform("convex", if (p.convex) 1f else 0f)
            shader.setFloatUniform("lip", if (p.convex) GlassGeometry.convexLip(p.refract, p.bevel) else p.bevel)
        }
        host.getLocationInWindow(loc)
        shader.setFloatUniform("origin", (loc[0] + b.left).toFloat(), (loc[1] + b.top).toFloat())
        shader.setFloatUniform("local", b.left.toFloat(), b.top.toFloat())
        shader.setFloatUniform("alpha", alpha)
        shader.setFloatUniform("videoRect", videoX, videoY, videoW, videoH)
        shader.setInputShader("video", v)
        for (i in 0 until LAYERS) {
            val l = layers[i]
            val over = l?.alphaOf
            val a = if (l == null) 0f else if (over == null) 1f else if (over.isShown) over.alpha else 0f
            shader.setFloatUniform(LAYER_ALPHA[i], a)
            if (l == null) {
                shader.setInputShader(LAYER[i], empty)
            } else {
                shader.setInputShader(LAYER[i], l.shader)
                shader.setFloatUniform(LAYER_RECT[i], l.x, l.y, l.w, l.h)
            }
        }
        painter.paint.shader = shader
        canvas.drawRect(b, painter.paint)
        return true
    }

    // ---- as an underlay ------------------------------------------------------------------------

    override fun drawUnderlay(canvas: Canvas) {}
    override val underlayVersion: Int get() = version

    override fun attach(glass: View) {
        if (!hosts.contains(glass)) hosts.add(glass)
        windowCopy?.attach(glass)
    }

    override fun detach(glass: View) {
        hosts.remove(glass)
        windowCopy?.detach(glass)
    }

    override fun onGlassDrawn() {
        windowCopy?.onGlassDrawn()
    }

    companion object {
        const val LAYERS = 4
        private val LAYER = Array(LAYERS) { "l$it" }
        private val LAYER_RECT = Array(LAYERS) { "l${it}Rect" }
        private val LAYER_ALPHA = Array(LAYERS) { "l${it}A" }

        /** The lens of GlassLensRenderer (clear tier), sampling the video picture and the layers over it. */
        internal const val AGSL = """
            uniform shader video;
            uniform shader l0;
            uniform shader l1;
            uniform shader l2;
            uniform shader l3;
            uniform float4 l0Rect; uniform float4 l1Rect; uniform float4 l2Rect; uniform float4 l3Rect;
            uniform float l0A; uniform float l1A; uniform float l2A; uniform float l3A;
            uniform float4 videoRect;
            uniform float2 origin;   // the glass's top-left corner in the window
            uniform float2 local;    // ... and in the host's canvas

            bool inside(float2 s, float4 r) { return s.x >= r.x && s.y >= r.y && s.x < r.x + r.z && s.y < r.y + r.w; }

            vec3 behind(float2 s) {
                float2 vs = clamp(s, videoRect.xy + 0.5, videoRect.xy + videoRect.zw - 0.5);
                half3 c = video.eval(vs).rgb;
                if (l0A > 0.001 && inside(s, l0Rect)) { half4 k = l0.eval(s) * half(l0A); c = k.rgb + c * (1.0 - k.a); }
                if (l1A > 0.001 && inside(s, l1Rect)) { half4 k = l1.eval(s) * half(l1A); c = k.rgb + c * (1.0 - k.a); }
                if (l2A > 0.001 && inside(s, l2Rect)) { half4 k = l2.eval(s) * half(l2A); c = k.rgb + c * (1.0 - k.a); }
                if (l3A > 0.001 && inside(s, l3Rect)) { half4 k = l3.eval(s) * half(l3A); c = k.rgb + c * (1.0 - k.a); }
                return float3(c);
            }
""" + RimShader.CORE + """
            half4 main(float2 coord) {
                return half4(rim(coord - local, origin));    // the canvas is the host's
            }
        """
    }
}
