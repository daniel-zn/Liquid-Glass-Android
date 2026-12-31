package com.danielzn.liquidglass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.animation.OvershootInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * [LiquidGlassTabBar] 和 [LiquidGlassTabLayout] 的选中指示：一颗玻璃滴，折射底下标签行的内容，
 * 带过冲和液态拉伸地滑到选中的标签。位置由所在的标签条用 translation 驱动。
 *
 * 不接触摸：落在它上面的点击 / 滑动交给底下的标签行。
 */
internal class TabDroplet(context: Context) : LiquidGlassView(context) {

    private var animator: ValueAnimator? = null

    val isGliding: Boolean get() = animator?.isRunning == true

    init {
        val d = resources.displayMetrics.density
        enablePressEffect = false
        // 玻璃滴内的图标和文字保持清晰：只折射不模糊（iOS 的滴是清透的放大镜）
        enableBackdropBlur = false
        cornerRadius = 999f
        // 滴内部平坦、只在边缘轻微弯折——斜面窄、折射浅，否则贴近边缘的文字会被折射出放大的副本
        bevelWidth = 8 * d
        refractionHeight = 4 * d
        dispersionStrength = 0.04f
        visibility = GONE
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = false

    /**
     * 滑过 [tabs] 个标签的距离：跨得越远拉得越长（上限 22%），纵向等体积压缩。[move] 每帧收到走完的比例
     * （过冲时超过 1）；自己走完时调用 [settled]，被 [stop] 或新的一次滑动打断时不调用。
     */
    fun glide(tabs: Float, move: (Float) -> Unit, settled: () -> Unit) {
        animator?.cancel()
        val stretch = 0.22f * min(1f, abs(tabs) / 3f)
        val overshoot = OvershootInterpolator(1.1f)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380
            addUpdateListener {
                val t = it.animatedValue as Float
                val s = sin(PI.toFloat() * min(t * 1.15f, 1f))
                scaleX = 1f + stretch * s
                scaleY = 1f - stretch * 0.55f * s
                move(overshoot.getInterpolation(t))
            }
            addListener(object : AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: Animator) {
                    canceled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    // cancel() 也会走到这里：中途改道时不能落位，否则滴会瞬移到新目标
                    if (canceled) return
                    unstretch()
                    settled()
                }
            })
            start()
        }
    }

    /** 停在当前位置，恢复原形 */
    fun stop() {
        animator?.cancel()
        unstretch()
    }

    private fun unstretch() {
        scaleX = 1f
        scaleY = 1f
    }

    /**
     * 把 [x]（translationX）钳到让滴的**可视**边缘（含横向拉伸的外扩）留在 [lo]..[hi] 之内：过冲 / 拉伸到头时
     * 像液体抵住壁，出界的部分采不到背景会发黑。放不下时返回 null
     */
    fun within(x: Float, lo: Float, hi: Float): Float? {
        val bulge = (scaleX - 1f) * width / 2f
        val min = lo + bulge
        val max = hi - width - bulge
        return if (min <= max) x.coerceIn(min, max) else null
    }
}
