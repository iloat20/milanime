package com.milanime

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.util.Log

/**
 * 把 AGSL RuntimeShader 接到系统 backdrop 渲染链上。
 *
 * 链顺序（[RenderEffect.createChainEffect] 前一段先作用于背景内容）：
 * ```
 * backdrop 内容 → createBlurEffect（系统高斯模糊）→ 饱和度色调 ColorFilter
 *              → RuntimeShaderEffect(液态透镜：折射/色散/菲涅尔/sheen/tint)
 * ```
 * 模糊始终交给系统 RenderEffect；着色器只做单通道液态透镜，不自行模糊。
 *
 * 所有构造路径 try/catch：任何解析/着色器/API 异常都返回 null，由调用方回退
 * v0.9.84 的纯 blur + tint 路径，绝不允许 shader 问题导致键盘弹不出来。
 */
@Suppress("NewApi")
internal object LiquidGlassEffect {
    private const val TAG = "milanime"

    @Volatile
    private var prewarmed = false

    /** v0.9.285：tint 为普通 half4 uniform，按 4 个浮点分量写入（不能用 setColorUniform）。 */
    private fun applyTint(shader: RuntimeShader) {
        shader.setFloatUniform(
            LiquidGlassShader.UNIFORM_TINT,
            LiquidGlassShader.TINT_R,
            LiquidGlassShader.TINT_G,
            LiquidGlassShader.TINT_B,
            LiquidGlassShader.TINT_A,
        )
    }

    /**
     * 键盘初始化阶段异步调用一次：构造 RuntimeShader 并喂一遍默认 uniform，
     * 触发源码解析/预热；任何异常吞掉，绝不影响弹键盘。
     */
    fun prewarm() {
        if (prewarmed) return
        prewarmed = true
        try {
            val shader = RuntimeShader(LiquidGlassShader.SOURCE)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_VIEW_SIZE, 1f, 1f)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_CORNER_RADIUS, 1f)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_EDGE_BAND, 24f)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_REFRACTION, 1f)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_DISPERSION, 1f)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_FRESNEL, 1f)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_SHEEN, 1f)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_LENS_MAGNIFY, 0.035f)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_TOUCH_POINT, 0.5f, 0.5f)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_TOUCH_STRENGTH, 0f)
            applyTint(shader)
        } catch (t: Throwable) {
            Log.w(TAG, "液态玻璃着色器预热失败，回退纯模糊路径", t)
        }
    }

    /**
     * v0.9.278：链效果句柄——持有 RuntimeShader 引用，支持交互高光只更新 uniform
     * （coordinate 归一化到 0..1 视图 UV），不重建 RenderEffect / 不重新解析着色器。
     * RenderEffect 创建后 RuntimeShader uniform 变化在下一次绘制生效。
     */
    class ChainHandle internal constructor(
        val effect: RenderEffect,
        private val shader: RuntimeShader,
    ) {
        /** @param u/v 视图归一化坐标 0..1；strength 0..1（0 = 关闭交互光斑） */
        fun setTouch(u: Float, v: Float, strength: Float) {
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_TOUCH_POINT, u, v)
            shader.setFloatUniform(
                LiquidGlassShader.UNIFORM_TOUCH_STRENGTH,
                strength.coerceIn(0f, 1f),
            )
        }
    }

    /**
     * 构造「blur → 色调 → runtimeShader」链效果（仅返回 RenderEffect，兼容旧调用方）。
     * @param params  当前降级档位参数；OFF 档或视图尺寸未就绪时返回 null。
     * @return 链效果；构造失败返回 null。
     */
    fun buildChain(
        radiusPx: Float,
        width: Int,
        height: Int,
        params: GlassEffectParams,
        saturation: Float,
        cornerRadiusPx: Float = 0f,
        edgeBandPx: Float = 0f,
    ): RenderEffect? = buildChainHandle(
        radiusPx, width, height, params, saturation, cornerRadiusPx, edgeBandPx,
    )?.effect

    /** 同 [buildChain]，但同时返回持有 RuntimeShader 的句柄供交互式 uniform 更新。 */
    fun buildChainHandle(
        radiusPx: Float,
        width: Int,
        height: Int,
        params: GlassEffectParams,
        saturation: Float,
        cornerRadiusPx: Float = 0f,
        edgeBandPx: Float = 0f,
    ): ChainHandle? {
        if (!params.shaderEnabled || width <= 0 || height <= 0 || radiusPx <= 0f) return null
        return try {
            val blur = RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
            val matrix = ColorMatrix().apply { setSaturation(saturation) }
            val tone = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix), blur)

            val shader = RuntimeShader(LiquidGlassShader.SOURCE)
            // uniform 在构造时一次性设置并随效果对象缓存，不做每帧重复设置
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_VIEW_SIZE, width.toFloat(), height.toFloat())
            // 圆角与边缘带由调用方按 19dp/10dp × density 传入（v0.9.276）；
            // 缺省时退回按视图短边估算，兼容旧调用方。
            val cornerPx = if (cornerRadiusPx > 0f) cornerRadiusPx else minOf(width, height) * 0.18f
            val bandPx = if (edgeBandPx > 0f) edgeBandPx else maxOf(14f, minOf(width, height) * 0.06f)
            shader.setFloatUniform(
                LiquidGlassShader.UNIFORM_CORNER_RADIUS,
                cornerPx.coerceAtLeast(1f),
            )
            shader.setFloatUniform(
                LiquidGlassShader.UNIFORM_EDGE_BAND,
                bandPx.coerceAtLeast(1f),
            )
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_REFRACTION, params.refraction)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_DISPERSION, params.dispersion)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_FRESNEL, params.fresnel)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_SHEEN, params.sheen)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_LENS_MAGNIFY, params.lensMagnify)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_TOUCH_POINT, 0.5f, 0.5f)
            shader.setFloatUniform(LiquidGlassShader.UNIFORM_TOUCH_STRENGTH, 0f)
            applyTint(shader)

            // "content" 由系统把 backdrop 内容作为子 shader 绑定进来
            val shaderEffect = RenderEffect.createRuntimeShaderEffect(
                shader,
                LiquidGlassShader.UNIFORM_CONTENT,
            )
            ChainHandle(RenderEffect.createChainEffect(tone, shaderEffect), shader)
        } catch (t: Throwable) {
            Log.w(TAG, "液态透镜链效果构造失败，回退纯模糊路径", t)
            null
        }
    }

    /** v0.9.84 既有兜底路径：纯系统模糊 + 饱和度色调，不经过 RuntimeShader。 */
    fun buildFallback(radiusPx: Float, saturation: Float): RenderEffect? {
        return try {
            val blur = RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
            val matrix = ColorMatrix().apply { setSaturation(saturation) }
            RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix), blur)
        } catch (t: Throwable) {
            Log.w(TAG, "纯模糊兜底路径构造失败", t)
            null
        }
    }
}
