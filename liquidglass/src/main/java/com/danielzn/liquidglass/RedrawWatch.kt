package com.danielzn.liquidglass

import android.view.View
import android.view.ViewTreeObserver

/**
 * Redraws glass when what it shows changed without the glass being told: it moved, or [changed], which is asked before
 * every frame of its window. A window at rest has none, so this costs nothing then. This prevents more than a stale
 * picture: a recording that is still made for an old order of the views can refer to glass that by now records this
 * one, and HWUI follows such a circle until its stack overflows.
 *
 * Asked for once per change. A container may leave out some of its children, and in a window without hardware
 * acceleration, asking again at every frame would keep it drawing for ever. Once is enough to be drawn when it can be.
 */
internal class RedrawWatch(
    private val changed: (View) -> Boolean,
    private val redraw: () -> Unit
) : ViewTreeObserver.OnPreDrawListener {

    private var view: View? = null
    private var asked = false
    private var isDrawn: Boolean? = null
    private var source: View? = null
    private val then = IntArray(2)
    private val now = IntArray(2)

    /** From when [v] is attached to its window until it is detached. */
    fun start(v: View) {
        stop()
        view = v
        v.viewTreeObserver.addOnPreDrawListener(this)
    }

    fun stop() {
        view?.viewTreeObserver?.removeOnPreDrawListener(this)
        view = null
        source = null
        asked = false
        isDrawn = null
    }

    /** The glass is up to date, as long as it stays where it is over [source] (null: wherever it is). */
    fun onDrawn(source: View? = null) {
        asked = false
        this.source = source
        val v = view
        if (source != null && v != null) BackdropCapture.offset(v, source, then)
    }

    private fun moved(v: View): Boolean {
        BackdropCapture.offset(v, source ?: return false, now)
        return !now.contentEquals(then)
    }

    override fun onPreDraw(): Boolean {
        val v = view ?: return true
        val drawn = BackdropCapture.isDrawn(v)
        if (drawn != isDrawn) {
            if (isDrawn != null) {
                Contents.glassCameOrWent()
                v.postInvalidateOnAnimation()  // some of the glass in front may have been asked before this one
            }
            isDrawn = drawn
        }
        // Hidden glass is made anew when it is back. What was moved out of its container isn't, and the container's
        // display list may still refer to it. [changed] in any case, it notes what is only to be seen now
        if (v.isShown && (changed(v) || moved(v)) && !asked) {
            asked = true
            redraw()
        }
        return true
    }
}
