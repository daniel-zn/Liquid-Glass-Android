/**
 * 玻璃标签条：iOS 26 风格的 Liquid Glass Tab Bar
 *
 * 结构与 iOS 26 对齐：
 * - 每个标签为「图标 + 小字标题」（不给图标则退化为纯文字标签）
 * - 选中指示是一颗真实的玻璃滴（内嵌 LiquidGlassView，backdropSource
 *   指向标签行）——滑过图标时图标被透镜折射弯折，即 iOS 26 的招牌效果
 * - 点击切换时玻璃滴带过冲弹性 + 液态拉伸地滑过去；按住可直接**拖拽**
 *   玻璃滴，松手吸附到最近的标签
 * - 选中项染色默认 iOS 系统蓝，未选中项黑白随背景明暗自适应
 *   （开启 enableAdaptiveTint 后自动翻转）
 *
 * 使用示例：
 * ```kotlin
 * tabBar.setTabs(listOf(
 *     LiquidGlassTabBar.TabItem("Home", homeDrawable),
 *     LiquidGlassTabBar.TabItem("Explore", searchDrawable)
 * ))
 * tabBar.onTabSelected = { index -> ... }
 * ```
 * XML 纯文字标签可用 `app:glassTabEntries="@array/my_tabs"`。
 */
package com.danielzn.liquidglass

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

open class LiquidGlassTabBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LiquidGlassView(context, attrs, defStyleAttr) {

    /** 一个标签：标题 + 可选图标（icon 为 null 时该标签退化为纯文字样式） */
    class TabItem(val title: CharSequence, val icon: Drawable? = null)

    /** 标签切换回调（点击、拖拽吸附或代码设置 [selectedIndex] 都会触发） */
    var onTabSelected: ((index: Int) -> Unit)? = null

    /** 选中项着色（默认 null = 跟随背景明暗用白/黑）；可设为品牌色如 0xFF007AFF */
    var selectedTintColor: Int? = null
        set(value) {
            if (field != value) {
                field = value
                updateTabStyles()
            }
        }

    private var selected = 0

    /** 当前选中标签下标；设置时玻璃滴滑过去并触发 [onTabSelected] */
    var selectedIndex: Int
        get() = selected
        set(value) = selectTab(value, animate = true)

    private class TabHolder(val root: LinearLayout, val icon: ImageView?, val label: TextView)

    private val tabsRow = LinearLayout(context)
    private val tabs = mutableListOf<TabHolder>()

    /** 玻璃滴指示：真玻璃，折射标签行的内容（图标滑过时被弯折放大） */
    private val droplet = TabDroplet(context)

    private var overLightAppearance = false

    // 触摸状态（整条 bar 统一处理：点击选择 + 拖拽玻璃滴）
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var dragging = false

    init {
        // 标签/拖拽自己处理，整条 bar 的按压缩放反而突兀
        enablePressEffect = false

        val pad = dp(4)
        setPadding(pad, pad, pad, pad)

        tabsRow.orientation = LinearLayout.HORIZONTAL
        addView(tabsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 玻璃滴叠在标签行上方，折射行内容——必须后 add（先绘制行，再绘制滴）。
        // 背景保持默认的直接父容器（= bar 自身）：捕获到的是 bar 已渲染的玻璃面
        // + 图标，滴叠加折射后比 bar 更亮更凸。不能指向 tabsRow——行外区域是
        // 透明的，透镜采到透明会渲染成黑底
        // 位置从左边算，RTL 下锚点也必须在左边
        addView(droplet, LayoutParams(0, 0, Gravity.TOP or Gravity.LEFT))

        overLightAppearance = isOverLightBackground
        attrs?.let { parseTabBarAttributes(context, it) }
    }

    private fun parseTabBarAttributes(context: Context, attrs: AttributeSet) {
        val ta = context.obtainStyledAttributes(attrs, R.styleable.LiquidGlassTabBar)
        try {
            val entriesId = ta.getResourceId(R.styleable.LiquidGlassTabBar_glassTabEntries, 0)
            if (entriesId != 0) setTabs(resources.getTextArray(entriesId).toList())
        } finally {
            ta.recycle()
        }
    }

    /** 重建标签列表（图标 + 标题），选中项重置为第 0 个（不触发回调） */
    fun setTabs(items: List<TabItem>) {
        tabsRow.removeAllViews()
        tabs.clear()

        items.forEach { item ->
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            var icon: ImageView? = null
            val label: TextView
            if (item.icon != null) {
                // iOS 布局：26dp 图标在上，10sp 小字在下
                root.setPadding(dp(2), dp(7), dp(2), dp(7))
                icon = ImageView(context).apply { setImageDrawable(item.icon) }
                root.addView(icon, LinearLayout.LayoutParams(dp(26), dp(26)))
                label = TextView(context).apply {
                    text = item.title
                    textSize = 10f
                    maxLines = 1
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                }
                root.addView(
                    label,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2) }
                )
            } else {
                // 纯文字标签
                root.setPadding(dp(4), dp(12), dp(4), dp(12))
                label = TextView(context).apply {
                    text = item.title
                    textSize = 14f
                    maxLines = 1
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                }
                root.addView(label)
            }
            tabs += TabHolder(root, icon, label)
            tabsRow.addView(root, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        // 直接改内部状态：初始化不算切换，不触发回调
        selected = 0
        updateTabStyles()
        droplet.visibility = if (tabs.isEmpty()) GONE else VISIBLE
        requestLayout()
    }

    /** 纯文字标签的便捷重载 */
    @JvmName("setTabTitles")
    fun setTabs(titles: List<CharSequence>) = setTabs(titles.map { TabItem(it) })

    // ==================== 选择与样式 ====================

    private fun selectTab(index: Int, animate: Boolean) {
        val clamped = index.coerceIn(0, (tabs.size - 1).coerceAtLeast(0))
        val changed = clamped != selected
        selected = clamped
        if (changed) updateTabStyles()
        if (animate) animateDropletTo(clamped) else syncDroplet()
        if (changed) onTabSelected?.invoke(clamped)
    }

    private fun updateTabStyles() {
        val selectedColor = selectedTintColor
            ?: if (overLightAppearance) 0xE6000000.toInt() else 0xFFFFFFFF.toInt()
        val normalColor = if (overLightAppearance) 0x8C000000.toInt() else 0xB8FFFFFF.toInt()

        tabs.forEachIndexed { index, tab ->
            val color = if (index == selected) selectedColor else normalColor
            tab.icon?.imageTintList = ColorStateList.valueOf(color)
            tab.label.setTextColor(color)
        }
        // 玻璃滴折射的是行内容的截图，配色变了要重採一帧
        droplet.invalidate()
    }

    override fun onAppearanceChanged(isOverLight: Boolean) {
        overLightAppearance = isOverLight
        droplet.overLight = isOverLight
        updateTabStyles()
    }

    // ==================== 玻璃滴定位与动画 ====================

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        // 布局完成后标签宽度才可用；动画/拖拽中不要打断当前位置
        if (!droplet.isGliding && !dragging) syncDroplet()
    }

    /** 玻璃滴无动画对齐到选中标签（尺寸随标签，位置用 translation 驱动） */
    private fun syncDroplet() {
        val tab = tabs.getOrNull(selected)?.root
        if (tab == null || tab.width <= 0) {
            droplet.visibility = GONE
            return
        }
        droplet.visibility = VISIBLE
        syncDropletSize(tab.width, tab.height)
        droplet.translationX = (tabsRow.left + tab.left - paddingLeft).toFloat()
        droplet.translationY = (tabsRow.top + tab.top - paddingTop).toFloat()
        droplet.stop()
        droplet.invalidate()
    }

    private fun syncDropletSize(w: Int, h: Int) {
        val lp = droplet.layoutParams as LayoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            droplet.layoutParams = lp
        }
    }

    /** 玻璃滴滑到指定标签：过冲弹性 + 距离越远液态拉伸越明显 */
    private fun animateDropletTo(index: Int) {
        val tab = tabs.getOrNull(index)?.root ?: return
        if (tab.width <= 0) return
        syncDropletSize(tab.width, tab.height)

        val startX = droplet.translationX
        val dist = (tabsRow.left + tab.left - paddingLeft).toFloat() - startX
        if (abs(dist) < 0.5f) {
            syncDroplet()
            return
        }
        droplet.translationY = (tabsRow.top + tab.top - paddingTop).toFloat()
        droplet.glide(dist / tab.width, move = { moveDroplet(startX + dist * it) }, settled = ::syncDroplet)
    }

    /** 玻璃滴的左边移到 [x]（标签行坐标），可视边缘留在标签行内 */
    private fun moveDroplet(x: Float) {
        val rowW = tabsRow.width.toFloat()
        droplet.translationX = droplet.within(x, 0f, rowW) ?: ((rowW - droplet.width) / 2f)
        // 折射内容取决于滴与标签行的相对位置，移动后必须重采
        droplet.invalidate()
    }

    // ==================== 触摸：点击选择 + 拖拽玻璃滴 ====================

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(event.x - downX) > touchSlop) {
                    dragging = true
                    droplet.stop()
                    // 按住拖拽时玻璃滴微微鼓起（iOS 手感）
                    droplet.scaleX = 1.06f
                    droplet.scaleY = 1.06f
                }
                if (dragging) dragDropletTo(event.x)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    selectTab(nearestTabIndex(), animate = true)
                } else {
                    selectTab(tabIndexAt(event.x), animate = true)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                animateDropletTo(selected)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** 玻璃滴跟手：中心对齐手指，按当前鼓起量钳制在标签行范围内 */
    private fun dragDropletTo(x: Float) {
        if (tabsRow.width <= 0 || droplet.width <= 0) return
        moveDroplet(x - paddingLeft - droplet.width / 2f)
    }

    /** 拖拽松手：按玻璃滴中心找最近的标签 */
    private fun nearestTabIndex(): Int = tabIndexAt(tabsRow.left + droplet.translationX + droplet.width / 2f)

    /** 离 bar 坐标 [x] 最近的标签（按中心；标签等宽，所以落在标签里就是它自己，RTL 也一样） */
    private fun tabIndexAt(x: Float): Int {
        val local = x - tabsRow.left
        var best = selected
        var bestDist = Float.MAX_VALUE
        tabs.forEachIndexed { index, tab ->
            val d = abs((tab.root.left + tab.root.right) / 2f - local)
            if (d < bestDist) {
                bestDist = d
                best = index
            }
        }
        return best
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
