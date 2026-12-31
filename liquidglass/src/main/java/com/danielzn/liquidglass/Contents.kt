package com.danielzn.liquidglass

import android.view.View
import android.view.ViewGroup

/**
 * What a backdrop recording is made of. It *refers* to most views, and HWUI shows them in it as they are now. The
 * source itself and what [BackdropCapture] draws without its glass are *copied* into it as they were.
 */
internal class Contents {
    private val copied = ArrayList<View>()
    private val muted = ArrayList<ViewGroup>()
    private var mutedChildren = 0
    private val glass = ArrayList<Contents>()
    private var pathsThen = 1

    /**
     * How often a frame goes through this recording's glass, itself included: once for every way that leads
     * there from here. Glass over glass doubles it each time, so 24 overlapping panes took seconds a frame.
     */
    var paths = 1
        private set

    /**
     * Whether it has to be made again: something copied is about to be drawn anew, or the glass it refers to
     * refers to so much more by now that this one is over the limit.
     */
    fun changed(): Boolean {
        for (i in copied.indices) if (copied[i].isDirty) return true
        if (muted.size > 0 && childrenOfMuted() != mutedChildren) return true
        var n = 1
        for (i in glass.indices) n = (n + glass[i].paths).coerceAtMost(1 shl 20)
        paths = n
        return n > most && n > pathsThen
    }

    fun clear() {
        copied.clear()
        muted.clear()
        glass.clear()
        paths = 1
        pathsThen = 1
    }

    /** [view] was drawn into it. */
    fun copies(view: View) {
        copied.add(view)
    }

    /** Only the children of [view] were drawn into it, one by one. */
    fun copiesChildren(view: ViewGroup) {
        muted.add(view)
        mutedChildren = childrenOfMuted()
    }

    fun refersTo(other: Contents) {
        glass.add(other)
        paths += other.paths
        pathsThen = paths
    }

    /** For glass that shows a recording it shares with others: what goes for that one goes for this. */
    fun share(other: Contents) {
        clear()
        copied.addAll(other.copied)
        muted.addAll(other.muted)
        mutedChildren = other.mutedChildren
        glass.addAll(other.glass)
        paths = other.paths
        pathsThen = other.pathsThen
    }

    // Drawing them would clear their dirty flag, which nothing else might do; this sees what matters of them
    private fun childrenOfMuted(): Int {
        var n = 1
        for (group in muted) for (i in 0 until group.childCount) {
            val v = group.getChildAt(i)
            n = n * 31 + System.identityHashCode(v)
            n = n * 31 + v.visibility
            n = n * 31 + v.width
            n = n * 31 + v.height
            n = n * 31 + v.alpha.toRawBits()
            n = n * 31 + v.matrix.hashCode()
            n = n * 31 + v.left
            n = n * 31 + v.top
        }
        return n
    }

    companion object {
        /** The most [paths] by choice. Five panes, each over all the others, are still shown exactly. */
        @JvmField var most = 32
    }
}

/** The recording that this glass is drawn with now, null if with none. */
internal val GlassSurface.recording: Contents?
    get() = when (this) {
        is LiquidGlassView -> recording
        is LiquidGlassDrawable -> recording
        is ScrollEdgeBlurView.Surface -> recording
        else -> null
    }
