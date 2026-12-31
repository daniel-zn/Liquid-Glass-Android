/**
 * API 31+ 的全 GPU 背景渲染器（不用透镜着色器时）：背景录制（[BackdropNode]）→ 模糊 → 色差（API 33+
 * RuntimeShader）→ 饱和度。色差与 CPU 实现（glass.cpp 的 aberrate）用同一张位移贴图、同一套公式。
 */
package com.danielzn.liquidglass

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Path
import android.graphics.RenderEffect
import android.graphics.RuntimeColorFilter
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi

@RequiresApi(Build.VERSION_CODES.S)
internal class HardwareBackdropBlur {

    companion object {
        /** 色差 RuntimeShader 需要 API 33+ */
        fun supportsRuntimeShader(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        /**
         * 色差 AGSL 着色器
         *
         * R/G 128 是零位移：(byte - 128) / 255 * displacementScale 像素；通道偏移沿位移方向，已含 intensity
         */
        private const val ABERRATION_AGSL = """
            uniform shader content;
            uniform shader dispMap;
            uniform float displacementScale;
            uniform float2 size;
            uniform float3 channelOffsets;

            half4 main(float2 coord) {
                half4 m = dispMap.eval(coord);
                float2 base = (float2(m.rg) - 128.0 / 255.0) * displacementScale;
                // 通道偏移沿位移方向应用（标量直接相加会广播成 45° 对角偏移）
                float bl = length(base);
                float2 dir = float2(0.0);
                if (bl > 0.001) {
                    dir = base / bl;
                }
                // 背景之外没有内容（读到的是透明黑），重复边缘像素，与 CPU 管线一致
                float2 hi = size - 0.5;
                half r = content.eval(clamp(coord + base + dir * channelOffsets.x, float2(0.5), hi)).r;
                half g = content.eval(clamp(coord + base + dir * channelOffsets.y, float2(0.5), hi)).g;
                half b = content.eval(clamp(coord + base + dir * channelOffsets.z, float2(0.5), hi)).b;
                half a = content.eval(coord).a;
                return half4(r, g, b, a);
            }
        """
    }

    /**
     * 色差参数（null = 不启用色差）
     *
     * @param displacementMap 位移贴图，与视图同尺寸（R=dx, G=dy，128 为零位移）
     * @param displacementScale 位移缩放（overLight 时调用方应减半）
     * @param redOffset 红色通道偏移（已乘 intensity）
     * @param greenOffset 绿色通道偏移（已乘 intensity）
     * @param blueOffset 蓝色通道偏移（已乘 intensity）
     */
    data class AberrationParams(
        val displacementMap: Bitmap,
        val displacementScale: Float,
        val redOffset: Float,
        val greenOffset: Float,
        val blueOffset: Float
    )

    private val backdrop = BackdropNode()

    /** 调试用 API 级别钳制（见 LiquidGlassView.debugApiLevelCap；影响 vibrancy 选择） */
    var debugApiLevelCap: Int = Int.MAX_VALUE

    // 仅参数变化时重建 RenderEffect
    private var lastBlurRadius = Float.NaN
    private var lastSaturation = Float.NaN
    private var lastAberration: AberrationParams? = null
    private var lastApiCap = Int.MAX_VALUE
    private var effectBuilt = false

    private var aberrationShader: RuntimeShader? = null

    // API 36+ vibrancy 饱和度滤镜（非线性；不支持时回退 ColorMatrix）
    private var vibrancyFilter: RuntimeColorFilter? = null

    /**
     * 绘制处理后的背景到目标画布
     *
     * @param canvas 目标画布（必须硬件加速）
     * @param glassView 玻璃视图（用于定位与跳过自绘）
     * @param blurRadius 模糊半径（像素，0 表示不模糊）
     * @param saturation 饱和度（100 = 原始）
     * @param clipPath 圆角裁剪路径
     * @param aberration 色差参数（null = 不启用；需 API 33+，否则忽略并返回 false）
     * @return 是否成功绘制；false 时调用方应回退到 CPU 管线
     */
    fun draw(
        canvas: Canvas,
        glassView: LiquidGlassView,
        blurRadius: Float,
        saturation: Float,
        clipPath: Path,
        aberration: AberrationParams? = null
    ): Boolean {
        if (!canvas.isHardwareAccelerated) return false
        if (aberration != null && !supportsRuntimeShader()) return false
        // 背景来源：默认直接父容器，setBackdropSource 后为指定视图（可跨层级）
        val source = glassView.glassBackdropSource ?: return false
        val width = glassView.width
        val height = glassView.height
        if (width <= 0 || height <= 0) return false

        // Recorded and blurred as small as the radius allows; the effect chain only blurs when that is 1
        val scale = GlassGeometry.recordScale(GlassGeometry.effectSigma(blurRadius))
        val chainBlur = if (scale < 1f) 0f else blurRadius
        if (!effectBuilt ||
            chainBlur != lastBlurRadius ||
            saturation != lastSaturation ||
            aberration != lastAberration ||
            debugApiLevelCap != lastApiCap
        ) {
            backdrop.node.setRenderEffect(buildEffect(chainBlur, saturation, aberration))
            lastBlurRadius = chainBlur
            lastSaturation = saturation
            lastAberration = aberration
            lastApiCap = debugApiLevelCap
            effectBuilt = true
        }

        backdrop.locate(glassView, source, 0, 0)
        backdrop.update(glassView, glassView, source, width, height, 0, scale, GlassGeometry.scaledBlurRadius(blurRadius, scale))
        backdrop.node.setPosition(0, 0, width, height)

        val saveCount = canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRenderNode(backdrop.node)
        canvas.restoreToCount(saveCount)
        return true
    }

    /**
     * 构建效果链：模糊 → 色差 → 饱和度（内层先执行）
     */
    private fun buildEffect(
        blurRadius: Float,
        saturation: Float,
        aberration: AberrationParams?
    ): RenderEffect? {
        var effect: RenderEffect? = if (blurRadius > 0f) {
            RenderEffect.createBlurEffect(blurRadius, blurRadius, Shader.TileMode.CLAMP)
        } else {
            null
        }

        if (aberration != null && supportsRuntimeShader()) {
            val aberrationEffect = buildAberrationEffect(aberration)
            effect = if (effect != null) {
                RenderEffect.createChainEffect(aberrationEffect, effect)
            } else {
                aberrationEffect
            }
        }

        if (saturation != 100f) {
            val satEffect = RenderEffect.createColorFilterEffect(
                saturationFilter(saturation / 100f)
            )
            effect = if (effect != null) {
                RenderEffect.createChainEffect(satEffect, effect)
            } else {
                satEffect
            }
        }

        return effect
    }

    /**
     * 饱和度滤镜：API 36+ 用 vibrancy（非线性，AGSL 颜色滤镜），
     * 以下版本回退线性 ColorMatrix。buildEffect 仅在参数变化时调用，
     * uniform 在 createColorFilterEffect 时被快照，复用实例安全。
     */
    private fun saturationFilter(factor: Float): ColorFilter {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            debugApiLevelCap >= Build.VERSION_CODES.BAKLAVA
        ) {
            val vib = vibrancyFilter ?: GlassRuntimeEffects.createVibrancyFilter()?.also { vibrancyFilter = it }
            if (vib != null) {
                vib.setFloatUniform("satFactor", factor)
                return vib
            }
        }
        return ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(factor) })
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun buildAberrationEffect(params: AberrationParams): RenderEffect {
        val shader = aberrationShader ?: RuntimeShader(ABERRATION_AGSL).also { aberrationShader = it }

        // Raw: numbers, not colours to convert to the window's colour space
        shader.setInputBuffer(
            "dispMap",
            BitmapShader(params.displacementMap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        )
        shader.setFloatUniform("displacementScale", params.displacementScale)
        shader.setFloatUniform("size", params.displacementMap.width.toFloat(), params.displacementMap.height.toFloat())
        shader.setFloatUniform(
            "channelOffsets",
            params.redOffset,
            params.greenOffset,
            params.blueOffset
        )

        return RenderEffect.createRuntimeShaderEffect(shader, "content")
    }

    fun release() {
        backdrop.release()
        aberrationShader = null
    }
}
