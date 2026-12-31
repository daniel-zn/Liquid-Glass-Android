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
 * Controls on the panel don't refract each other (glass never refracts glass), which this keeps.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal object SharedBackdrop {

    /** Off: every control records its own backdrop, as before (measuring). */
    @JvmField @Volatile var enabled = true

    class Entry(val node: RenderNode) {
        /** Of the node's pixels to the source's; the finest any control on the panel asked for. */
        var scale = 0f
        val snapshot = SourceSnapshot()
        val views = SourceSnapshot(places = false)
        val contents = Contents()
        var panel: WeakReference<Drawable>? = null
        var underlay: WeakReference<BackdropUnderlay>? = null
        var underlayV = 0
        var drawnAt = 0L
        val offset = IntArray(2)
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
     * views change. [asked] by several controls in one frame, it is re-recorded once. [stale]: also while the panel moves.
     */
    fun get(source: View, anchor: View, underlay: BackdropUnderlay?, asked: Boolean, stale: Boolean, scale: Float): Entry {
        val e = entries.getOrPut(source) { WeakHashMap() }.getOrPut(anchor) {
            Entry(RenderNode("LiquidGlassSharedBackdrop").apply { setUseCompositingLayer(true, null) })
        }
        val sized = e.node.hasDisplayList() && e.w == source.width && e.h == source.height && e.scale >= scale
        // The panel is sliding or fading in (or out): keep the last recording until it settles, instead of
        // recording it again on every frame of the motion. Its controls refract a picture a few pixels off.
        // Of other views it can't be kept: see RedrawWatch.
        val moving = anchor.translationX != 0f || anchor.translationY != 0f || anchor.alpha < 1f
        area.set(0, 0, source.width, source.height)
        val others = e.views.update(source, anchor, area)
        val panel = anchor.background
        if (moving && sized && !others && !stale && e.panel?.get() === panel) return e
        BackdropCapture.offset(anchor, source, offset)
        val uv = underlay?.underlayVersion ?: 0
        val views = e.snapshot.update(source, anchor, area)
        val now = source.drawingTime
        val again = asked && (now == 0L || e.drawnAt != now)
        if (sized && !views && !again && e.panel?.get() === panel && e.underlay?.get() === underlay && e.underlayV == uv &&
            e.offset[0] == offset[0] && e.offset[1] == offset[1]
        ) return e
        e.panel = WeakReference(panel)
        e.underlay = underlay?.let { WeakReference(it) }
        e.underlayV = uv
        e.drawnAt = now
        e.offset[0] = offset[0]
        e.offset[1] = offset[1]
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
                c.translate(e.offset[0].toFloat(), e.offset[1].toFloat())
                panel.draw(c)
                (panel as? GlassSurface)?.recording?.let { e.contents.refersTo(it) }
            }
        }
        return e
    }
}
