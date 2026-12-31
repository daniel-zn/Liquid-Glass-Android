/**
 * LiquidGlass 主视图组件
 *
 * Android 版本的 LiquidGlass 效果,移植自 liquid-glass-react
 *
 * 核心功能:
 * - 背景模糊和饱和度调整
 * - 边缘扭曲效果
 * - 色差效果
 * - 玻璃本体染色（glassTint：传入颜色即可做出各种颜色的玻璃）
 * - 触摸交互和弹性动画
 * - 阴影效果（可选）
 *
 * 使用示例:
 * ```xml
 * <com.danielzn.liquidglass.LiquidGlassView
 *     android:layout_width="wrap_content"
 *     android:layout_height="wrap_content"
 *     app:displacementScale="70"
 *     app:blurAmount="0.0625"
 *     app:saturation="140"
 *     app:aberrationIntensity="2"
 *     app:elasticity="0.15"
 *     app:cornerRadius="999"
 *     app:glassTint="#0A84FF"
 *     app:glassTintStrength="0.3" />
 * ```
 */
package com.danielzn.liquidglass

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.Build
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.*
import kotlin.reflect.KProperty

open class LiquidGlassView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), GlassSurface {

    companion object {
        private const val TAG = "LiquidGlassView"
    }

    // ✅ 效果开关
    var enableBackdropBlur by redraws(true)  // 背景模糊
    var enableChromaticAberration by redraws(true)  // 色差效果
    var enableChromaticDispersion by redraws(false)  // 色散效果（物理光学）
    var enableShadow by redraws(false)  // 启用阴影（默认关闭，避免轮廓）
    var enableEdgeHighlight by redraws(true)  // 边缘高光效果（默认开启）

    // ✅ 边缘高光参数
    var edgeHighlightBorderWidth by redraws(1.5f)  // 边框宽度（像素）
    var edgeHighlightOpacity by redraws(100f)  // 高光不透明度（0-100）

    @Deprecated("No effect: one kernel does every blur")
    var blurMethod = BlurMethod.SMART

    @Deprecated("No effect: every capture is as small as the blur allows")
    var enableOptimizedCapture = false

    @Deprecated("No effect: the blur picks its own scale, see globalDownsampleFactor for an upper bound")
    var downsampleScale = 2

    /** Classic CPU pipeline: average the blur in linear light, which keeps small highlights bright. */
    var highQualityBlur by redraws(false)

    /** Classic CPU pipeline: upper bound of the scale everything is processed at (a wide blur goes lower). */
    var globalDownsampleFactor by redraws(1.0f, 0.25f, 1.0f)

    /** Like [globalDownsampleFactor], while the aberration is on. */
    var aberrationDownsample by redraws(0.5f, 0.25f, 1.0f)

    // ✅ 色差通道偏移量（精细控制）
    var aberrationRedOffset by redraws(0f)
    var aberrationGreenOffset by redraws(-0.05f)
    var aberrationBlueOffset by redraws(-0.1f)

    // ✅ 色散效果参数
    var dispersionThickness by redraws(100f)
    var dispersionFactor by redraws(1.5f)
    var dispersionGain by redraws(7f)

    /** Like [globalDownsampleFactor], while the dispersion is on. */
    var dispersionDownsample by redraws(0.5f, 0.25f, 1.0f)

    // 效果参数(对应 React 版本的 props)
    var displacementScale by redraws(70f)
    var blurAmount by redraws(0.0625f)
    var aberrationIntensity by redraws(2f)

    var saturation = 140f
        set(value) {
            if (field != value && value.isFinite()) {
                field = value
                // 饱和度在最终绘制时通过 colorFilter 应用，无需重新走模糊管线
                updateSaturationFilter()
                redraw()
            }
        }

    var elasticity = 0.15f             // 弹性系数
        set(value) {
            if (value.isFinite()) field = value
        }

    /** 点击/按压效果开关（按压缩放 + 拖拽弹性拉伸 + 透镜按压形变） */
    var enablePressEffect = true

    /**
     * 按压时的缩放目标（0.5–1.5）：< 1 按下缩小，> 1 按下放大（iOS 26 交互玻璃的手感），
     * 1 = 按下不缩放。缩放走 View 变换属性，可以溢出自身布局边界；玻璃贴着父容器
     * 边缘且放大时，父容器要设 clipChildren = false 才不会被切
     */
    var pressScale = 0.95f
        set(value) {
            if (!value.isNaN()) field = value.coerceIn(0.5f, 1.5f)
        }

    private var cornerTL = 999f
    private var cornerTR = 999f
    private var cornerBR = 999f
    private var cornerBL = 999f

    // 圆角半径（运行时可调，GPU/CPU 路径均生效）。统一设四个角；
    // 逐角设置见 cornerRadiusTopLeft 等 / setCornerRadii
    var cornerRadius = 999f
        set(value) {
            field = GlassGeometry.radius(value)
            setCornerRadii(field, field, field, field)
        }

    /** 逐角圆角（px）。M3 分组列表这类"首行只圆上角、末行只圆下角"的形状靠它 */
    var cornerRadiusTopLeft: Float
        get() = cornerTL
        set(value) = setCornerRadii(value, cornerTR, cornerBR, cornerBL)
    var cornerRadiusTopRight: Float
        get() = cornerTR
        set(value) = setCornerRadii(cornerTL, value, cornerBR, cornerBL)
    var cornerRadiusBottomRight: Float
        get() = cornerBR
        set(value) = setCornerRadii(cornerTL, cornerTR, value, cornerBL)
    var cornerRadiusBottomLeft: Float
        get() = cornerBL
        set(value) = setCornerRadii(cornerTL, cornerTR, cornerBR, value)

    /**
     * 逐角设置圆角（px，顺序：左上、右上、右下、左下）
     *
     * 透镜 SDF、裁剪、阴影、边缘高光、CPU 色散裁剪全部跟随；
     * 之后再设 [cornerRadius] 会把四个角重新统一。
     */
    fun setCornerRadii(topLeft: Float, topRight: Float, bottomRight: Float, bottomLeft: Float) {
        val tl = GlassGeometry.radius(topLeft)
        val tr = GlassGeometry.radius(topRight)
        val br = GlassGeometry.radius(bottomRight)
        val bl = GlassGeometry.radius(bottomLeft)
        if (tl == cornerTL && tr == cornerTR && br == cornerBR && bl == cornerBL) return
        cornerTL = tl
        cornerTR = tr
        cornerBR = br
        cornerBL = bl
        onCornersChanged()
    }

    // ==================== 平边（组内相邻边不做斜面） ====================

    private var flatTop = false
    private var flatRight = false
    private var flatBottom = false
    private var flatLeft = false

    /**
     * 把某几条边设为"平边"：那条边上没有斜面、折射带和高光，看起来玻璃
     * 是从那条边延伸出去的。几块玻璃贴边拼成一块（M3 分组列表）时，相邻边设平边，
     * 拼接处就不会各自出现一圈透镜边缘。
     *
     * 覆盖范围（裁剪）不受影响，仍按真实形状。
     */
    fun setFlatEdges(top: Boolean, right: Boolean, bottom: Boolean, left: Boolean) {
        if (top == flatTop && right == flatRight && bottom == flatBottom && left == flatLeft) return
        flatTop = top
        flatRight = right
        flatBottom = bottom
        flatLeft = left
        updateClipPath()
        redraw()
    }

    val hasFlatEdges: Boolean
        get() = flatTop || flatRight || flatBottom || flatLeft

    /** 平边方向把矩形外推的距离（px）：远到边缘效果完全落在视图外 */
    private val flatEdgeExtend = 4096f

    /** 平边方向外扩后的矩形（给经典管线的边缘高光用；视图画布会裁掉外面的部分） */
    private fun extendFlatEdges(bounds: RectF): RectF {
        if (!hasFlatEdges) return bounds
        val r = RectF(bounds)
        if (flatTop) r.top -= flatEdgeExtend
        if (flatBottom) r.bottom += flatEdgeExtend
        if (flatLeft) r.left -= flatEdgeExtend
        if (flatRight) r.right += flatEdgeExtend
        return r
    }

    private fun onCornersChanged() {
        updateClipPath()
        redraw()
    }

    /**
     * 当前圆角的 8 值数组（Path.addRoundRect 顺序），每个角钳制到视图短边的一半，
     * 再减去 inset（内缩描边用）
     */
    internal fun cornerRadiiPx(inset: Float = 0f): FloatArray {
        val cap = if (width > 0 && height > 0) min(width, height) / 2f else Float.MAX_VALUE
        val tl = (cornerTL.coerceAtMost(cap) - inset).coerceAtLeast(0f)
        val tr = (cornerTR.coerceAtMost(cap) - inset).coerceAtLeast(0f)
        val br = (cornerBR.coerceAtMost(cap) - inset).coerceAtLeast(0f)
        val bl = (cornerBL.coerceAtMost(cap) - inset).coerceAtLeast(0f)
        return floatArrayOf(tl, tl, tr, tr, br, br, bl, bl)
    }

    var overLight = false
        set(value) {
            if (field != value) {
                field = value
                updateShadow()
                redraw()
            }
        }

    var displacementMode by redraws(DisplacementMode.STANDARD)

    // ==================== Liquid Glass 2.0（API 33+ 统一透镜管线） ====================

    /**
     * 允许使用 API 33+ 的统一透镜着色器管线（SDF 折射 + 色散 + 高光 + 融合）
     *
     * 渲染路径优先级：
     * - useShaderPipeline && useHardwareBlurWhenPossible && API 33+ → 透镜管线（2.0）
     * - useHardwareBlurWhenPossible && API 31+ → 旧 GPU 管线（模糊+饱和度+旧色差）
     * - 否则 → CPU 管线
     */
    var useShaderPipeline = true
        set(value) {
            if (field != value) {
                field = value
                updateSensorRegistration()
                redraw()
            }
        }

    /** 材质变体（REGULAR=自适应染色重可读性 / CLEAR=高透+压暗层） */
    var material = GlassMaterial.REGULAR
        set(value) {
            if (field != value) {
                field = value
                updateAdaptiveMeter()
                redraw()
            }
        }

    /** 边缘斜面带宽度（px）：玻璃"厚度"的视觉宽度，折射和高光都落在这一圈里（仅透镜管线） */
    var bevelWidth by redraws(48f, 2f, 200f)

    /**
     * 边缘最大折射位移（px，仅透镜管线）：贴边处的采样点往内走多远。位移沿
     * [refractionFalloff] 决定的剖面往内衰减；[refractionNoFold] 开着时实际生效值
     * 会被钳到剖面单调的上限（平方斜面为斜面宽度的一半，逆幂剖面更小）
     */
    var refractionHeight by redraws(160f, 0f, 300f)

    /**
     * 边缘柔化（px，仅透镜管线）：折射带内沿法线方向抹匀的宽度，0 = 关。
     * 折射的压缩带在高对比背景上会是一条硬线，给几 px 就软成一段渐变。
     */
    var edgeSoftness by redraws(0f, 0f, 40f)

    /**
     * 透镜几何随控件尺寸自适应（仅透镜管线，默认开）
     *
     * [bevelWidth] / [refractionHeight] 的默认值是按大面板定的，直接落到 40dp 的按钮上
     * 整块都是边缘带，贴边高光也显得粗。开启后按（最小）形状的短边钳一次：
     * 斜面 ≤ 短边 × 0.3，高光辉光带上限 ≤ 短边 × 0.05，
     * 折射 ≤ 短边 × 0.7 且在 110dp 以下再按 (短边 / 110dp) 平方收——48dp 的按钮约 38px。
     * 短边达到 110dp 时这几个上限都不低于默认值，中大面板不受影响；显式设的更小的值
     * 同样不受影响。关掉则一律按设定值原样渲染。
     */
    var adaptiveLensScale by redraws(true)

    /**
     * 折射方向（仅透镜管线，默认向内，与 iOS 一致）
     *
     * false：向内采样，边缘是内侧背景的压缩镜像。true：可选的凸透镜模式——边缘把形状**外**
     * 的背景弯进来，靠近的内容还没进到玻璃下面就先出现在边缘，进来之后沿边缘延展；
     * 此时录制区要外扩到折射距离，并多一层离屏合成。
     */
    var refractionOutward by redraws(false)

    /**
     * 折射不翻折（仅透镜管线，默认关）
     *
     * true 时位移钳在剖面单调的上限以内（平方斜面为斜面宽度的一半、逆幂剖面约为
     * 斜面宽度 × (1 - 5^-p) / 4p），采样坐标沿深度单调：贴边处放大率无穷大、往内平滑降到 1，
     * 边缘只把附近的内容拉伸延展到边上。默认关：位移超过这个上限后采样折返，
     * 边缘出现把内侧背景压缩进来的镜像环——贴边那一圈"厚玻璃"的透镜感就来自这里。
     */
    var refractionNoFold by redraws(false)

    /**
     * 折射衰减指数（仅透镜管线，0–4，默认 2）：位移从贴边往内的衰减剖面
     *
     * > 0 为引力透镜式的逆幂衰减：位移 ∝ (1 + x/k)^-p，核半径 k 为斜面宽度的 1/4，
     * 带末端归零。越贴边弯折越剧烈——p = 2 时离边 k 处只剩 1/4，绝大部分弯折压在
     * 最外几个像素成一圈细而密的压缩环，内侧只留一段缓慢回落的轻微放大；指数越大环越细。
     * 0 = 旧的平方斜面剖面，弯折沿整条斜面带均匀铺开。
     */
    var refractionFalloff by redraws(2f, 0f, 4f)

    /** 色散强度（0-1）：三通道折射差异，边缘光谱边纹宽度（仅透镜管线） */
    var dispersionStrength by redraws(0.10f, 0f, 1f)

    /** 高光跟随重力传感器（光源固定在"世界"里，倾斜设备时高光移动；仅透镜管线，默认关闭） */
    var enableSensorHighlight = false
        set(value) {
            if (field != value) {
                field = value
                updateSensorRegistration()
                redraw()
            }
        }

    /** 背景亮度自适应染色（Regular 材质；持续采样背景明暗并联动前景外观回调；默认关闭） */
    var enableAdaptiveTint = false
        set(value) {
            if (field != value) {
                field = value
                updateAdaptiveMeter()
                redraw()
            }
        }

    /**
     * 玻璃本体颜色（straight-alpha ARGB，alpha 即染色强度；默认全透明 = 不染色）
     *
     * 透镜管线按"有色介质"处理——吸收 + 少量散射：背景的明暗层次、折射与色散细节
     * 全部保留，不会退成一层半透明色板。回退管线（API 31/32 与 CPU）用同色覆盖层
     * 近似，色相一致，但 alpha 越高差别越大——0xFF 在回退路径上就是一块实色。
     *
     * 与 [material] / [enableAdaptiveTint] 叠加：自适应染色仍负责可读性，这里只加色相。
     *
     * 强度参考：0x33–0x66（20%–40%）接近 iOS 的彩色玻璃；0xFF 是浓重的有色玻璃。
     * 只想给颜色、强度另外给的话用 [setGlassTint]。
     *
     * ```kotlin
     * glass.glassTint = 0x4C0A84FF          // 30% 强度的蓝
     * glass.setGlassTint(Color.MAGENTA, 0.25f)
     * ```
     */
    var glassTint: Int by redraws(Color.TRANSPARENT)

    /**
     * 设置玻璃本体颜色并单独指定强度（忽略 [color] 自带的 alpha）
     *
     * @param color 染色色相，alpha 分量被忽略
     * @param strength 染色强度 0-1（0 = 不染色）
     */
    fun setGlassTint(color: Int, strength: Float) {
        glassTint = Color.argb(
            (strength.coerceIn(0f, 1f) * 255f).roundToInt(),
            Color.red(color), Color.green(color), Color.blue(color)
        )
    }

    /**
     * 实际参与渲染的本体颜色，默认就是 [glassTint]。
     * 子类钩子：带状态的小部件（比如选中的 chip）在这里换颜色，不占用使用方的 [glassTint]；
     * 返回值变了要自己 [invalidate]
     */
    protected open val effectiveGlassTint: Int
        get() = glassTint

    /** 无障碍渲染模式（AUTO 跟随系统「高对比度文字」自动退化为不透明材质） */
    var accessibilityMode = GlassAccessibilityMode.AUTO
        set(value) {
            if (field != value) {
                field = value
                refreshAccessibilityState()
            }
        }

    /**
     * 玻璃外观变化回调：背景明暗越过阈值时触发（带滞回）
     *
     * @param isOverLight true = 亮背景，前景内容建议切换为深色
     */
    var glassAppearanceListener: ((isOverLight: Boolean) -> Unit)? = null

    /**
     * 子类钩子：背景明暗翻转时先于 [glassAppearanceListener] 调用
     *
     * 内置小部件（按钮/FAB/标签条）靠它自动切换前景配色，
     * 不占用公开的 listener —— 使用方仍可自由设置 [glassAppearanceListener]
     */
    protected open fun onAppearanceChanged(isOverLight: Boolean) {}

    /** 当前是否判定为亮背景（自适应开启时由亮度采样驱动，否则等于 [overLight]） */
    val isOverLightBackground: Boolean
        get() = if (enableAdaptiveTint && material.adaptiveTint) adaptiveOverLight else overLight

    // 透镜管线内部状态
    private var lensRenderer: GlassLensRenderer? = null
    private var primaryShape: RectF? = null       // null = 视图整体
    private var primaryShapeCorner = 0f
    private var secondaryShape: RectF? = null
    private var secondaryShapeCorner = 999f
    private var shapeBlendSmoothing = 48f

    // 按压/触摸液态状态（透镜管线 uniform）
    private var pressDepth = 0f
    private var pressAnimator: ValueAnimator? = null

    // 亮度自适应
    private var luminanceMeter: BackdropLuminanceMeter? = null
    private var adaptiveOverLight = false
    private var adaptiveTintColor = 0x24FFFFFF
    private var lastAppliedTint = adaptiveTintColor

    // API 36+ AGSL 运行时效果（CPU 管线的最终合成用；不支持时为 null 走回退）
    private var adaptiveTintBlender: RuntimeXfermode? = null
    private var adaptiveTintBlenderTried = false
    private var vibrancySatFilter: RuntimeColorFilter? = null
    private var vibrancySatTried = false
    private var vibrancySatFor = Float.NaN
    private var paintFilterIsVibrancy = false

    // 无障碍状态缓存（attach 时刷新，宿主可调用 refreshAccessibilityState 主动刷新）
    private var a11yReducedTransparency = false
    private var a11yReducedMotion = false
    private var a11yPowerSave = false
    private val opaquePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val opaqueBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val tintOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // 效果处理器
    private val cpuGlass = CpuGlass()
    private val edgeHighlightEffect = EdgeHighlightEffect()
    private val backdropCapture = BackdropCapture()

    // 自定义背景捕获器
    private var customBackdropCapture: ((RectF) -> Bitmap?)? = null

    // ==================== 背景来源（脱离层级约束） ====================

    /**
     * 指定背景来源视图（null = 直接父容器，默认行为）
     *
     * 玻璃默认捕获它的直接父容器，因此背景内容必须和玻璃在同一个父容器里。
     * 指定 [backdropSource] 后改为捕获这个视图的绘制内容，玻璃可以放在
     * 视图树的任意位置——覆盖区域由两者的屏幕坐标差实时计算。
     *
     * 与 [setCustomBackdropCapture] 的区别：这条路**保留 GPU 管线**
     * （API 31+ RenderEffect / API 33+ AGSL 透镜），自定义捕获则会强制回退 CPU。
     *
     * ```kotlin
     * // 玻璃浮在 RecyclerView 上方，两者不在同一父容器里也能取到背景
     * glass.backdropSource = recyclerView
     * ```
     *
     * 注意：
     * - source 不能是玻璃自身或它的后代（会造成录制重入），传入时被忽略并打日志
     * - source 是玻璃的跨层级祖先（比如整个根布局）时，玻璃所在的那条分支
     *   会被单独补画在最后（见 [BackdropCapture]）：同层里排在它之后的兄弟视图
     *   会被它盖住，分支上的容器带缩放/旋转时其内容不跟着变换
     * - 玻璃超出 source 边界的部分捕获为透明，需要自行保证覆盖关系
     * - API 31+ 上，玻璃会自动跟随同一 window 里 source 的任何变化；source 在别的 window，
     *   或 API 31 以下，需要开 [enableDynamicBackground]（滚动除外，见 [backdropScrollListener]）
     * - 背景（含默认的父容器）里有 WebView 时，要给它 `setLayerType(LAYER_TYPE_HARDWARE, null)`：
     *   否则它的绘制 functor 一帧被执行两次（窗口里、玻璃离屏层里各一次），视口和变换不同，
     *   Chromium 每次都重新请求重绘，静止页面也会每帧 onDraw
     */
    var backdropSource: View? = null
        set(value) {
            if (field === value) return
            if (value != null && !isValidBackdropSource(value)) {
                Log.w(TAG, "backdropSource 不能是玻璃自身或其后代，已忽略")
                return
            }
            unregisterBackdropScrollListener()
            field = value
            pendingBackdropSourceId = 0
            if (isAttachedToWindow) registerBackdropScrollListener()
            invalidate()
        }

    /** XML 里 app:backdropSourceId 指定的 id，在挂载后从根视图解析 */
    private var pendingBackdropSourceId = 0

    /** source 所在的树滚动时重绘玻璃（背景内容变了，折射结果必须跟着变） */
    private val backdropScrollListener = ViewTreeObserver.OnScrollChangedListener {
        if (behind == null || isBackdropElsewhere) invalidate()  // else [watch] sees what it changes
    }

    /** Another window draws without this one. */
    private val isBackdropElsewhere get() = backdropSource?.let { it.rootView !== rootView } == true
    private val otherWindowListener = ViewTreeObserver.OnPreDrawListener {
        if (backdropSource?.isDirty == true && isBackdropElsewhere) {
            luminanceMeter?.onWindowDrawn()
            if (enableDynamicBackground) invalidate()
        }
        true
    }
    private var registeredBackdropObserver: ViewTreeObserver? = null

    /**
     * 实际捕获的背景视图：未指定 [backdropSource] 时退回直接父容器
     */
    internal val backdropView: View?
        get() = backdropSource ?: parent as? View

    override val glassBackdropSource: View?
        get() = backdropView

    /** Drawn under [backdropSource] in every backdrop recording, e.g. a [SurfaceBackdrop]. */
    var backdropUnderlay: BackdropUnderlay? = null
        set(value) {
            if (field === value) return
            if (isAttachedToWindow) {
                (field as? GlassAttachable)?.detach(this)
                (value as? GlassAttachable)?.attach(this)
            }
            field = value
            invalidate()
        }

    override val glassUnderlay: BackdropUnderlay?
        get() = backdropUnderlay

    override var glassCapturing: Boolean
        get() = isCapturingBackdrop
        set(value) { isCapturingBackdrop = value }

    /** source 是玻璃自身或其后代时，捕获会对正在录制的 RenderNode 重入 */
    private fun isValidBackdropSource(source: View): Boolean {
        if (source === this) return false
        var p = source.parent
        while (p != null) {
            if (p === this) return false
            p = p.parent
        }
        return true
    }

    private fun registerBackdropScrollListener() {
        val source = backdropSource ?: return
        if (registeredBackdropObserver?.isAlive == true) return
        if (!source.isAttachedToWindow) return
        val observer = source.viewTreeObserver
        if (!observer.isAlive) return
        observer.addOnScrollChangedListener(backdropScrollListener)
        if (isBackdropElsewhere) observer.addOnPreDrawListener(otherWindowListener)
        registeredBackdropObserver = observer
    }

    private fun unregisterBackdropScrollListener() {
        val observer = registeredBackdropObserver ?: return
        if (observer.isAlive) {
            observer.removeOnScrollChangedListener(backdropScrollListener)
            observer.removeOnPreDrawListener(otherWindowListener)
        }
        registeredBackdropObserver = null
    }

    /**
     * Keeps the backdrop up to date where the glass doesn't by itself. It does on API 31+, over any source in its
     * own window. This is for older devices, where every update is a capture on the CPU, and for a source in another
     * window (under a dialog). Nothing is drawn while nothing changes, except with [setCustomBackdropCapture], whose
     * bitmap can only be asked for again and again.
     */
    var enableDynamicBackground = false
        set(value) {
            if (field == value) return
            field = value
            if (value) invalidate()
        }

    /** With [enableDynamicBackground]: draws at every frame, for a source that can't tell when it changes. */
    internal var neverRests = false
    private val keepsDrawing get() = enableDynamicBackground && (neverRests || customBackdropCapture != null)

    // ==================== 性能统计（替代解析 logcat） ====================

    /**
     * 单帧渲染统计
     *
     * @param captureMs 背景捕获耗时
     * @param blurMs 模糊处理耗时（缓存命中时为 0）
     * @param effectMs 色差/色散耗时（缓存命中时为 0）
     * @param finalizeMs 收尾耗时
     * @param totalMs 管线总耗时
     * @param effectName 当前生效的效果，取值为与语言无关的英文标识：
     *                   "GPU Lens" / "GPU Blur" / "GPU Blur+CA" / "Dispersion" / "Aberration" / "None"。
     *                   库不带本地化资源，这里返回中文会直接漏进调用方的 UI
     * @param blurRecomputed 本帧是否重算了模糊（false = 缓存命中）
     * @param effectRecomputed 本帧是否重算了色差/色散
     * @param processedWidth 实际处理的图像宽度（下采样后）
     * @param processedHeight 实际处理的图像高度
     * @param drawFps 实测绘制帧率（按每秒 onDraw 次数统计）
     */
    data class FrameStats(
        val captureMs: Float,
        val blurMs: Float,
        val effectMs: Float,
        val finalizeMs: Float,
        val totalMs: Float,
        val effectName: String,
        val blurRecomputed: Boolean,
        val effectRecomputed: Boolean,
        val processedWidth: Int,
        val processedHeight: Int,
        val drawFps: Int
    )

    /** 是否采集每帧统计（仅几次 System.nanoTime() 调用，开销可忽略，默认开启） */
    var collectFrameStats = true

    /** 最近一帧的渲染统计（供性能监控 UI 轮询读取） */
    @Volatile
    var lastFrameStats: FrameStats? = null
        private set

    /** 每帧统计回调（可选；在主线程渲染时同步调用，注意不要做重活） */
    var frameStatsListener: ((FrameStats) -> Unit)? = null

    // 实测 FPS 计数
    private var fpsWindowStartNs = 0L
    private var fpsFrameCount = 0
    private var measuredFps = 0

    /** The recording this was last drawn with (a [BackdropNode], API 31+), null if with none: a CPU capture is pixels. */
    private var behind: Any? = null
    internal val recording: Contents?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) (behind as? BackdropNode)?.contents else null
    private val watch = RedrawWatch(::behindChanged, ::invalidate)

    private fun behindChanged(view: View): Boolean {
        val source = backdropView ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (behind as? BackdropNode)?.let { return it.sourceChanged(source, view) }
        }
        return enableDynamicBackground && source.isDirty  // the CPU path has a picture of its own
    }

    // ✅ API 31+ 全 GPU 模糊渲染器（延迟创建）
    private var hardwareBlur: HardwareBackdropBlur? = null

    /**
     * 允许在 API 31+ 使用全 GPU 渲染路径（RenderNode + RenderEffect）
     *
     * 该路径零 Bitmap 分配、零 CPU 像素处理、零 GPU→CPU 回读，
     * 目前覆盖"背景模糊 + 饱和度"；开启色差/色散或自定义背景捕获时
     * 自动回退到 CPU 管线
     */
    var useHardwareBlurWhenPossible = true
        set(value) {
            if (field != value) {
                field = value
                updateSensorRegistration()
                redraw()
            }
        }

    /**
     * 调试用：把渲染管线的版本分层钳制到指定 API 级别，在高版本设备上
     * 预览低版本机型的实际效果。
     *
     * 分层对照：36+ AGSL 颜色滤镜/混合模式增强 → 33+ 透镜管线 →
     * 31+ 旧 GPU 模糊 → 以下 CPU 管线。只影响本库的路径选择，真实设备
     * 能力不足的层不会因此解锁。<= 0 或 [Int.MAX_VALUE] = 不钳制（默认）。
     * 仅调试观察用，不要在生产代码里设置。
     */
    var debugApiLevelCap: Int = Int.MAX_VALUE
        set(value) {
            val v = if (value <= 0) Int.MAX_VALUE else value
            if (field != v) {
                field = v
                // 钳制变化可能切换管线/滤镜：清掉 vibrancy 状态并重建效果链
                updateSaturationFilter()
                updateSensorRegistration()
                redraw()
            }
        }

    /** 当前生效的 API 级别（真实 SDK 与 [debugApiLevelCap] 取小，只读） */
    val effectiveApiLevel: Int
        get() = minOf(Build.VERSION.SDK_INT, debugApiLevelCap)

    // 触摸交互状态
    private var touchX = 0f
    private var touchY = 0f
    private var isPressed = false

    // 缩放状态：按压缩放（动画驱动）与弹性拉伸（拖拽驱动）相乘后
    // 应用到 View 变换属性（见 applyGlassScale）
    private var basePressScale = 1f
    private var stretchScaleX = 1f
    private var stretchScaleY = 1f

    // 触摸偏移量（归一化，-100 到 100）
    private val touchOffset = PointF()
    
    // 动画
    private var scaleAnimator: ValueAnimator? = null
    
    // 绘制相关
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()  // 用于圆角裁剪
    private val shapePath = Path()  // 阴影 / 降级底色按当前圆角画整块形状时复用
    private val boundsRect = RectF()  // the view, in its own coordinates

    // ✅ 捕获背景期间跳过自身绘制
    // （替代切换 visibility 的方案：setVisibility 会触发父视图 invalidate，造成额外重绘）
    internal var isCapturingBackdrop = false

    init {
        setWillNotDraw(false)

        // XML 属性解析（README 承诺的 app:xxx 属性在此生效）
        attrs?.let { parseAttributes(context, it) }

        // 初始化阴影
        updateShadow()

        // 初始化饱和度滤镜
        updateSaturationFilter()
    }

    /**
     * 解析 XML 属性
     */
    private fun parseAttributes(context: Context, attrs: AttributeSet) {
        val ta = context.obtainStyledAttributes(attrs, R.styleable.LiquidGlassView)
        try {
            displacementScale = ta.getFloat(R.styleable.LiquidGlassView_displacementScale, displacementScale)
            blurAmount = ta.getFloat(R.styleable.LiquidGlassView_blurAmount, blurAmount)
            saturation = ta.getFloat(R.styleable.LiquidGlassView_saturation, saturation)
            aberrationIntensity = ta.getFloat(R.styleable.LiquidGlassView_aberrationIntensity, aberrationIntensity)
            elasticity = ta.getFloat(R.styleable.LiquidGlassView_elasticity, elasticity)
            cornerRadius = ta.getDimension(R.styleable.LiquidGlassView_cornerRadius, cornerRadius)
            if (ta.hasValue(R.styleable.LiquidGlassView_cornerRadiusTopLeft) ||
                ta.hasValue(R.styleable.LiquidGlassView_cornerRadiusTopRight) ||
                ta.hasValue(R.styleable.LiquidGlassView_cornerRadiusBottomRight) ||
                ta.hasValue(R.styleable.LiquidGlassView_cornerRadiusBottomLeft)
            ) {
                setCornerRadii(
                    ta.getDimension(R.styleable.LiquidGlassView_cornerRadiusTopLeft, cornerRadius),
                    ta.getDimension(R.styleable.LiquidGlassView_cornerRadiusTopRight, cornerRadius),
                    ta.getDimension(R.styleable.LiquidGlassView_cornerRadiusBottomRight, cornerRadius),
                    ta.getDimension(R.styleable.LiquidGlassView_cornerRadiusBottomLeft, cornerRadius)
                )
            }
            bevelWidth = ta.getDimension(R.styleable.LiquidGlassView_bevelWidth, bevelWidth)
            refractionHeight = ta.getDimension(R.styleable.LiquidGlassView_refractionHeight, refractionHeight)
            dispersionStrength = ta.getFloat(R.styleable.LiquidGlassView_dispersionStrength, dispersionStrength)
            edgeSoftness = ta.getDimension(R.styleable.LiquidGlassView_edgeSoftness, edgeSoftness)
            enableSensorHighlight = ta.getBoolean(R.styleable.LiquidGlassView_sensorHighlight, enableSensorHighlight)
            enableAdaptiveTint = ta.getBoolean(R.styleable.LiquidGlassView_adaptiveTint, enableAdaptiveTint)
            adaptiveLensScale = ta.getBoolean(R.styleable.LiquidGlassView_adaptiveLensScale, adaptiveLensScale)
            refractionOutward = ta.getBoolean(R.styleable.LiquidGlassView_refractionOutward, refractionOutward)
            refractionNoFold = ta.getBoolean(R.styleable.LiquidGlassView_refractionNoFold, refractionNoFold)
            refractionFalloff = ta.getFloat(R.styleable.LiquidGlassView_refractionFalloff, refractionFalloff)
            glassTint = ta.getColor(R.styleable.LiquidGlassView_glassTint, glassTint)
            // 单独给了强度就覆盖颜色自带的 alpha（app:glassTint="#0A84FF" 这种写法
            // 解析出来 alpha 是 255，不给个强度旋钮就只能是最浓的一档）
            if (ta.hasValue(R.styleable.LiquidGlassView_glassTintStrength)) {
                setGlassTint(glassTint, ta.getFloat(R.styleable.LiquidGlassView_glassTintStrength, 1f))
            }
            material = if (ta.getInt(R.styleable.LiquidGlassView_glassMaterial, 0) == 1) {
                GlassMaterial.CLEAR
            } else {
                GlassMaterial.REGULAR
            }
            val flags = ta.getInt(R.styleable.LiquidGlassView_flatEdges, 0)
            if (flags != 0) {
                setFlatEdges(flags and 1 != 0, flags and 2 != 0, flags and 4 != 0, flags and 8 != 0)
            }
            // 背景来源只能记下 id：此时目标视图还没 inflate 完，挂载后再从根视图解析
            pendingBackdropSourceId = ta.getResourceId(R.styleable.LiquidGlassView_backdropSourceId, 0)
        } finally {
            ta.recycle()
        }
    }

    // ==================== 液态融合形状 API（仅透镜管线） ====================

    /**
     * 设置主玻璃形状（视图局部坐标，px）
     *
     * 默认 null = 玻璃充满整个视图（圆角为 [cornerRadius]）。
     * 液态融合场景下可在一个大视图内自定义玻璃几何。
     */
    fun setPrimaryShape(rect: RectF?, cornerRadiusPx: Float = cornerRadius) {
        primaryShape = rect?.let { RectF(it) }
        primaryShapeCorner = cornerRadiusPx
        redraw()
    }

    /**
     * 设置副玻璃形状（液态融合的第二个玻璃体；null = 移除）
     *
     * 两个形状用 smin 平滑并集融合：接近时边缘像水银一样黏连、合并。
     *
     * @param smoothing smin 平滑宽度（px）——越大黏连范围越大
     */
    fun setSecondaryShape(rect: RectF?, cornerRadiusPx: Float = 999f, smoothing: Float = 48f) {
        secondaryShape = rect?.let { RectF(it) }
        secondaryShapeCorner = cornerRadiusPx
        shapeBlendSmoothing = smoothing.coerceIn(0f, 200f)
        redraw()
    }

    // Counts the redraws that may show a changed backdrop: all but those only redraw() asked for
    private var backdropVersion = 0
    private var glassOnly = false
    override val glassBackdropVersion: Int get() = backdropVersion

    /** Redraws with a fresh look at the backdrop. */
    override fun invalidate() {
        backdropVersion++
        super.invalidate()
    }

    /** Redraws after a change of the glass alone (a press, the light): the recorded backdrop is still right. */
    internal fun redraw() {
        glassOnly = true
        super.invalidate()
    }

    override fun draw(canvas: Canvas) {
        if (isCapturingBackdrop) return
        // Glass does not refract glass that refracts something itself. On a hardware canvas BackdropCapture
        // hides it; a software one gets here, and would run the whole pipeline again for every glass.
        if (!canvas.isHardwareAccelerated && BackdropCapture.isNested) return
        super.draw(canvas)
    }

    /**
     * 更新饱和度滤镜（在最终绘制时应用，省掉一次全图复制的独立 pass）
     *
     * 这里只准备线性 ColorMatrix（回退状态，软件画布也能执行）；
     * API 36+ 硬件画布在绘制前由 [applySaturationFilter] 换用 vibrancy 版本
     */
    private fun updateSaturationFilter() {
        paint.colorFilter = if (saturation != 100f) {
            ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(saturation / 100f) })
        } else {
            null
        }
        paintFilterIsVibrancy = false
    }

    /**
     * 绘制前按画布类型选择饱和度滤镜：API 36+ 硬件画布用 vibrancy
     * （非线性：低饱和多提、高饱和少提、高光保护，与透镜管线同曲线），
     * 软件画布不能执行 AGSL，保持/换回线性 ColorMatrix
     */
    private fun applySaturationFilter(hardwareCanvas: Boolean) {
        if (saturation == 100f) return
        if (!hardwareCanvas || Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA ||
            debugApiLevelCap < Build.VERSION_CODES.BAKLAVA
        ) {
            if (paintFilterIsVibrancy) updateSaturationFilter()
            return
        }
        if (!vibrancySatTried) {
            vibrancySatTried = true
            vibrancySatFilter = GlassRuntimeEffects.createVibrancyFilter()
        }
        val vib = vibrancySatFilter ?: return  // 不支持：保持线性滤镜
        val factor = saturation / 100f
        if (!paintFilterIsVibrancy || vibrancySatFor != factor) {
            vib.setFloatUniform("satFactor", factor)
            // 重新赋值触发 Paint 重新快照滤镜（仅换 uniform 不重挂不生效）
            paint.colorFilter = vib
            paintFilterIsVibrancy = true
            vibrancySatFor = factor
        }
    }
    
    private fun lensPathLikely(): Boolean =
        useShaderPipeline && useHardwareBlurWhenPossible && customBackdropCapture == null &&
            effectiveApiLevel >= Build.VERSION_CODES.TIRAMISU && lensRenderer?.isAvailable != false

    /**
     * 更新阴影效果
     */
    private fun updateShadow() {
        val shadowRadius = if (overLight) 70f else 40f
        val shadowAlpha = if (overLight) 0.75f else 0.25f
        
        shadowPaint.color = Color.argb((shadowAlpha * 255).toInt(), 0, 0, 0)
        shadowPaint.maskFilter = BlurMaskFilter(shadowRadius, BlurMaskFilter.Blur.NORMAL)
    }
    
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)

        // 更新圆角裁剪路径
        updateClipPath()
    }

    /**
     * 更新圆角裁剪路径
     */
    private fun updateClipPath() {
        if (width > 0 && height > 0) {
            clipPath.reset()
            val rect = extendFlatEdges(RectF(0f, 0f, width.toFloat(), height.toFloat()))
            clipPath.addRoundRect(rect, cornerRadiiPx(), Path.Direction.CW)
        }
    }
    
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (!BackdropCapture.isRecording) {
            if (!glassOnly) backdropVersion++  // the framework asked (shown again, laid out)
            glassOnly = false
        }
        behind = null
        if (width <= 0 || height <= 0) return

        // ✅ 实测帧率统计（每秒结算一次）
        if (collectFrameStats) {
            val now = System.nanoTime()
            if (fpsWindowStartNs == 0L) fpsWindowStartNs = now
            fpsFrameCount++
            val elapsed = now - fpsWindowStartNs
            if (elapsed >= 1_000_000_000L) {
                measuredFps = (fpsFrameCount * 1_000_000_000L / elapsed).toInt()
                fpsFrameCount = 0
                fpsWindowStartNs = now
            }
        }

        // 按压/弹性缩放通过 View 变换属性应用（见 applyGlassScale），不在这里做
        // canvas.scale：onDraw 画布已被裁剪到视图边界，画布缩放超过 1 时（拖拽弹性
        // 拉伸）左右边缘会被切掉；View 变换在裁剪之后应用，可安全溢出布局边界，
        // 且子内容（文字等）会跟随一起缩放

        // 绘制阴影
        drawShadow(canvas)

        // 绘制玻璃效果
        drawGlassEffect(canvas)
        registerBackdropScrollListener()  // the source may have come to its window after the glass
        watch.onDrawn(if (behind != null || enableDynamicBackground) backdropView else null)
        if (keepsDrawing) invalidate()
        (backdropUnderlay as? GlassAttachable)?.onGlassDrawn()
    }

    /**
     * 绘制阴影（可选）
     */
    private fun drawShadow(canvas: Canvas) {
        if (!enableShadow) return  // ✅ 如果禁用阴影，直接返回

        val shadowOffset = if (overLight) 16f else 12f
        val rect = RectF(0f, shadowOffset, width.toFloat(), height.toFloat() + shadowOffset)
        shapePath.reset()
        shapePath.addRoundRect(rect, cornerRadiiPx(), Path.Direction.CW)
        canvas.drawPath(shapePath, shadowPaint)
    }
    
    /**
     * 绘制玻璃效果（同步渲染版 - 稳定无闪烁）
     */
    private fun drawGlassEffect(canvas: Canvas) {
        // ✅ 同步渲染，避免 Bitmap 生命周期问题
        val bounds = boundsRect
        bounds.set(0f, 0f, width.toFloat(), height.toFloat())
        val calculatedBlurRadius = (if (overLight) 12f else 4f) + blurAmount * 32f

        // ✅ 无障碍降级：不透明材质（Reduce Transparency）
        if (shouldRenderOpaque()) {
            drawOpaqueFallback(canvas)
            return
        }

        // ✅ API 33+ 统一透镜管线（Liquid Glass 2.0：折射+色散+高光+融合）
        if (tryDrawLensGlass(canvas, calculatedBlurRadius)) {
            // 边缘高光由着色器的法线光照完成，无需 Kotlin 层描边
            cpuGlass.release()
            return
        }

        // ✅ API 31+ 旧 GPU 快速路径（模糊+饱和度，零拷贝）
        if (tryDrawHardwareBlur(canvas, calculatedBlurRadius)) {
            cpuGlass.releaseImages()
            drawTint(canvas)
            if (enableEdgeHighlight) {
                drawEdgeHighlight(canvas, bounds)
            }
            return
        }

        // 绘制结果（应用圆角裁剪 + 饱和度滤镜；放大回原始尺寸）
        renderCpuGlass(calculatedBlurRadius)?.let {
            val saveCount = canvas.save()
            canvas.clipPath(clipPath)
            applySaturationFilter(canvas.isHardwareAccelerated)
            canvas.save()
            val unscale = 1f / cpuGlass.scale
            canvas.scale(unscale, unscale)
            canvas.drawBitmap(it, 0f, 0f, paint)
            canvas.restore()
            canvas.restoreToCount(saveCount)
            drawTint(canvas)
        }

        // ✅ 绘制边缘高光效果
        if (enableEdgeHighlight) {
            drawEdgeHighlight(canvas, bounds)
        }
    }

    // ==================== 透镜管线（Liquid Glass 2.0） ====================

    /**
     * 尝试走 API 33+ 统一透镜着色器管线
     *
     * 覆盖：模糊、饱和度、SDF 折射、色散、法线边缘亮线（左上 / 右下两道对称瓣，
     * 传感器光源）、自适应染色、Clear 压暗、按压液态、双形状 smin 融合。
     * 自定义背景捕获仍走 CPU 管线。
     *
     * @return true 表示已完成绘制
     */
    private fun tryDrawLensGlass(canvas: Canvas, blurRadius: Float): Boolean {
        if (!useShaderPipeline || !useHardwareBlurWhenPossible) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (debugApiLevelCap < Build.VERSION_CODES.TIRAMISU) return false
        if (!GlassLensRenderer.isSupported()) return false
        if (!canvas.isHardwareAccelerated) return false
        if (customBackdropCapture != null) return false

        val renderer = lensRenderer ?: GlassLensRenderer().also { lensRenderer = it }
        if (!renderer.isAvailable) return false

        val startNs = System.nanoTime()

        val w = width.toFloat()
        val h = height.toFloat()

        // —— 形状（主形状默认充满视图） ——
        val p1 = primaryShape
        val s1cx = p1?.centerX() ?: (w / 2f)
        val s1cy = p1?.centerY() ?: (h / 2f)
        val s1hw = ((p1?.width() ?: w) / 2f).coerceAtLeast(1f)
        val s1hh = ((p1?.height() ?: h) / 2f).coerceAtLeast(1f)
        // 主形状圆角：自定义形状用统一半径，充满视图时走逐角半径
        val rCap = min(s1hw, s1hh)
        val r1TL: Float
        val r1TR: Float
        val r1BR: Float
        val r1BL: Float
        if (p1 != null) {
            val r = primaryShapeCorner.coerceIn(0f, rCap)
            r1TL = r
            r1TR = r
            r1BR = r
            r1BL = r
        } else {
            r1TL = cornerTL.coerceIn(0f, rCap)
            r1TR = cornerTR.coerceIn(0f, rCap)
            r1BR = cornerBR.coerceIn(0f, rCap)
            r1BL = cornerBL.coerceIn(0f, rCap)
        }

        val p2 = secondaryShape
        val s2hw = if (p2 != null) (p2.width() / 2f).coerceAtLeast(1f) else 0f
        val s2hh = if (p2 != null) (p2.height() / 2f).coerceAtLeast(1f) else 0f
        val r2 = if (p2 != null) secondaryShapeCorner.coerceIn(0f, min(s2hw, s2hh)) else 0f

        // —— 尺寸自适应：按最小形状的短边钳斜面 / 折射 / 高光辉光带。
        // 默认值是给大面板定的，小控件照搬整块都是边缘带；短边够大时碰不到上限 ——
        val press = (pressDepth * 100f).toInt() / 100f
        val shortSide = 2f * (if (p2 != null) min(min(s1hw, s1hh), min(s2hw, s2hh)) else min(s1hw, s1hh))
        val falloff = (refractionFalloff * 100f).toInt() / 100f
        val bevelEff: Float
        var refractEff: Float
        val rimBandMax: Float
        if (adaptiveLensScale) {
            bevelEff = GlassGeometry.bevel(bevelWidth, shortSide)
            refractEff = min(refractionHeight, GlassGeometry.refractCap(shortSide, resources.displayMetrics.density))
            rimBandMax = GlassGeometry.rimBand(shortSide)
        } else {
            bevelEff = bevelWidth
            refractEff = refractionHeight
            rimBandMax = GlassGeometry.RIM_BAND_PX
        }
        if (refractionNoFold) refractEff = min(refractEff, GlassGeometry.noFoldCap(bevelEff, falloff, press))

        // —— 透镜形状：平边方向把矩形推到视图外，那条边上就没有斜面 ——
        var l1cx = s1cx
        var l1cy = s1cy
        var l1hw = s1hw
        var l1hh = s1hh
        if (hasFlatEdges) {
            val half = flatEdgeExtend / 2f
            if (flatTop) { l1cy -= half; l1hh += half }
            if (flatBottom) { l1cy += half; l1hh += half }
            if (flatLeft) { l1cx -= half; l1hw += half }
            if (flatRight) { l1cx += half; l1hw += half }
        }

        // —— 色散：色差/色散任一开启即生效，量级沿用对应滑杆 ——
        val disp = when {
            enableChromaticDispersion ->
                (dispersionStrength * (dispersionGain / 7f)).coerceIn(0f, 0.9f)
            enableChromaticAberration && aberrationIntensity > 0f ->
                (dispersionStrength * (aberrationIntensity / 2f)).coerceIn(0f, 0.9f)
            else -> 0f
        }

        // —— 高光：沿用边缘高光开关/不透明度，乘材质增益 ——
        val spec = if (enableEdgeHighlight) (edgeHighlightOpacity / 100f) * material.specBoost else 0f

        // —— 光源方向（量化到 0.005，避免静止时反复重建 effect） ——
        val sensorActive = enableSensorHighlight && !a11yReducedMotion && !a11yPowerSave
        val lx: Float
        val ly: Float
        if (sensorActive) {
            lx = (LightSourceController.lightDirX * 200f).toInt() / 200f
            ly = (LightSourceController.lightDirY * 200f).toInt() / 200f
        } else {
            lx = LightSourceController.DEFAULT_X
            ly = LightSourceController.DEFAULT_Y
        }

        // —— 模糊半径 × 材质缩放（量化到 0.5px） ——
        val radius = if (enableBackdropBlur) {
            ((blurRadius * material.blurScale) * 2f).toInt() / 2f
        } else {
            0f
        }

        // —— 按压/触摸（量化到 0.01） ——
        val tAmp = if (isPressed || press > 0f) press else 0f
        val tx = if (tAmp > 0f) (touchX * 2f).toInt() / 2f else 0f
        val ty = if (tAmp > 0f) (touchY * 2f).toInt() / 2f else 0f

        val rimSoft = (edgeSoftness * 2f).toInt() / 2f
        val blurScale = GlassGeometry.recordScale(GlassGeometry.effectSigma(radius))

        // —— 染色：Regular + 自适应时改走着色器内逐像素染色；tint 固定传 0，
        // 避免亮度采样 tick 更新全局染色触发无意义的 effect 重建 ——
        val adaptivePerPixel = material.adaptiveTint && enableAdaptiveTint

        val params = GlassLensRenderer.LensParams(
            blurRadius = GlassGeometry.scaledBlurRadius(radius, blurScale),
            shape1CX = s1cx, shape1CY = s1cy, shape1HW = s1hw, shape1HH = s1hh,
            radius1TL = r1TL, radius1TR = r1TR, radius1BR = r1BR, radius1BL = r1BL,
            lens1CX = l1cx, lens1CY = l1cy, lens1HW = l1hw, lens1HH = l1hh,
            rimSoft = rimSoft,
            shape2CX = p2?.centerX() ?: 0f, shape2CY = p2?.centerY() ?: 0f,
            shape2HW = s2hw, shape2HH = s2hh, radius2 = r2,
            blendK = if (p2 != null) shapeBlendSmoothing else 0f,
            bevel = bevelEff,
            refract = refractEff,
            falloff = falloff,
            outward = refractionOutward,
            rimBandMax = rimBandMax,
            dispersion = disp,
            lightX = lx, lightY = ly,
            spec = spec,
            tint = if (adaptivePerPixel) 0 else currentTintColor(),
            adaptiveTint = adaptivePerPixel,
            glassTint = effectiveGlassTint,
            dim = material.dimAmount,
            saturation = saturation,
            press = press,
            touchX = tx, touchY = ty, touchAmp = tAmp,
            backdropScale = blurScale
        )

        // 向外折射时录制区要盖住折射的最大采样距离（按压时多出的 60% 不算，越界由采样安全区兜底）
        val ok = renderer.draw(canvas, this, params, GlassGeometry.lensMargin(radius, GlassGeometry.reach(params)))

        if (ok) {
            behind = renderer.backdrop
            publishStats("GPU Lens", startNs)
        }
        return ok
    }

    /**
     * 回退管线（旧 GPU / CPU）的染色：自适应 / 材质染色、压暗层、本体染色，顺序与透镜着色器一致
     *
     * 透镜着色器里的"吸收 + 散射"这里用同色平涂近似：色相与强度一致，
     * 暗部层次会比透镜管线平一些。
     */
    private fun drawTint(canvas: Canvas) {
        // API 36+ 硬件画布：RuntimeXfermode 按局部亮度逐像素染色（与透镜管线同一条曲线），否则用全局染色
        val adaptive = material.adaptiveTint && enableAdaptiveTint && canvas.isHardwareAccelerated &&
            GlassRuntimeEffects.isSupported && debugApiLevelCap >= Build.VERSION_CODES.BAKLAVA
        if (adaptive && !adaptiveTintBlenderTried) {
            adaptiveTintBlenderTried = true
            adaptiveTintBlender = GlassRuntimeEffects.createAdaptiveTintBlender()
        }
        val blender = if (adaptive) adaptiveTintBlender else null
        if (blender != null) {
            tintOverlayPaint.xfermode = blender
            fill(canvas, Color.WHITE)
            tintOverlayPaint.xfermode = null
        } else {
            fill(canvas, currentTintColor())
        }
        fill(canvas, Color.argb((material.dimAmount * 255f).roundToInt(), 0, 0, 0))
        fill(canvas, effectiveGlassTint)
    }

    private fun fill(canvas: Canvas, color: Int) {
        if (Color.alpha(color) == 0) return
        tintOverlayPaint.color = color
        canvas.drawPath(clipPath, tintOverlayPaint)
    }

    /**
     * 当前染色：自适应（亮度采样）或材质基础染色
     */
    private fun currentTintColor(): Int {
        if (material.adaptiveTint && enableAdaptiveTint) {
            return adaptiveTintColor
        }
        return if (overLight) 0x33000000 else material.baseTint
    }

    // ==================== 亮度自适应 ====================

    /**
     * 亮度样本回调（EMA 平滑后）：更新染色，越过明暗阈值时通知宿主
     */
    private fun onLuminanceSample(luminance: Float) {
        // 暗背景 → 白染色提亮玻璃；亮背景 → 黑染色压暗（保前景可读性）
        adaptiveTintColor = LuminanceLevel.tint(luminance)
        // The lens tints every pixel by its own luminance; everything else draws this colour
        var visible = adaptiveTintColor != lastAppliedTint && !lensPathLikely()
        lastAppliedTint = adaptiveTintColor
        val meter = luminanceMeter
        if (meter != null && meter.isOverLight != adaptiveOverLight) {
            adaptiveOverLight = meter.isOverLight
            onAppearanceChanged(adaptiveOverLight)
            glassAppearanceListener?.invoke(adaptiveOverLight)
            visible = true
        }
        // Another brightness is another backdrop, which a capture in pixels only shows once it is made again
        if (visible) if (behind == null) invalidate() else redraw()
    }

    private fun updateAdaptiveMeter() {
        val want = isAttachedToWindow && enableAdaptiveTint && material.adaptiveTint
        if (want) {
            val meter = luminanceMeter
                ?: BackdropLuminanceMeter(this) { onLuminanceSample(it) }.also { luminanceMeter = it }
            meter.intervalMs = if (a11yPowerSave) 1000L else 350L
            meter.start()
        } else {
            luminanceMeter?.stop()
        }
    }

    // ==================== 传感器光源 ====================

    /** 视图、所有祖先和窗口都可见；看不见的玻璃不占用传感器 */
    private var onScreen = false

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        Contents.glassCameOrWent()
        onScreen = isVisible
        updateSensorRegistration()
    }

    private fun updateSensorRegistration() {
        val want = isAttachedToWindow && onScreen && enableSensorHighlight && useShaderPipeline &&
            useHardwareBlurWhenPossible &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            debugApiLevelCap >= Build.VERSION_CODES.TIRAMISU &&
            GlassLensRenderer.isSupported() &&
            !a11yReducedMotion && !a11yPowerSave
        if (want) {
            LightSourceController.register(this)
        } else {
            LightSourceController.unregister(this)
        }
    }

    // ==================== 无障碍降级 ====================

    /**
     * 重新查询系统无障碍/省电状态（attach 时自动调用；设置变化后宿主可主动调用）
     */
    fun refreshAccessibilityState() {
        a11yReducedTransparency = GlassAccessibility.prefersReducedTransparency(context)
        a11yReducedMotion = GlassAccessibility.prefersReducedMotion(context)
        a11yPowerSave = GlassAccessibility.isPowerSaveMode(context)
        updateSensorRegistration()
        updateAdaptiveMeter()
        redraw()
    }

    private fun shouldRenderOpaque(): Boolean = when (accessibilityMode) {
        GlassAccessibilityMode.FORCE_OPAQUE -> true
        GlassAccessibilityMode.FORCE_FULL -> false
        GlassAccessibilityMode.AUTO -> a11yReducedTransparency
    }

    /**
     * 不透明降级材质：实底圆角矩形 + 细边框（保证高对比度需求下的可读性）
     */
    private fun drawOpaqueFallback(canvas: Canvas) {
        val over = isOverLightBackground
        val base = if (over) 0xFFF2F2F6.toInt() else 0xFF2A2A2E.toInt()
        // 染色过的玻璃降级后仍保留色相，否则一开「减少透明度」整套配色就全灰了；
        // 混合比例压到 0.45 以内，不让任意颜色把对比度吃掉
        val tint = effectiveGlassTint
        opaquePaint.color = blendOpaque(base, tint, Color.alpha(tint) / 255f * 0.45f)
        opaqueBorderPaint.color = if (over) 0x33000000 else 0x40FFFFFF
        val rect = RectF(0.75f, 0.75f, width - 0.75f, height - 0.75f)
        shapePath.reset()
        shapePath.addRoundRect(rect, cornerRadiiPx(0.75f), Path.Direction.CW)
        canvas.drawPath(shapePath, opaquePaint)
        canvas.drawPath(shapePath, opaqueBorderPaint)
    }

    /** 把染色按比例混进不透明底色（结果恒为不透明） */
    private fun blendOpaque(base: Int, tint: Int, ratio: Float): Int {
        if (ratio <= 0f) return base
        val k = ratio.coerceIn(0f, 1f)
        fun mix(b: Int, t: Int) = (b + (t - b) * k).roundToInt().coerceIn(0, 255)
        return Color.argb(
            255,
            mix(Color.red(base), Color.red(tint)),
            mix(Color.green(base), Color.green(tint)),
            mix(Color.blue(base), Color.blue(tint))
        )
    }

    /**
     * 尝试走 API 31+ 的全 GPU 渲染路径
     *
     * 覆盖范围：
     * - API 31+：背景模糊 + 饱和度（RenderEffect）
     * - API 33+：额外支持色差（RuntimeShader，与 CPU 实现同一套位移贴图算法）
     * - 色散、自定义背景捕获仍走 CPU 管线
     *
     * 满足条件时不产生任何 Bitmap 分配与 CPU 像素处理。
     *
     * @return true 表示已完成绘制，调用方无需再走 CPU 管线
     */
    private fun tryDrawHardwareBlur(canvas: Canvas, blurRadius: Float): Boolean {
        if (!useHardwareBlurWhenPossible) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        if (debugApiLevelCap < Build.VERSION_CODES.S) return false
        if (!canvas.isHardwareAccelerated) return false
        if (enableChromaticDispersion) return false
        if (customBackdropCapture != null) return false

        // 色差：API 33+ 用 RuntimeShader 在 GPU 上完成；32 及以下回退 CPU
        val wantsAberration = enableChromaticAberration && aberrationIntensity > 0f
        var aberrationParams: HardwareBackdropBlur.AberrationParams? = null
        if (wantsAberration) {
            if (!HardwareBackdropBlur.supportsRuntimeShader()) return false
            if (debugApiLevelCap < Build.VERSION_CODES.TIRAMISU) return false
            val map = cpuGlass.map(displacementMode, width, height)
            aberrationParams = HardwareBackdropBlur.AberrationParams(
                displacementMap = map,
                displacementScale = effectiveDisplacement,
                redOffset = aberrationRedOffset * aberrationIntensity,
                greenOffset = aberrationGreenOffset * aberrationIntensity,
                blueOffset = aberrationBlueOffset * aberrationIntensity
            )
        }

        val startNs = System.nanoTime()

        val renderer = hardwareBlur ?: HardwareBackdropBlur().also { hardwareBlur = it }
        renderer.debugApiLevelCap = debugApiLevelCap
        val effectiveRadius = if (enableBackdropBlur) blurRadius else 0f
        val ok = renderer.draw(canvas, this, effectiveRadius, saturation, clipPath, aberrationParams)

        if (ok) {
            behind = renderer.backdrop
            publishStats(if (aberrationParams != null) "GPU Blur+CA" else "GPU Blur", startNs)
        }
        return ok
    }

    /**
     * 绘制边缘高光效果
     */
    private fun drawEdgeHighlight(canvas: Canvas, bounds: RectF) {
        edgeHighlightEffect.draw(
            canvas = canvas,
            bounds = extendFlatEdges(bounds),
            cornerRadii = cornerRadiiPx(),
            mouseOffset = touchOffset,
            overLight = overLight,
            borderWidth = edgeHighlightBorderWidth,
            opacity = edgeHighlightOpacity,
            apiLevelCap = debugApiLevelCap
        )
    }
    
    /**
     * Your own backdrop instead of what the view tree draws behind the glass: [capture] gets the view's
     * bounds and returns a bitmap to stretch over them, which stays yours. Forces the CPU pipeline; prefer
     * [backdropSource]. Called whenever the glass is invalidated. null goes back to the view tree.
     */
    fun setCustomBackdropCapture(capture: ((RectF) -> Bitmap?)?) {
        customBackdropCapture = capture
        invalidate()
    }

    // What the CPU pipeline's last capture saw
    private var capturedVersion = -1
    private var capturedSource: View? = null
    private val capturedOffset = IntArray(2)
    private val offset = IntArray(2)

    /** Runs the classic CPU pipeline ([CpuGlass]): capture, blur, aberration or dispersion. */
    private fun renderCpuGlass(blurRadius: Float): Bitmap? {
        val start = System.nanoTime()
        val source = backdropView
        if (source != null) BackdropCapture.offset(this, source, offset)
        val fresh = capturedVersion == backdropVersion && capturedSource === source &&
            capturedOffset[0] == offset[0] && capturedOffset[1] == offset[1]
        capturedVersion = backdropVersion
        capturedSource = source
        capturedOffset[0] = offset[0]
        capturedOffset[1] = offset[1]

        val look = cpuLook(blurRadius)
        cpuGlass.render(width, height, look, fresh) { canvas ->
            val custom = customBackdropCapture
            if (custom != null) {
                cpuGlass.drawCustom(canvas, custom(RectF(boundsRect)), boundsRect)
            } else if (source != null) {
                canvas.translate(-offset[0].toFloat(), -offset[1].toFloat())
                isCapturingBackdrop = true
                try {
                    backdropCapture.draw(canvas, source, this, backdropUnderlay)
                } finally {
                    isCapturingBackdrop = false
                }
            }
        }
        publishStats(
            when (look.effect) {
                is CpuGlass.Dispersion -> "Dispersion"
                is CpuGlass.Aberration -> "Aberration"
                null -> "None"
            },
            start, cpuGlass.captureNs, cpuGlass.blurNs, cpuGlass.effectNs,
            CpuGlass.bufferSize(width, look.scale), CpuGlass.bufferSize(height, look.scale)
        )
        return cpuGlass.result
    }

    private fun cpuLook(blurRadius: Float): CpuGlass.Look {
        val sigma = if (enableBackdropBlur) CpuGlass.sigma(blurRadius) else 0f
        var scale = min(globalDownsampleFactor, GlassGeometry.recordScale(sigma))
        val effect = when {
            enableChromaticDispersion -> {
                scale = min(scale, dispersionDownsample)
                CpuGlass.Dispersion(dispersionThickness, dispersionFactor, dispersionGain)
            }
            enableChromaticAberration && aberrationIntensity > 0f -> {
                scale = min(scale, aberrationDownsample)
                CpuGlass.Aberration(
                    displacementMode, effectiveDisplacement,
                    aberrationRedOffset * aberrationIntensity,
                    aberrationGreenOffset * aberrationIntensity,
                    aberrationBlueOffset * aberrationIntensity
                )
            }
            else -> null
        }
        return CpuGlass.Look(sigma, highQualityBlur, effect, scale, scale * GlassGeometry.blurScale(sigma * scale))
    }

    /** [displacementScale] as drawn: half over a light backdrop. */
    private val effectiveDisplacement: Float
        get() = if (overLight) displacementScale * 0.5f else displacementScale

    private fun publishStats(
        effectName: String,
        startNs: Long,
        captureNs: Long = 0L,
        blurNs: Long = 0L,
        effectNs: Long = 0L,
        processedWidth: Int = width,
        processedHeight: Int = height
    ) {
        if (!collectFrameStats) return
        val totalNs = System.nanoTime() - startNs
        val stats = FrameStats(
            captureMs = captureNs / 1e6f,
            blurMs = blurNs / 1e6f,
            effectMs = effectNs / 1e6f,
            finalizeMs = 0f,
            totalMs = totalNs / 1e6f,
            effectName = effectName,
            blurRecomputed = blurNs > 0L,
            effectRecomputed = effectNs > 0L,
            processedWidth = processedWidth,
            processedHeight = processedHeight,
            drawFps = measuredFps
        )
        lastFrameStats = stats
        frameStatsListener?.invoke(stats)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                touchX = event.x
                touchY = event.y
                isPressed = true
                updateTouchOffset(event.x, event.y)
                if (enablePressEffect) {
                    animateScale(true)
                    animatePress(true)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                touchX = event.x
                touchY = event.y
                updateTouchOffset(event.x, event.y)
                if (enablePressEffect) {
                    updateElasticScale()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                touchOffset.set(0f, 0f)
                // 无条件归位：即使按住期间效果被关闭，也不能卡在缩放状态
                animateScale(false)
                animatePress(false)
                // 事件被这里消费了，不自己派发的话 OnClickListener 永远不会触发；
                // 手指移出视图后抬起视为取消，与标准 Button 行为一致
                if (event.action == MotionEvent.ACTION_UP && isClickable &&
                    event.x in 0f..width.toFloat() && event.y in 0f..height.toFloat()
                ) {
                    performClick()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /**
     * 按压液态动画：驱动透镜管线的 press/touch uniform
     * （按下时折射增强 + 手指下方局部凸起，松开时回弹）
     */
    private fun animatePress(pressed: Boolean) {
        if (a11yReducedMotion) {
            // 减弱动效：直接跳变，不做过渡
            pressDepth = if (pressed) 1f else 0f
            redraw()
            return
        }
        pressAnimator?.cancel()
        pressAnimator = ValueAnimator.ofFloat(pressDepth, if (pressed) 1f else 0f).apply {
            duration = if (pressed) 180 else 320
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                pressDepth = it.animatedValue as Float
                redraw()
            }
            start()
        }
    }

    /**
     * 更新触摸偏移量（归一化到 -100 到 100）
     * 用于边缘高光的动态渐变效果
     */
    private fun updateTouchOffset(x: Float, y: Float) {
        // 归一化到 -100 到 100（拖出视图外算在边上）
        touchOffset.set((x / width * 200f - 100f).coerceIn(-100f, 100f), (y / height * 200f - 100f).coerceIn(-100f, 100f))
    }
    
    /**
     * 合成缩放并应用到 View 变换属性（setScaleX/setScaleY）
     *
     * 不用 onDraw 里的 canvas.scale：视图画布被裁剪到自身边界，缩放超过 1 时
     * 边缘会被切掉。View 变换在裁剪之后由父视图应用，可以安全溢出布局边界。
     */
    private fun applyGlassScale() {
        scaleX = basePressScale * stretchScaleX
        scaleY = basePressScale * stretchScaleY
    }

    /**
     * 更新弹性缩放
     * 对应 React 版本的 calculateElasticScale
     */
    private fun updateElasticScale() {
        val centerX = width / 2f
        val centerY = height / 2f

        val deltaX = touchX - centerX
        val deltaY = touchY - centerY
        val centerDistance = sqrt(deltaX * deltaX + deltaY * deltaY)

        if (centerDistance < 1f) {
            stretchScaleX = 1f
            stretchScaleY = 1f
            applyGlassScale()
            return
        }

        val normalizedX = deltaX / centerDistance
        val normalizedY = deltaY / centerDistance
        val stretchIntensity = min(centerDistance / 300f, 1f) * elasticity

        stretchScaleX = max(0.8f, 1f + abs(normalizedX) * stretchIntensity * 0.3f - abs(normalizedY) * stretchIntensity * 0.15f)
        stretchScaleY = max(0.8f, 1f + abs(normalizedY) * stretchIntensity * 0.3f - abs(normalizedX) * stretchIntensity * 0.15f)

        applyGlassScale()
        redraw()
    }

    /**
     * 按压缩放动画：按下缩到 [pressScale]，松开回到 1
     *
     * 只驱动 basePressScale，弹性拉伸由 updateElasticScale 独立驱动、
     * 二者相乘合成——避免旧实现里动画和拖拽互相覆盖同一个值导致的抖动；
     * 松手时弹性拉伸随同一动画平滑归位
     */
    private fun animateScale(pressed: Boolean) {
        scaleAnimator?.cancel()

        val target = if (pressed) pressScale else 1f
        val startBase = basePressScale
        val startStretchX = stretchScaleX
        val startStretchY = stretchScaleY

        scaleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                basePressScale = startBase + (target - startBase) * f
                if (!pressed) {
                    stretchScaleX = startStretchX + (1f - startStretchX) * f
                    stretchScaleY = startStretchY + (1f - startStretchY) * f
                }
                applyGlassScale()
                redraw()
            }
            start()
        }
    }
    
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()

        // 查询无障碍/省电状态（内部会按需注册传感器光源、启动亮度采样）
        refreshAccessibilityState()

        // XML 指定的背景来源：整棵树 inflate 完才能按 id 找到，放到挂载时解析
        if (backdropSource == null && pendingBackdropSourceId != 0) {
            val id = pendingBackdropSourceId
            rootView?.findViewById<View>(id)?.let { backdropSource = it }
                ?: Log.w(TAG, "backdropSourceId 未在视图树中找到，回退直接父容器")
            pendingBackdropSourceId = 0
        }
        registerBackdropScrollListener()
        watch.start(this)
        (backdropUnderlay as? GlassAttachable)?.attach(this)

        // 重新挂载后所有缓存已被清空，标记脏并重启重绘
        invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()

        // ✅ 清理所有缓存和资源
        scaleAnimator?.cancel()
        pressAnimator?.cancel()
        // 动画中途 detach 时归位缩放/按压状态，重挂载后不残留形变
        basePressScale = 1f
        stretchScaleX = 1f
        stretchScaleY = 1f
        applyGlassScale()
        pressDepth = 0f

        // 注销传感器光源与亮度采样
        LightSourceController.unregister(this)
        luminanceMeter?.stop()

        // 解绑背景来源的滚动监听（backdropSource 引用保留，重新挂载后自动恢复）
        unregisterBackdropScrollListener()
        watch.stop()
        behind = null
        (backdropUnderlay as? GlassAttachable)?.detach(this)

        // 清理透镜渲染器
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            lensRenderer?.release()
        }
        lensRenderer = null

        // 清理 GPU 渲染器
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hardwareBlur?.release()
        }
        hardwareBlur = null

        cpuGlass.release()
        capturedSource = null
    }
}

/** A setting that redraws the glass when its value changes; [fix] brings a new value into range. */
private class Redraws<T>(private var value: T, private val fix: (T) -> T) {
    operator fun getValue(view: LiquidGlassView, property: KProperty<*>): T = value
    operator fun setValue(view: LiquidGlassView, property: KProperty<*>, value: T) {
        val fixed = fix(value)
        if (fixed == this.value) return
        this.value = fixed
        view.redraw()
    }
}

private fun <T> redraws(initial: T) = Redraws(initial) { it }

/** Any number; what isn't one (NaN, infinity) becomes [initial]. */
private fun redraws(initial: Float) = Redraws(initial) { if (it.isFinite()) it else initial }

/** Clamped to [lo]..[hi]; NaN, which no comparison would catch, becomes [initial]. */
private fun redraws(initial: Float, lo: Float, hi: Float) =
    Redraws(initial) { if (it.isNaN()) initial else it.coerceIn(lo, hi) }
