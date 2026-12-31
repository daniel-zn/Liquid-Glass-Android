/**
 * 渐进模糊覆盖层（对应 Apple 的 Scroll Edge Effect）
 *
 * 放置在滚动内容的顶部/底部边缘：内容滚入该区域时，从"清晰"平滑过渡到
 * "模糊"，而不是一条硬边界。iOS 26 的导航栏/工具栏下方就是这种效果。
 *
 * 实现（API 31+，纯 GPU）：
 * 1. 父视图里本视图底下的内容录制两份（[BackdropNode]：只在位置、尺寸或底下的视图变化时重录），
 *    各按自己的模糊强度缩小后再模糊
 * 2. 录制范围就是本视图的范围，外面用边缘像素延伸，靠屏幕边的一侧不会吸进透明而变淡
 * 3. 用 saveLayer + 线性渐变 DST_IN 遮罩叠加两层：
 *    弱模糊铺满整个渐变带，强模糊集中在靠边缘的窄带
 *    → 两层叠加近似"模糊半径从 0 渐变到最大"的真实渐进模糊
 *
 * API < 31 回退为半透明渐变遮罩（scrim）。
 *
 * 用法：
 * ```kotlin
 * val edgeBlur = ScrollEdgeBlurView(context).apply {
 *     edge = ScrollEdgeBlurView.Edge.TOP
 *     maxBlurRadius = 40f
 * }
 * root.addView(edgeBlur, FrameLayout.LayoutParams(MATCH_PARENT, dp(120), Gravity.TOP))
 * edgeBlur.bindScrollView(scrollView)   // 滚动时自动重绘
 * ```
 */
package com.danielzn.liquidglass

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi

class ScrollEdgeBlurView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 模糊所依附的边缘 */
    enum class Edge { TOP, BOTTOM }

    var edge = Edge.TOP
        set(value) {
            if (field != value) {
                field = value
                gradientsDirty = true
                invalidate()
            }
        }

    /** 最大模糊半径（px，靠边缘处的模糊强度） */
    var maxBlurRadius = 40f
        set(value) {
            val clamped = if (value.isNaN()) 0f else value.coerceIn(0f, 100f)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    /** 底下内容的弱模糊和强模糊（[BackdropNode]，API 31+） */
    private var weak: Any? = null
    private var strong: Any? = null
    private var gradientsDirty = true

    private val maskPaintWide = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val maskPaintNarrow = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val scrimPaint = Paint()

    internal val surface = Surface()

    internal inner class Surface : GlassSurface {
        override val glassBackdropSource: View? get() = parent as? View
        override val glassUnderlay: BackdropUnderlay? get() = null
        override var glassCapturing = false
        val recording: Contents?
            get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurred) (strong as? BackdropNode)?.contents else null
    }

    /** Drawn with [weak] and [strong] last time (they are recorded alike), not with the fallback. */
    private var blurred = false
    private val watch = RedrawWatch(::behindChanged, ::invalidate)

    private fun behindChanged(view: View): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !blurred) return false
        val source = parent as? View ?: return false
        val s = (strong as? BackdropNode)?.sourceChanged(source, view) == true
        return (weak as? BackdropNode)?.sourceChanged(source, view) == true || s
    }

    private var boundScrollView: View? = null
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener { invalidate() }

    init {
        // 本视图不接收触摸：只是视觉覆盖层
        isClickable = false
        isFocusable = false
    }

    /**
     * 绑定滚动视图：滚动时自动重绘本覆盖层
     */
    fun bindScrollView(scrollView: View) {
        unbindScrollView()
        boundScrollView = scrollView
        if (isAttachedToWindow) {
            scrollView.viewTreeObserver.addOnScrollChangedListener(scrollListener)
        }
    }

    fun unbindScrollView() {
        boundScrollView?.viewTreeObserver?.takeIf { it.isAlive }
            ?.removeOnScrollChangedListener(scrollListener)
        boundScrollView = null
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        Contents.glassCameOrWent()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        watch.start(this)
        boundScrollView?.viewTreeObserver?.addOnScrollChangedListener(scrollListener)
    }

    override fun onDetachedFromWindow() {
        watch.stop()
        blurred = false
        boundScrollView?.viewTreeObserver?.takeIf { it.isAlive }
            ?.removeOnScrollChangedListener(scrollListener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (weak as? BackdropNode)?.release()
            (strong as? BackdropNode)?.release()
        }
        weak = null
        strong = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        gradientsDirty = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (surface.glassCapturing) return
        watch.onDrawn(parent as? View)
        blurred = false
        if (width <= 0 || height <= 0) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            canvas.isHardwareAccelerated &&
            maxBlurRadius > 0.5f &&
            drawProgressiveBlur(canvas)
        ) {
            return
        }

        // 回退：半透明渐变遮罩（API < 31 或软件画布）
        drawScrimFallback(canvas)
    }

    // ==================== API 31+ 渐进模糊 ====================

    @RequiresApi(Build.VERSION_CODES.S)
    private fun drawProgressiveBlur(canvas: Canvas): Boolean {
        val source = parent as? View ?: return false
        // 渐变遮罩（尺寸/方向变化时重建）
        if (gradientsDirty) {
            rebuildGradients(width.toFloat(), height.toFloat())
            gradientsDirty = false
        }
        // 两层叠加：弱模糊铺满渐变带，强模糊集中在边缘窄带
        val w = (weak as? BackdropNode) ?: BackdropNode().also { weak = it }
        val s = (strong as? BackdropNode) ?: BackdropNode().also { strong = it }
        drawBlur(canvas, w, source, maxBlurRadius * 0.35f, maskPaintWide)
        if (drawBlur(canvas, s, source, maxBlurRadius, maskPaintNarrow)) s.contents.refersTo(w.contents)
        blurred = true
        return true
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun drawBlur(canvas: Canvas, backdrop: BackdropNode, source: View, radius: Float, mask: Paint): Boolean {
        val scale = GlassGeometry.recordScale(GlassGeometry.effectSigma(radius))
        backdrop.locate(this, source, 0, 0)
        val recorded = backdrop.update(this, surface, source, width, height, 0, scale, GlassGeometry.scaledBlurRadius(radius, scale))
        backdrop.setNodeBlur(if (scale < 1f) 0f else radius)
        backdrop.node.setPosition(0, 0, width, height)
        val save = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        canvas.drawRenderNode(backdrop.node)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), mask)
        canvas.restoreToCount(save)
        return recorded
    }

    private fun rebuildGradients(w: Float, h: Float) {
        val top = edge == Edge.TOP
        // 弱模糊：整个高度上从不透明渐变到透明
        maskPaintWide.shader = LinearGradient(
            0f, if (top) 0f else h, 0f, if (top) h else 0f,
            intArrayOf(Color.WHITE, Color.WHITE, Color.TRANSPARENT),
            floatArrayOf(0f, 0.25f, 1f),
            Shader.TileMode.CLAMP
        )
        // 强模糊：集中在靠边缘的 55% 窄带
        maskPaintNarrow.shader = LinearGradient(
            0f, if (top) 0f else h, 0f, if (top) h * 0.55f else h * 0.45f,
            intArrayOf(Color.WHITE, Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
        // 回退遮罩
        scrimPaint.shader = LinearGradient(
            0f, if (top) 0f else h, 0f, if (top) h else 0f,
            intArrayOf(0x66000000, Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
    }

    // ==================== 回退路径 ====================

    private fun drawScrimFallback(canvas: Canvas) {
        if (gradientsDirty) {
            rebuildGradients(width.toFloat(), height.toFloat())
            gradientsDirty = false
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
    }
}
