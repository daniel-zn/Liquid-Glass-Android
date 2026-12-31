package com.danielzn.liquidglass

import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import kotlin.math.ceil

/**
 * A GPU recording of what is behind a piece of glass, made again only when something it depends on changed:
 * where the glass is over its source, its size, which views the source draws behind it, the underlay's
 * picture, or a request of the glass ([GlassSurface.glassBackdropVersion]). What those views themselves draw
 * is not among them: the recording refers to them and HWUI renders it again by itself.
 *
 * Presses, moving light and other changes of the glass alone go into the effect on [node], so then neither the
 * backdrop nor, when it is scaled down, its blur is rendered again.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal class BackdropNode {

    /** The backdrop at full size, its origin `margin` pixels outside the glass. The owner sets its effect. */
    val node = RenderNode("LiquidGlassBackdrop")

    /**
     * What is seen: [node] with its effect. Glass in front of this one shows it, too, each cut off elsewhere, and
     * HWUI would run the effect again for every one of them; as a layer it is rendered once. Else it is none, which
     * saves the memory.
     */
    private val layer = RenderNode("LiquidGlass")
    private var layerOutset = -1

    /** The backdrop scaled down and blurred there; [node] draws it scaled back up. */
    private val blurNode = RenderNode("LiquidGlassBackdropBlur")
    private var blurRadius = Float.NaN

    /** Where the glass starts, in source pixels (after [locate]). */
    val offset = IntArray(2)

    private val snapshot = SourceSnapshot()
    private val area = Rect()  // what is recorded, in pixels of the source
    val contents = Contents().apply { onSeen = { setLayer() } }
    private var stale = false
    private var wasStale = false  // before the recording under way
    private var recorded = false
    private val lastOffset = IntArray(2)
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastMargin = 0
    private var lastScale = 0f
    private var lastUnderlay: BackdropUnderlay? = null
    private var lastUnderlayVersion = 0
    private var lastVersion = 0
    private var lastSource: View? = null
    private var asked = false  // the glass itself asked for the recording under way
    private val capture = BackdropCapture()

    /** Whether [source] now draws something else behind [glass] than in the last recording. Asked before every frame. */
    fun sourceChanged(source: View, glass: View): Boolean {
        if (!recorded || source !== lastSource) return false
        if (contents.changed()) stale = true
        return stale || contents.isUnsure || snapshot.differs(source, glass)
    }

    fun locate(hostView: View, source: View, x: Int, y: Int) {
        BackdropCapture.offset(hostView, source, offset)
        offset[0] += x
        offset[1] += y
    }

    /**
     * Brings the recording up to date for [width] x [height] pixels of glass at [offset] plus [margin] all
     * around. With [scale] < 1 it is made at that scale and blurred by [blur] (in full size pixels) there.
     * [other]: of another node that the same glass draws, too.
     */
    fun update(
        hostView: View, surface: GlassSurface, source: View,
        width: Int, height: Int, margin: Int, scale: Float, blur: Float, other: Contents? = null
    ) {
        if (scale < 1f) setBlur(blur * scale)
        val underlay = surface.glassUnderlay
        val underlayVersion = underlay?.underlayVersion ?: 0
        val version = surface.glassBackdropVersion
        // HWUI empties the nodes of what is not in the picture for a frame (hidden, a selector's other state)
        val there = recorded && node.hasDisplayList() && (scale >= 1f || blurNode.hasDisplayList())
        if (contents.settle()) stale = true
        val counts = Contents.counts
        if (!there) Contents.glassCameOrWent()
        asked = version != lastVersion || stale
        val w = width + 2 * margin
        val h = height + 2 * margin
        val sw = ceil(w * scale).toInt().coerceAtLeast(1)
        val sh = ceil(h * scale).toInt().coerceAtLeast(1)
        val panel = SharedBackdrop.anchorFor(hostView, source)
        if (panel != null) {
            area.set(0, 0, source.width, source.height)  // a change anywhere in it changes what is shared
        } else {
            area.set(0, 0, (sw / scale).toInt(), (sh / scale).toInt())
            area.offset(offset[0] - margin, offset[1] - margin)
        }
        val views = snapshot.update(source, hostView, area)
        if (there && !views && !asked && source === lastSource &&
            offset[0] == lastOffset[0] && offset[1] == lastOffset[1] &&
            width == lastWidth && height == lastHeight && margin == lastMargin && scale == lastScale &&
            underlay === lastUnderlay && underlayVersion == lastUnderlayVersion
        ) return
        recorded = true
        wasStale = stale
        stale = false
        val paths = contents.paths
        lastSource = source
        lastOffset[0] = offset[0]
        lastOffset[1] = offset[1]
        lastWidth = width
        lastHeight = height
        lastMargin = margin
        lastScale = scale
        lastUnderlay = underlay
        lastUnderlayVersion = underlayVersion
        lastVersion = version

        if (scale < 1f) {
            blurNode.setPosition(0, 0, sw, sh)
            blurNode.record(sw, sh) {
                it.scale(scale, scale)
                drawBackdrop(it, hostView, surface, source, panel, margin, scale)
            }
            node.record(w, h) {
                it.scale(1f / scale, 1f / scale)
                it.drawRenderNode(blurNode)
            }
        } else {
            node.record(w, h) { drawBackdrop(it, hostView, surface, source, panel, margin, scale) }
        }
        if (other != null) contents.refersTo(other)
        contents.made(paths)
        // Glass in front counts before a frame. This is known only now, and might have been the last one for a while
        if (!there || Contents.counts != counts && contents.isSeen) hostView.postInvalidateOnAnimation()
    }

    /**
     * Draws the glass at [x], [y], as large as it was given to [update]. [outset]: how far around it the effect has to
     * be able to sample (a RuntimeShader only reads what lies within its output).
     */
    fun draw(canvas: Canvas, x: Int, y: Int, outset: Int = 0) {
        val w = lastWidth + 2 * outset
        val h = lastHeight + 2 * outset
        val at = outset - lastMargin
        node.setPosition(at, at, at + lastWidth + 2 * lastMargin, at + lastHeight + 2 * lastMargin)
        if (!layer.hasDisplayList() || layer.width != w || layer.height != h || outset != layerOutset) {
            layerOutset = outset
            setLayer()
            layer.setPosition(0, 0, w, h)
            layer.record(w, h) { it.drawRenderNode(node) }
        }
        layer.setPosition(x - outset, y - outset, x - outset + w, y - outset + h)
        canvas.drawRenderNode(layer)
    }

    private fun setLayer() {
        layer.setUseCompositingLayer(layerOutset > 0 || contents.isSeen, null)
    }

    private fun setBlur(radius: Float) {
        if (radius == blurRadius) return
        blurRadius = radius
        blurNode.setRenderEffect(blurEffect(radius))
    }

    private var nodeBlur = 0f

    /** For an owner that sets no effect on [node] itself: blurs it by [radius] at full size, 0 for not at all. */
    fun setNodeBlur(radius: Float) {
        if (radius == nodeBlur) return
        nodeBlur = radius
        node.setRenderEffect(blurEffect(radius))
    }

    private fun blurEffect(radius: Float): RenderEffect? =
        if (radius > 0.01f) RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP) else null

    /** The shared backdrop of the [panel] that [hostView] is a control on, else a capture of its own. */
    private fun drawBackdrop(canvas: Canvas, hostView: View, surface: GlassSurface, source: View, panel: View?, margin: Int, scale: Float) {
        canvas.translate((margin - offset[0]).toFloat(), (margin - offset[1]).toFloat())
        if (panel != null) {
            val shared = SharedBackdrop.get(source, panel, surface.glassUnderlay, asked, wasStale, if (scale < 1f) scale else 0.5f)
            contents.share(shared.contents)
            canvas.scale(1f / shared.scale, 1f / shared.scale)
            canvas.drawRenderNode(shared.node)
            return
        }
        GlassStats.lensRecords++
        surface.glassCapturing = true
        // 硬件画布上父视图绘制子视图不走 View.draw，glassCapturing 拦不住
        // 自己；跳过自身、以及跨层级祖先的重入/成环处理都在 BackdropCapture 里
        try {
            capture.draw(canvas, source, hostView, surface.glassUnderlay, area, contents)
        } finally {
            surface.glassCapturing = false
        }
    }

    fun release() {
        recorded = false
        lastSource = null
        lastUnderlay = null
        snapshot.clear()
        contents.clear()
        stale = false
        layer.discardDisplayList()
        node.discardDisplayList()
        blurNode.discardDisplayList()
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
internal inline fun RenderNode.record(width: Int, height: Int, block: (Canvas) -> Unit) {
    val canvas = beginRecording(width, height)
    try {
        block(canvas)
    } finally {
        endRecording()
    }
}
