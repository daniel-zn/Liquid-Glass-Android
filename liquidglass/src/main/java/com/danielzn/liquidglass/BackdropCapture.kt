/**
 * 背景捕获：把背景来源视图画进给定画布，并把玻璃自身排除掉
 *
 * 直接 `source.draw(canvas)` 只在玻璃是 source 的**直接子级**时安全。
 * source 是更高层级的祖先时，source → 玻璃 这条路径上的中间容器有两个问题：
 *
 * 1. **录制重入**：中间容器的 RenderNode 此刻正在 beginRecording 里（玻璃的
 *    onDraw 就发生在它的录制过程中），而硬件画布上 dispatchDraw → drawChild
 *    走的是 updateDisplayListIfDirty，会对同一个节点再次 beginRecording，
 *    抛 IllegalStateException 直接崩溃。
 * 2. **引用成环**：drawChild 记录的是中间容器 RenderNode 的**引用**而不是像素，
 *    而这个节点又引用着玻璃自己的节点，于是形成
 *    玻璃 → 背景 → 中间容器 → 玻璃 的环，光栅化时无限递归。
 *
 * 所以路径上的每一层都改用公开的 [View.draw]：这条路不碰该 View 自己的
 * RenderNode（既不重入也不成环），dispatchDraw 实时执行，被临时置为 INVISIBLE
 * 的下一层会被跳过。每层的定位取屏幕坐标差，各级滚动与平移自动带上。
 *
 * 每一层只画排在玻璃（或它所在分支）之前的子级：之后的在玻璃前面，本来就不该出现在玻璃里。
 * 已知取舍（只影响 source 是跨层级祖先的情况）：路径上的容器带缩放/旋转/透明度时，
 * 这些变换不会作用到它的内容上。
 *
 * **What a recording refers to.** Drawing a child on a hardware canvas records a reference to its node, so what that
 * child draws later shows without another recording. That has limits, all of them in [BackdropCapture.draw]:
 * - only views that the window draws as well: it is the window that keeps their nodes up to date, and an old node
 *   may hold views that have long been moved elsewhere;
 * - of glass only what comes before this one in the view tree, or the references would form a circle, and HWUI
 *   would follow it until its stack overflows;
 * - of that only so much that a frame stays affordable ([Contents.paths]).
 * Glass beyond the last two is copied without its effect: same place, same content, no refraction of its own.
 */
package com.danielzn.liquidglass

import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

internal class BackdropCapture {

    companion object {
        /** 进行中的采样层数（只在主线程改）。> 0 说明当前绘制发生在某块玻璃的采样里 */
        private var depth = 0

        /** Whether what is being drawn now is some glass's backdrop. */
        val isRecording: Boolean get() = depth > 0

        /** Whether what is being drawn now is the backdrop of glass that is itself part of a backdrop. */
        val isNested: Boolean get() = depth > 1

        private val sourceLocation = IntArray(2)

        /**
         * Where [glass] lies over [source], in pixels, into [out]. The glass's own scale (a press, a focus
         * animation) is left out: it grows the drawn backdrop about the pivot along with the glass, and the
         * recording stays the same all the way through the animation.
         */
        fun offset(glass: View, source: View, out: IntArray) {
            glass.getLocationOnScreen(out)
            source.getLocationOnScreen(sourceLocation)
            out[0] = GlassGeometry.unscaledOrigin(out[0], glass.scaleX, glass.pivotX) - sourceLocation[0]
            out[1] = GlassGeometry.unscaledOrigin(out[1], glass.scaleY, glass.pivotY) - sourceLocation[1]
        }

        /**
         * Whether the glass in [source], which doesn't contain [glass], has to be left out of its backdrop: it comes
         * after [glass] and may record that itself, or the window doesn't draw [source] and keep its glass up to date.
         */
        fun isPlain(source: View, glass: View): Boolean = !isDrawn(source) || isAfter(source, glass)

        /** Whether the window draws [view]. */
        fun isDrawn(view: View): Boolean {
            if (!view.isShown) return false
            var v = view
            while (true) {
                val parent = v.parent as? ViewGroup ?: return true
                if (isLeftOut(parent, v)) return false
                v = parent
            }
        }

        /**
         * Whether the framework doesn't draw [child], visible as it may be, because it lies outside of [parent]. It
         * does draw one that only touches the edge: quickReject allows a pixel for antialiasing.
         */
        fun isLeftOut(parent: ViewGroup, child: View): Boolean {
            val inset = parent.clipToPadding
            return isOutside(
                parent, child, (if (inset) parent.paddingLeft else 0) - 1, (if (inset) parent.paddingTop else 0) - 1,
                parent.width + 1 - if (inset) parent.paddingRight else 0, parent.height + 1 - if (inset) parent.paddingBottom else 0
            )
        }

        /** Whether the framework doesn't draw [child] when only this part of [parent] is to be drawn. */
        fun isOutside(parent: ViewGroup, child: View, left: Int, top: Int, right: Int, bottom: Int): Boolean {
            val x = child.left - parent.scrollX
            val y = child.top - parent.scrollY
            return (x >= right || x + child.width <= left || y >= bottom || y + child.height <= top || child.width == 0 || child.height == 0) &&
                parent.clipChildren && child.matrix.isIdentity
        }

        /** Whether [source] comes after [glass] in their view tree. */
        private fun isAfter(source: View, glass: View): Boolean {
            var a: View = source
            var b: View = glass
            var da = level(a)
            var db = level(b)
            if (da > db && ancestor(a, da - db) === b) return true
            while (da > db) { a = a.parent as View; da-- }
            while (db > da) { b = b.parent as View; db-- }
            while (a.parent !== b.parent) {
                a = a.parent as? View ?: return false
                b = b.parent as? View ?: return false
            }
            val parent = a.parent as? ViewGroup ?: return false
            return parent.indexOfChild(a) > parent.indexOfChild(b)
        }

        private fun level(view: View): Int {
            var n = 0
            var p = view.parent
            while (p is View) { n++; p = p.parent }
            return n
        }

        private fun ancestor(view: View, up: Int): View {
            var v = view
            repeat(up) { v = v.parent as View }
            return v
        }

        /** The glass that [view] itself draws, also within container drawables (a selector, layers, an inset). */
        private fun eachGlass(view: View, action: (GlassSurface) -> Unit) {
            if (view is GlassSurface) action(view)
            if (view is ScrollEdgeBlurView) action(view.surface)
            view.background?.let { eachGlass(it, action) }
            view.foreground?.let { eachGlass(it, action) }
        }

        private fun eachGlass(d: Drawable, action: (GlassSurface) -> Unit) {
            when (d) {
                is GlassSurface -> action(d)
                is LayerDrawable -> for (i in 0 until d.numberOfLayers) d.getDrawable(i)?.let { eachGlass(it, action) }
                is DrawableContainer -> d.current?.let { eachGlass(it, action) }
                is DrawableWrapper -> d.drawable?.let { eachGlass(it, action) }
            }
        }

        private fun isGlass(view: View): Boolean {
            var found = false
            eachGlass(view) { found = true }
            return found
        }

        fun holdsGlass(view: View): Boolean {
            if (isGlass(view)) return true
            if (view is ViewGroup) for (i in 0 until view.childCount) if (holdsGlass(view.getChildAt(i))) return true
            return false
        }

        /** The recordings that referring to [view] leads to, [into] the list; false if some of its glass wasn't drawn yet. */
        fun collect(view: View, into: ArrayList<Contents>): Boolean {
            if (view.visibility != View.VISIBLE) return true
            var all = true
            eachGlass(view) { glass ->
                val recording = glass.recording
                if (recording != null) into.add(recording) else all = false
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                if (!isLeftOut(view, child) && !collect(child, into)) all = false
            }
            return all
        }

        /**
         * Views hidden by the recordings in progress, innermost last. One stack for all of them: a recording
         * restores what lies above the size it found, so one started inside another (a glass drawn by this
         * recording samples too, possibly through the same BackdropCapture) cannot undo its caller's.
         */
        private val hidden = ArrayList<View>()

        /** Only what is VISIBLE is hidden, so VISIBLE is always the state to restore. */
        @RequiresApi(Build.VERSION_CODES.Q)
        private fun hide(view: View) {
            if (view.visibility != View.VISIBLE) return
            // setTransitionVisibility 只改可见性标志、不触发 invalidate
            view.setTransitionVisibility(View.INVISIBLE)
            hidden.add(view)
        }

        @RequiresApi(Build.VERSION_CODES.Q)
        private fun restore(size: Int) {
            while (hidden.size > size) hidden.removeAt(hidden.size - 1).setTransitionVisibility(View.VISIBLE)
        }
    }

    // 复用，避免每帧分配
    private val location = IntArray(2)

    /**
     * 把 [source] 的内容画进 [canvas]，跳过 [glass]
     *
     * [underlay] (screen space) is drawn first, under the source's content. SurfaceViews are
     * never recorded: in a view tree a SurfaceView is only a transparent hole (it would erase
     * the underlay), and drawing its RenderNode a second time, at another position, feeds its
     * position listener a wrong frame (the real surface could jump).
     *
     * @param canvas 画布原点需已对齐 [source] 左上角
     * @param area the part of [source] that is recorded, null for all that [canvas] shows
     * @param contents of the recording [canvas] makes; null when it draws pixels, where nothing is referred to
     * @param noGlass leave out all other glass
     */
    fun draw(
        canvas: Canvas, source: View, glass: View, underlay: BackdropUnderlay? = null,
        area: Rect? = null, contents: Contents? = null, noGlass: Boolean = false
    ) {
        contents?.clear()
        if (underlay != null) {
            source.getLocationOnScreen(location)
            val save = canvas.save()
            canvas.translate(-location[0].toFloat(), -location[1].toFloat())
            try {
                underlay.drawUnderlay(canvas)
            } catch (e: IllegalArgumentException) {
                if (canvas.isHardwareAccelerated) throw e  // else a picture that only the GPU can read
            } finally {
                canvas.restoreToCount(save)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            drawLevel(canvas, source, glass, area?.let { Rect(it) }, contents, noGlass)
        } else {
            // Nothing can be hidden here without a layout pass; the glass skips itself on a software canvas
            val save = canvas.save()
            canvas.translate(-source.scrollX.toFloat(), -source.scrollY.toFloat())
            drawItself(canvas, source)
            canvas.restoreToCount(save)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun drawLevel(canvas: Canvas, host: View, glass: View, area: Rect?, contents: Contents?, noGlass: Boolean) {
        // 这一层要跳过的直接子级：玻璃本身，或玻璃所在的那条分支。
        // host 不是玻璃的祖先（同级/跨层级/跨 window 的背景来源）时为 null，
        // 这种情况没有重入风险，整棵照常画。
        val branch = childOnPathTo(host, glass)
        drawContent(canvas, host, branch, noGlass || (branch == null && isPlain(host, glass)), area, contents, listed = true)
        if (branch == null || branch === glass) return

        // 分支刚才被跳过了，这里单独补画（坐标取屏幕差，自带滚动/平移）
        host.getLocationOnScreen(location)
        var dx = -location[0]
        var dy = -location[1]
        branch.getLocationOnScreen(location)
        dx += location[0]
        dy += location[1]
        val clip = (host as? ViewGroup)?.clipChildren != false

        val save = canvas.save()
        if (clip) canvas.clipRect(0f, 0f, host.width.toFloat(), host.height.toFloat())
        canvas.translate(dx.toFloat(), dy.toFloat())
        area?.offset(-dx, -dy)
        if (clip) canvas.clipRect(0f, 0f, branch.width.toFloat(), branch.height.toFloat())
        drawLevel(canvas, branch, glass, area, contents, noGlass)
        canvas.restoreToCount(save)
    }

    /**
     * Copies [host] with the children before [until] (what follows is in front of the glass), or all of them if
     * that is null. Its children are referred to; from the first one on that must do without its glass ([plain]:
     * every one that holds some, else as many as the budget demands, the most expensive first) they are copied
     * one by one, in their order. [listed]: which children it has in [area] is in the [SourceSnapshot].
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun drawContent(
        canvas: Canvas, host: View, until: View?, plain: Boolean, area: Rect?, contents: Contents?, listed: Boolean
    ) {
        val group = host as? ViewGroup
        val end = if (group == null) 0 else if (until != null) group.indexOfChild(until) else group.childCount
        val save = canvas.save()
        // 公开的 View.draw(Canvas) 不带滚动偏移（框架是在 updateDisplayListIfDirty
        // 里补的），这里补上，否则滚动容器作为背景来源时内容会整体错位
        canvas.translate(-host.scrollX.toFloat(), -host.scrollY.toFloat())
        // Nothing of a view with glass can be drawn without that glass but its children: a background sits in a
        // node of its own, which the view fills again whenever it draws, for everyone who refers to it
        val muted = plain && isGlass(host)
        val without = if (group == null) null else withoutGlass(canvas, area, group, end, plain, contents)
        var from = if (muted) 0 else without?.indexOf(true) ?: -1
        if (from < 0) from = end
        if (contents != null) {
            if (!muted && (plain || !listed || !host.willNotDraw())) contents.copies(host)
            else if (group != null && (muted || from < end)) contents.copiesChildren(group)
            if (!plain && !listed) eachGlass(host) { glass -> glass.recording?.let { contents.refersTo(it) } }
        }
        if (!muted) {
            val restoreTo = hidden.size
            if (group != null) for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (i >= from || child is SurfaceView || isOutside(canvas, area, group, child)) hide(child)
            }
            try {
                drawItself(canvas, host)
            } finally {
                restore(restoreTo)
            }
        }
        if (group != null) for (i in from until end) copyChild(canvas, area, group, group.getChildAt(i), without!![i], contents)
        canvas.restoreToCount(save)
    }

    private fun drawItself(canvas: Canvas, view: View) {
        depth++
        try {
            view.draw(canvas)
        } finally {
            depth--
        }
    }

    /**
     * Which of the first [end] children of [group] have to be drawn without their glass. Notes in [contents] what
     * those before the first of them refer to; the others are copied, which notes it view by view.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun withoutGlass(
        canvas: Canvas, area: Rect?, group: ViewGroup, end: Int, plain: Boolean, contents: Contents?
    ): BooleanArray {
        if (plain) return BooleanArray(end) { holdsGlass(group.getChildAt(it)) }
        val without = BooleanArray(end)
        if (contents == null) return without
        val found = arrayOfNulls<List<Contents>>(end)
        val paths = IntArray(end)
        var sum = contents.paths
        for (i in 0 until end) {
            val child = group.getChildAt(i)
            if (child.visibility != View.VISIBLE || isOutside(canvas, area, group, child)) continue
            val glass = ArrayList<Contents>().also { collect(child, it) }
            found[i] = glass
            paths[i] = glass.sumOf { it.pathsNow() }
            sum += paths[i]
        }
        var from = end
        while (sum > Contents.most) {
            var most = 0
            for (i in 1 until end) if (paths[i] >= paths[most]) most = i
            if (paths[most] == 0) break
            without[most] = true
            sum -= paths[most]
            paths[most] = 0
            found[most]?.let { contents.leavesOut(group.getChildAt(most), it) }
            from = minOf(from, most)
        }
        for (i in 0 until from) found[i]?.let { contents.refersTo(group.getChildAt(i), it) }
        return without
    }

    /** Whether [child] isn't drawn, or can't be seen in [area] or, if that is null, on [canvas]. */
    @Suppress("DEPRECATION")  // the shorter quickReject is from API 30
    private fun isOutside(canvas: Canvas, area: Rect?, parent: ViewGroup, child: View) = isLeftOut(parent, child) ||
        if (area != null) isOutside(parent, child, area.left, area.top, area.right, area.bottom)
        else parent.clipChildren && child.matrix.isIdentity &&
            canvas.quickReject(child.left.toFloat(), child.top.toFloat(), child.right.toFloat(), child.bottom.toFloat(), Canvas.EdgeType.AA)

    /** Draws [child] where the framework would. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun copyChild(canvas: Canvas, area: Rect?, parent: ViewGroup, child: View, plain: Boolean, contents: Contents?) {
        if (child.visibility != View.VISIBLE || child is SurfaceView || child.alpha == 0f || isOutside(canvas, area, parent, child)) return
        val w = child.width.toFloat()
        val h = child.height.toFloat()
        val save = canvas.save()
        canvas.translate(child.left.toFloat(), child.top.toFloat())
        canvas.concat(child.matrix)
        if (child.alpha < 1f) canvas.saveLayerAlpha(0f, 0f, w, h, (child.alpha * 255).roundToInt())
        if (parent.clipChildren) canvas.clipRect(0f, 0f, w, h)
        drawContent(canvas, child, null, plain, null, contents, listed = false)
        canvas.restoreToCount(save)
    }

    /**
     * [host] 的直接子级里通往 [descendant] 的那一个；
     * [host] 不是 [descendant] 的祖先时返回 null
     */
    private fun childOnPathTo(host: View, descendant: View): View? {
        var child: View = descendant
        var p = descendant.parent
        while (p is View) {
            if (p === host) return child
            child = p
            p = p.parent
        }
        return null
    }
}
