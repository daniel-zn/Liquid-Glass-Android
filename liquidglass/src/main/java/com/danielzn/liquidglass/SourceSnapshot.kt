package com.danielzn.liquidglass

import android.graphics.Rect
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup

/**
 * What a recording of a backdrop source for one glass is made of, so that it is made again only when that
 * changes: at every level from the source down to the glass the size, the scroll position, and which children
 * are drawn in the recorded area. What the children themselves show is not part of it, the recording refers to them.
 */
internal class SourceSnapshot(private val places: Boolean = true) {
    private var then = IntArray(32)
    private var now = IntArray(32)
    private var size = 0
    private var last = -1
    private val area = Rect()
    private val sourceLocation = IntArray(2)
    private val hostLocation = IntArray(2)

    /** Takes a new snapshot of [area] (in pixels of [source]); whether it differs from the last one. */
    fun update(source: View, glass: View, area: Rect): Boolean {
        this.area.set(area)
        take(source, glass)
        var same = size == last
        var i = 0
        while (same && i < size) {
            same = now[i] == then[i]
            i++
        }
        if (same) return false
        val swap = then
        then = now
        now = swap
        last = size
        return true
    }

    /** Whether [update] would find a difference; does not take the new state as the last one. */
    fun differs(source: View, glass: View): Boolean {
        if (last < 0) return false
        take(source, glass)
        if (size != last) return true
        for (i in 0 until size) if (now[i] != then[i]) return true
        return false
    }

    fun clear() {
        last = -1
    }

    private fun take(source: View, glass: View) {
        size = 0
        source.getLocationOnScreen(sourceLocation)
        var branch: View = glass
        var host = glass.parent
        while (host is View && branch !== source) {
            // Levels between the glass and the source; above the source there is nothing of interest
            level(host, branch)
            branch = host
            if (host === source) return
            host = host.parent
        }
        // The glass is not inside the source: only the source itself counts, and whether its glass is drawn
        size = 0
        val plain = BackdropCapture.isPlain(source, glass)
        add(if (plain) 1 else 0)
        level(source, null)
        if (plain && source is ViewGroup) {
            for (i in 0 until source.childCount) add(if (BackdropCapture.holdsGlass(source.getChildAt(i))) 1 else 0)
        }
    }

    private fun level(host: View, branch: View?) {
        // Its background is in the recording, by reference: a former one would bring back what lay behind it then
        add(System.identityHashCode(host))
        add(System.identityHashCode(host.background))
        if (places) {
            add(host.width)
            add(host.height)
            add(host.scrollX)
            add(host.scrollY)
            if (branch != null) {
                add(branch.x.toRawBits())
                add(branch.y.toRawBits())
            }
        }
        if (host !is ViewGroup) return
        host.getLocationOnScreen(hostLocation)
        val left = area.left + sourceLocation[0] - hostLocation[0]
        val top = area.top + sourceLocation[1] - hostLocation[1]
        for (i in 0 until host.childCount) {
            val child = host.getChildAt(i)
            if (child === branch) return  // what follows is in front of the glass
            if (child.visibility != View.VISIBLE || child is SurfaceView || BackdropCapture.isLeftOut(host, child) ||
                BackdropCapture.isOutside(host, child, left, top, left + area.width(), top + area.height())
            ) continue
            add(System.identityHashCode(child))
        }
    }

    private fun add(value: Int) {
        if (size == now.size) now = now.copyOf(size * 2)
        if (then.size < now.size) then = then.copyOf(now.size)
        now[size++] = value
    }
}
