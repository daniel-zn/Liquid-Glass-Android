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
 * 已知取舍（只影响 source 是跨层级祖先的情况）：
 * - 路径上的容器带缩放/旋转/透明度时，这些变换不会作用到它的内容上；
 * - 玻璃所在的分支单独补画在最后，同层里排在它之后的兄弟视图会被它盖住。
 *
 * **嵌套采样只允许一层。** 采样时若录制区盖到了别的玻璃（邻居离得比采样外扩还近），
 * 硬件画布会顺手重录那块玻璃的显示列表，它的 onDraw 又去采样父容器、又画到自己的
 * 邻居……层数随互相靠近的玻璃数指数增长（15 块动态玻璃一帧要录上万次）。所以一旦
 * 发现自己已经处在别的玻璃的采样里，就把 host 下其余的玻璃一并藏掉：这一层录出来的
 * 邻居玻璃，其采样区里只剩背景，没有别的玻璃。玻璃本来就不该折射玻璃，视觉上无损。
 *
 * 只藏 host 的**直接子级**里的玻璃，不钻进中间容器：host 走的是公开的 [View.draw]，不会被
 * 记成"已刷新"；中间容器却会在录制中被顺带刷新——它因为里面玻璃的 invalidate 正等着
 * 刷新，框架刷新时跳过不可见的子级、把容器标成已刷新，被藏的玻璃挂着的那次重绘就丢了，
 * 之后它自己的 invalidate 也不再往上传，从此冻在旧的一帧（ChipGroup / ListGroup 里的
 * 玻璃都会这样）。而容器不脏时画的是它缓存的显示列表，藏里面的玻璃本来也不起作用。
 * 容器里的玻璃于是可能在嵌套里被重录一次，它自己的采样照样只藏它那个 host 的直接子级；
 * 采样路径上的祖先链由 [drawLevel] 逐层用公开 draw 画、把分支藏掉，不会成环。
 */
package com.danielzn.liquidglass

import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.annotation.RequiresApi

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
         * after [glass] and may record that itself, or [source] is hidden, so that nothing keeps its glass up to date.
         */
        fun isPlain(source: View, glass: View): Boolean = !source.isShown || isAfter(source, glass)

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

        private fun isGlass(view: View) =
            view is GlassSurface || view is ScrollEdgeBlurView || view.background is GlassSurface || glassOf(view).isNotEmpty()

        /** The glass that [view] itself draws, also within container drawables (a selector, layers, an inset). */
        private fun glassOf(view: View): List<GlassSurface> {
            val own = when (view) {
                is GlassSurface -> listOf(view)
                is ScrollEdgeBlurView -> listOf(view.surface)
                else -> emptyList()
            }
            return own + glassIn(view.background) + glassIn(view.foreground)
        }

        private fun glassIn(d: Drawable?): List<GlassSurface> = when (d) {
            null -> emptyList()
            is GlassSurface -> listOf(d)
            is LayerDrawable -> (0 until d.numberOfLayers).flatMap { glassIn(d.getDrawable(it)) }
            is DrawableContainer -> glassIn(d.current)
            is DrawableWrapper -> glassIn(d.drawable)
            else -> emptyList()
        }

        fun holdsGlass(view: View): Boolean {
            if (isGlass(view)) return true
            if (view is ViewGroup) for (i in 0 until view.childCount) if (holdsGlass(view.getChildAt(i))) return true
            return false
        }

        /**
         * Views hidden by the recordings in progress, innermost last. One stack for all of them: a recording
         * restores what lies above the size it found, so one started inside another (a glass drawn by this
         * recording samples too, possibly through the same BackdropCapture) cannot undo its caller's.
         */
        private val hidden = ArrayList<View>()

        /** Only what is VISIBLE is hidden, so VISIBLE is always the state to restore. */
        private fun hide(view: View) {
            if (view.visibility != View.VISIBLE || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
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
     * @param noGlass leave out other glass too, not only what is behind it seen through it
     */
    fun draw(canvas: Canvas, source: View, glass: View, underlay: BackdropUnderlay? = null, noGlass: Boolean = false) {
        if (noGlass) depth++
        try {
            record(canvas, source, glass, underlay)
        } finally {
            if (noGlass) depth--
        }
    }

    private fun record(canvas: Canvas, source: View, glass: View, underlay: BackdropUnderlay?) {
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
            drawLevel(canvas, source, glass)
        } else {
            // Nothing can be hidden here without a layout pass; the glass skips itself on a software canvas
            drawContent(canvas, source, glass, inFrontToo = false, plain = false)
        }
    }

    private fun drawLevel(canvas: Canvas, host: View, glass: View) {
        // 这一层要跳过的直接子级：玻璃本身，或玻璃所在的那条分支。
        // host 不是玻璃的祖先（同级/跨层级/跨 window 的背景来源）时为 null，
        // 这种情况没有重入风险，整棵照常画。
        val branch = childOnPathTo(host, glass)
        drawContent(canvas, host, branch ?: glass, inFrontToo = branch != null, plain = branch == null && isPlain(host, glass))
        if (branch == null || branch === glass) return

        // 分支刚才被跳过了，这里单独补画（坐标取屏幕差，自带滚动/平移）
        host.getLocationOnScreen(location)
        var dx = -location[0].toFloat()
        var dy = -location[1].toFloat()
        branch.getLocationOnScreen(location)
        dx += location[0]
        dy += location[1]
        val clip = (host as? ViewGroup)?.clipChildren != false

        val save = canvas.save()
        if (clip) canvas.clipRect(0f, 0f, host.width.toFloat(), host.height.toFloat())
        canvas.translate(dx, dy)
        if (clip) canvas.clipRect(0f, 0f, branch.width.toFloat(), branch.height.toFloat())
        drawLevel(canvas, branch, glass)
        canvas.restoreToCount(save)
    }

    /**
     * Draws [host] without [except]; with [inFrontToo], also without the children drawn after it (they
     * are in front of the glass, not behind it). That keeps a glass's backdrop to what is really behind it.
     * [plain]: a source that itself comes after the glass, or is hidden, is drawn without any glass in it ([isPlain]).
     *
     * So glass only ever records glass that comes before it in the view tree, never the other way round, and as
     * long as no recording outlives the order it was made for ([RedrawWatch]) they cannot form a circle (two
     * glass views that recorded each other overflowed the RenderThread's stack in prepareTree).
     *
     * SurfaceViews are left out (see [draw]), and inside another glass's recording so is all other glass
     * among [host]'s direct children; 不往容器里钻，原因见类注释。
     */
    private fun drawContent(canvas: Canvas, host: View, except: View, inFrontToo: Boolean, plain: Boolean) {
        // Its background can't be left out: the view keeps it in a node of its own, which it fills again when it draws
        if (plain && glassIn(host.background).isNotEmpty()) return
        val restoreTo = hidden.size
        val save = canvas.save()
        // 公开的 View.draw(Canvas) 不带滚动偏移（框架是在 updateDisplayListIfDirty
        // 里补的），这里补上，否则滚动容器作为背景来源时内容会整体错位
        canvas.translate(-host.scrollX.toFloat(), -host.scrollY.toFloat())
        hide(except)
        if (host is ViewGroup) {
            var front = false
            for (i in 0 until host.childCount) {
                val child = host.getChildAt(i)
                if (child === except) {
                    front = inFrontToo
                } else if (front || child is SurfaceView || (depth > 0 && isGlass(child)) || (plain && holdsGlass(child))) {
                    hide(child)
                }
            }
        }
        depth++
        val own = if (plain) glassOf(host).filter { !it.glassCapturing } else emptyList()
        for (glass in own) glass.glassCapturing = true  // it doesn't draw then
        try {
            host.draw(canvas)
        } finally {
            for (glass in own) glass.glassCapturing = false
            depth--
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) restore(restoreTo)
            canvas.restoreToCount(save)
        }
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
