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

    private val views = ArrayList<View>()  // referred to; glass can come to them later
    private val without = ArrayList<View>()  // their glass would have been too much
    private val own = ArrayList<Contents>()
    private val glass = ArrayList<Contents>()  // in all of the views
    private val leftOut = ArrayList<Contents>()
    private var collectedAt = -1
    private var countedAt = -1
    private var pathsThen = 1

    /**
     * How often a frame goes through this recording's glass, itself included: once for every way that leads there
     * from here. HWUI renders glass only once ([BackdropNode.draw]), but walks to it every time, twice as often with
     * every pane over all the others: 24 of them took seconds a frame.
     */
    var paths = 1
        private set

    /** There is glass behind this one that wasn't drawn yet: it has to be drawn, too, to [settle] that. */
    var isUnsure = false
        private set

    private var seenBy = 0

    /** Whether other glass shows this one. */
    val isSeen get() = seenBy > 0

    /** Called when [isSeen] changed. */
    var onSeen: () -> Unit = {}

    private fun seen(by: Int) {
        val before = isSeen
        seenBy += by
        if (isSeen != before) onSeen()
    }

    /** Whether it has to be made again: something copied is about to be drawn anew, or its glass is [outOfBounds]. */
    fun changed(): Boolean {
        for (i in copied.indices) if (copied[i].isDirty) return true
        if (muted.size > 0 && childrenOfMuted() != mutedChildren) return true
        return outOfBounds()
    }

    /**
     * Whether the glass it refers to refers to so much more by now that this is too much, or to so much less that
     * nothing has to be left out any more.
     */
    private fun outOfBounds(): Boolean {
        if (countedAt != counts || isUnsure) count()
        val n = paths
        return if (n > most) n > pathsThen else leftOut.size > 0 && leftOut.sumPaths(n) <= most
    }

    /** [paths] as they are now: something behind this glass may have been recorded again since. */
    fun pathsNow(): Int {
        if (countedAt != counts) count()
        return paths
    }

    private fun count() {
        countedAt = counts  // first, so that this ends in any case
        if (collectedAt != glassCame || isUnsure) {
            collectedAt = glassCame
            for (i in glass.indices) glass[i].seen(-1)
            glass.clear()
            leftOut.clear()
            isUnsure = false
            for (i in views.indices) if (!BackdropCapture.collect(views[i], glass)) isUnsure = true
            for (i in glass.indices) glass[i].seen(1)
            for (i in without.indices) BackdropCapture.collect(without[i], leftOut)
        }
        paths = own.sumPaths(glass.sumPaths(1))
    }

    /** Asked when all that lies behind this glass has been drawn: whether its recording has to be made again. */
    fun settle(): Boolean {
        if (!isUnsure) return false
        val again = outOfBounds()
        isUnsure = false  // what has no recording now will not have one
        return again
    }

    private fun List<Contents>.sumPaths(start: Int): Int {
        var n = start
        for (i in indices) n = (n + get(i).pathsNow()).coerceAtMost(1 shl 20)
        return n
    }

    fun clear() {
        copied.clear()
        muted.clear()
        views.clear()
        without.clear()
        for (i in own.indices) own[i].seen(-1)
        for (i in glass.indices) glass[i].seen(-1)
        own.clear()
        glass.clear()
        leftOut.clear()
        paths = 1
        pathsThen = 1
        isUnsure = false
        collectedAt = glassCame
        countedAt = counts
    }

    /** It has been made again, [before] with this many [paths]: what refers to it has to count again. */
    fun made(before: Int) {
        if (paths != before) counts++
    }

    /** [view] was drawn into it. */
    fun copies(view: View) {
        copied.add(view)
    }

    /** The children of [view], but not itself, were drawn into it one by one. */
    fun copiesChildren(view: ViewGroup) {
        muted.add(view)
        mutedChildren = childrenOfMuted()
    }

    /** It refers to [view], in which there is now this much [glass]. */
    fun refersTo(view: View, glass: List<Contents>?) {
        views.add(view)
        if (glass == null) return
        this.glass.addAll(glass)
        for (i in glass.indices) glass[i].seen(1)
        paths = glass.sumPaths(paths)
        pathsThen = paths
    }

    fun refersTo(other: Contents) {
        own.add(other)
        other.seen(1)
        paths += other.pathsNow()
        pathsThen = paths
    }

    /** It would refer to [view] if there weren't too much [glass] in it. */
    fun leavesOut(view: View, glass: List<Contents>) {
        without.add(view)
        leftOut.addAll(glass)
    }

    /** For glass that shows a recording it shares with others: what goes for that one goes for this. */
    fun share(other: Contents) {
        clear()
        copied.addAll(other.copied)
        muted.addAll(other.muted)
        mutedChildren = other.mutedChildren
        views.addAll(other.views)
        without.addAll(other.without)
        own.addAll(other.own)
        glass.addAll(other.glass)
        for (i in own.indices) own[i].seen(1)
        for (i in glass.indices) glass[i].seen(1)
        leftOut.addAll(other.leftOut)
        paths = other.paths
        pathsThen = other.pathsThen
        collectedAt = other.collectedAt
        countedAt = other.countedAt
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
        /** The most [paths] by choice. Eight panes, each over all the others, are still shown exactly. */
        @JvmField var most = 128

        private var glassCame = 0

        /** Goes up whenever some glass may have other [paths] than noted. */
        var counts = 0
            private set

        /** Some glass was shown, hidden or drawn for the first time. */
        fun glassCameOrWent() {
            glassCame++
            counts++
        }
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
