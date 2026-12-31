package com.danielzn.liquidglass

import android.view.View
import android.view.ViewTreeObserver

/**
 * Redraws glass when what it shows changed without the glass being told: [changed] is asked before every frame of
 * its window. This is more than a stale picture: a recording that is still made for an old order of the views can
 * refer to glass that by now records this one, and HWUI follows such a circle until its stack overflows.
 *
 * Asked for once per change. Glass scrolled out of its container isn't drawn at all, and asking again at every frame
 * would keep the window drawing for ever; once is enough to be drawn when it is back.
 */
internal class RedrawWatch(
    private val changed: (View) -> Boolean,
    private val redraw: () -> Unit
) : ViewTreeObserver.OnPreDrawListener {

    private var view: View? = null
    private var asked = false

    /** From when [v] is attached to its window until it is detached. */
    fun start(v: View) {
        stop()
        view = v
        v.viewTreeObserver.addOnPreDrawListener(this)
    }

    fun stop() {
        view?.viewTreeObserver?.removeOnPreDrawListener(this)
        view = null
        asked = false
    }

    fun onDrawn() {
        asked = false
    }

    override fun onPreDraw(): Boolean {
        val v = view ?: return true
        if (!asked && changed(v) && v.isShown) {  // a change is noted while it is hidden, too
            asked = true
            redraw()
        }
        return true
    }
}
