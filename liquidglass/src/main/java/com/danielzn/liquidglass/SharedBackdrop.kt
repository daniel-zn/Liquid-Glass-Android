package com.danielzn.liquidglass

import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.max

/**
 * One backdrop for all the glass controls on a glass panel (a control center of tiles, chips and
 * buttons): what is behind the panel plus the panel's own material, recorded once per panel and
 * rendered once into a GPU layer, which every control on it then samples. Without it each control
 * records (and the GPU rasterizes) its own copy of the window under it: a dozen of them per change.
 * Controls on the panel don't refract each other: glass right on glass is one piece of it.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal object SharedBackdrop {

    /** Off: every control records its own backdrop, as before (measuring). */
    @JvmField @Volatile var enabled = true

    class Entry(val node: RenderNode) {
        /** Of the node's pixels to the source's; the finest any control on the panel asked for. */
        var scale = 0f
        val snapshot = SourceSnapshot()

        /** The panel's material in [node]: a panel that moves takes it along without a new recording. */
        val material = RenderNode("LiquidGlassPanel").apply { clipToBounds = false }
        val contents = Contents()
        var panel: WeakReference<Drawable>? = null
        var underlay: WeakReference<BackdropUnderlay>? = null
        var underlayV = 0
        var drawnAt = 0L
        var w = -1
        var h = -1
    }

    private val entries = WeakHashMap<View, WeakHashMap<View, Entry>>()
    private val offset = IntArray(2)
    private val area = Rect()
    private val capture = BackdropCapture()

    /** The glass panel [glass] sits on (its nearest ancestor below [source] with glass as its background). */
    fun anchorFor(glass: View, source: View): View? {
        if (!enabled) return null
        var p = glass.parent
        while (p is View && p !== source) {
            if (p.background is GlassSurface) return p
            p = p.parent
        }
        return null
    }

    /**
     * The panel's shared backdrop, at [scale] or finer (node coordinates = source pixels × [Entry.scale]),
     * re-recorded only when what it depends on changed; the GPU layer re-renders on its own when referenced
     * views change. [asked] by several controls in one frame, it is re-recorded once. While the panel slides or fades
     * its controls ask in every frame, just because they moved: then it has to be [stale].
     */
    fun get(source: View, anchor: View, underlay: BackdropUnderlay?, asked: Boolean, stale: Boolean, scale: Float): Entry {
        val e = entries.getOrPut(source) { WeakHashMap() }.getOrPut(anchor) {
            Entry(RenderNode("LiquidGlassSharedBackdrop").apply { setUseCompositingLayer(true, null) })
        }
        val sized = e.node.hasDisplayList() && e.w == source.width && e.h == source.height && e.scale >= scale &&
            e.material.width == anchor.width && e.material.height == anchor.height
        BackdropCapture.offset(anchor, source, offset)
        e.material.setPosition(offset[0], offset[1], offset[0] + anchor.width, offset[1] + anchor.height)
        area.set(0, 0, source.width, source.height)
        val views = e.snapshot.update(source, anchor, area)
        val panel = anchor.background
        val uv = underlay?.underlayVersion ?: 0
        val moving = anchor.translationX != 0f || anchor.translationY != 0f || anchor.alpha < 1f
        val now = source.drawingTime
        val again = (if (moving) stale else asked) && (now == 0L || e.drawnAt != now)
        if (sized && !views && !again && e.panel?.get() === panel && e.underlay?.get() === underlay && e.underlayV == uv) return e
        e.panel = WeakReference(panel)
        e.underlay = underlay?.let { WeakReference(it) }
        e.underlayV = uv
        e.drawnAt = now
        e.w = source.width
        e.h = source.height
        e.scale = max(e.scale, scale)
        val nw = ceil(source.width * e.scale).toInt().coerceAtLeast(1)
        val nh = ceil(source.height * e.scale).toInt().coerceAtLeast(1)
        e.node.setPosition(0, 0, nw, nh)
        GlassStats.sharedRecords++
        e.node.record(nw, nh) { c ->
            c.scale(e.scale, e.scale)
            // Everything behind the panel (the panel's branch left out) ...
            capture.draw(c, source, anchor, underlay, area, e.contents)
            // ... and the panel's own material over it, without its controls.
            if (panel != null) {
                e.material.record(anchor.width, anchor.height) { panel.draw(it) }
                c.drawRenderNode(e.material)
                (panel as? GlassSurface)?.recording?.let { e.contents.refersTo(it) }
            }
        }
        return e
    }
}
