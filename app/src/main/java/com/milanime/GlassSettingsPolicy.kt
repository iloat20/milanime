package com.milanime

import kotlin.math.roundToInt

/**
 * 玻璃外观纯策略：根据深/浅色、背景不透明度、模糊强度与模糊可用性，计算面板底色与透明度、
 * 是否启用背后毛玻璃。不依赖 Android 类，便于 JVM 单测。
 *
 * 规则（v0.9.268 起）：
 * - 深色模式改为「透明磨砂背板」：面板基色 #0E0F11，不透明度直接映射 0~255，并启用背后毛玻璃；
 *   键帽同时改为 15% 白色半透明（见 KeyboardPalette.DARK_GLASS_*），背景色透出形成染色玻璃。
 * - 模糊不可用或关闭（blurPx<=0 / 系统不支持 / 被流畅度降级）时，深色面板抬到可读不透明度兜底，
 *   仍保持半透明暗底，保证白字与键帽可读。
 * - 浅色模式（v0.9.273 起）同样走透明磨砂：基色 #F8F8F8 白色半透明渐变 + 背后毛玻璃，
 *   模糊不可用时抬到可读浅底兜底（[MIN_LIGHT_FALLBACK_ALPHA]），键帽为半透明白（LIGHT_GLASS_*）。
 */
internal object GlassSettingsPolicy {
    /** 深色透明背板基色 #0E0F11 */
    const val DARK_BASE_RGB = KeyboardPalette.DARK_GLASS_PANEL_RGB

    /** 浅色面板基色 #F8F8F8（用户白天键盘参考图实测） */
    const val LIGHT_BASE_RGB = KeyboardPalette.LIGHT_PLATTER_RGB

    /** 模糊不可用时深色面板的最低不透明度（百分比，白字可读底线） */
    const val MIN_DARK_OPACITY_PERCENT = 80

    data class PanelStyle(
        /** 面板 alpha 0..255 */
        val alpha: Int,
        /** 面板基色 RGB（0x00RRGGBB） */
        val baseRgb: Int,
        /** 是否启用背后毛玻璃子窗口 */
        val useBlur: Boolean,
        /** 当前底色是否满足白字可读（模糊兜底后的深色不透明度达标） */
        val readable: Boolean,
    )

    fun panelStyle(
        isDark: Boolean,
        opacityPercent: Int,
        blurPx: Int,
        blurAvailable: Boolean,
    ): PanelStyle {
        val opacity = opacityPercent.coerceIn(0, 100)
        val useBlur = blurPx > 0 && blurAvailable
        return if (isDark) {
            val rawAlpha = (opacity * 255 / 100).coerceIn(0, 255)
            // 模糊不可用时抬到可读暗底（约 88%），避免透明底透出背景导致白字/键帽不可读；
            // 模糊可用时完全跟随不透明度滑杆，默认 50 档得到约 50% 暗色遮罩 + 背景模糊。
            val effectiveAlpha = if (useBlur) rawAlpha else rawAlpha.coerceAtLeast(MIN_DARK_FALLBACK_ALPHA)
            PanelStyle(
                alpha = effectiveAlpha,
                baseRgb = DARK_BASE_RGB,
                useBlur = useBlur,
                readable = effectiveAlpha >= MIN_DARK_FALLBACK_ALPHA || useBlur,
            )
        } else {
            val alpha = (opacity * 255 / 100).coerceIn(0, 255)
            PanelStyle(alpha = alpha, baseRgb = LIGHT_BASE_RGB, useBlur = useBlur, readable = true)
        }
    }

    /** 深色无模糊兜底时的最低不透明度（%），此时接近实色暗底但仍略透背景 */
    const val MIN_DARK_FALLBACK_ALPHA = 225

    /**
     * 深色透明背板上/下沿透明度（0~100 → 0~255）：50 档约 50% / 55% 暗罩，
     * 下沿略深，避免底部背景色彩过亮干扰白色功能键文字；100 档为实色兜底。
     */
    fun darkGlassTopAlpha(opacityPercent: Int): Int = (opacityPercent.coerceIn(0, 100) * 255 / 100)
    fun darkGlassBottomAlpha(opacityPercent: Int): Int =
        (opacityPercent.coerceIn(0, 100) * 280 / 100).coerceAtMost(255)

    /** 玻璃面板渐变透明度：0% 全透、100% 实色（旧公式只到 3%~57%，滑杆后半段几乎无感）。 */
    fun glassTopAlpha(opacityPercent: Int): Int = (opacityPercent.coerceIn(0, 100) * 255 / 100)
    fun glassBottomAlpha(opacityPercent: Int): Int = (opacityPercent.coerceIn(0, 100) * 225 / 100)

    /** 浅色透明磨砂在模糊不可用/关闭时的最低不透明度（浅底保证近黑字仍可读） */
    const val MIN_LIGHT_FALLBACK_ALPHA = 235

    /**
     * 浅色透明背板（v0.9.273）上/下沿透明度：与深色同一映射（默认 50 档约 50% / 70% 白罩），
     * 模糊不可用时抬高到可读浅底兜底，避免背景内容直接顶到近黑文字。
     */
    fun lightGlassTopAlpha(opacityPercent: Int, blurAvailable: Boolean): Int {
        val raw = glassTopAlpha(opacityPercent)
        return if (blurAvailable) raw else raw.coerceAtLeast(MIN_LIGHT_FALLBACK_ALPHA)
    }

    fun lightGlassBottomAlpha(opacityPercent: Int, blurAvailable: Boolean): Int {
        val raw = (opacityPercent.coerceIn(0, 100) * 280 / 100).coerceAtMost(255)
        return if (blurAvailable) raw else raw.coerceAtLeast(MIN_LIGHT_FALLBACK_ALPHA)
    }

    /**
     * 模糊半径直接按像素计，封顶 150px：
     * Android 建议背景模糊约 80px 可得到良好磨砂效果，并明确提示 >150px 会显著增加 GPU 开销。
     * 0 严格为 0（关闭模糊），滑杆范围 0–150px。
     */
    const val MAX_BLUR_PX = 150

    /** 旧版按 dp 落盘的上限/默认值，仅用于旧设置迁移到像素。 */
    const val LEGACY_MAX_BLUR_DP = 60
    const val LEGACY_DEFAULT_BLUR_DP = 44

    fun blurRadiusPx(blurPx: Int): Float =
        blurPx.coerceIn(0, MAX_BLUR_PX).toFloat()

    /**
     * 低帧降级时系统背景模糊半径的缩放（v0.9.274）：跨窗口模糊是 GPU 大头，帧耗时连续超预算时
     * 按档位收窄半径（NORMAL 原值 / REDUCED 60% / OFF 35%），下限 [MIN_DEGRADED_BLUR_PX]，
     * 避免把用户设置的模糊直接清零导致视觉突变。
     */
    const val MIN_DEGRADED_BLUR_PX = 12

    fun degradedBlurRadiusPx(configuredPx: Int, level: GlassLevel): Int {
        val c = configuredPx.coerceIn(0, MAX_BLUR_PX)
        if (c == 0 || level == GlassLevel.NORMAL) return c
        val factor = when (level) {
            GlassLevel.NORMAL -> 1f
            GlassLevel.REDUCED -> 0.6f
            GlassLevel.OFF -> 0.35f
        }
        return (c * factor).roundToInt().coerceAtLeast(minOf(c, MIN_DEGRADED_BLUR_PX))
    }

    /**
     * v0.9.277：透镜前级模糊与面板模糊解耦。液态透镜靠边缘折射「弯曲」背景细节，前级模糊过重
     * （用户设置最高 150px ≈ 50dp）会把要弯曲的细节先糊成纯色块；按最新液态玻璃实践，
     * 透镜只做轻模糊，封顶 [LENS_MAX_BLUR_DP]（12dp，随 density 换算 px）。
     */
    const val LENS_MAX_BLUR_DP = 12f

    /** 折射带至少占视图短边的比例（v0.9.277）：大视图上折射带仍随尺寸等比变宽，不只靠固定 dp。 */
    const val LENS_BAND_FRACTION = 0.06f

    fun lensBlurPx(radiusPx: Float, density: Float): Float {
        if (radiusPx <= 0f) return 0f
        val cap = LENS_MAX_BLUR_DP * density.coerceAtLeast(0f)
        return if (cap <= 0f) 0f else minOf(radiusPx, cap)
    }

    fun lensBandPx(width: Float, height: Float, density: Float, dpBand: Float): Float {
        val byFraction = minOf(width, height).coerceAtLeast(0f) * LENS_BAND_FRACTION
        return maxOf(dpBand * density.coerceAtLeast(0f), byFraction)
    }

    /** 旧版 dp 设置换算为像素，并统一按 150px 封顶。 */
    fun legacyDpToBlurPx(legacyDp: Int, density: Float): Int =
        (legacyDp.coerceIn(0, LEGACY_MAX_BLUR_DP) * density.coerceAtLeast(0f))
            .roundToInt().coerceIn(0, MAX_BLUR_PX)
}
