package com.milanime

import kotlin.math.roundToInt

/**
 * 玻璃外观纯策略：根据深/浅色、背景不透明度、模糊强度与模糊可用性，计算面板底色与透明度、
 * 是否启用背后毛玻璃。不依赖 Android 类，便于 JVM 单测。
 *
 * 规则：
 * - 深色模式：面板基色 #222223，不透明度跟随滑杆（0% 全透 ~ 100% 实色）；
 *   模糊不可用/被降级时，把不透明度压到可读底线（[MIN_DARK_OPACITY_PERCENT]），保证白字清晰；
 *   模糊可用时允许全透，背后是已经糊过的暗底。
 * - 浅色模式：面板基色 #E2E3E8，不透明度直接映射 0~255。
 * - 模糊是否启用只看 blurPx > 0 且系统/降级策略允许；与深浅色、玻璃外观开关解耦。
 */
internal object GlassSettingsPolicy {
    /** 深色面板基色 #222223（iOS 27 实测 Platter） */
    const val DARK_BASE_RGB = KeyboardPalette.DARK_PLATTER_RGB

    /** 浅色面板基色 #E2E3E8（iOS 27 实测 Platter） */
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
            // 模糊不可用/降级 → 压到可读底线；模糊可用 → 允许用户调全透
            val effective = if (useBlur) opacity else opacity.coerceAtLeast(MIN_DARK_OPACITY_PERCENT)
            val alpha = (effective * 255 / 100).coerceIn(0, 255)
            PanelStyle(
                alpha = alpha,
                baseRgb = DARK_BASE_RGB,
                useBlur = useBlur,
                readable = alpha >= minDarkAlpha(),
            )
        } else {
            val alpha = (opacity * 255 / 100).coerceIn(0, 255)
            PanelStyle(alpha = alpha, baseRgb = LIGHT_BASE_RGB, useBlur = useBlur, readable = true)
        }
    }

    private fun minDarkAlpha() = MIN_DARK_OPACITY_PERCENT * 255 / 100

    /** 玻璃面板渐变透明度：0% 全透、100% 实色（旧公式只到 3%~57%，滑杆后半段几乎无感）。 */
    fun glassTopAlpha(opacityPercent: Int): Int = (opacityPercent.coerceIn(0, 100) * 255 / 100)
    fun glassBottomAlpha(opacityPercent: Int): Int = (opacityPercent.coerceIn(0, 100) * 225 / 100)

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

    /** 旧版 dp 设置换算为像素，并统一按 150px 封顶。 */
    fun legacyDpToBlurPx(legacyDp: Int, density: Float): Int =
        (legacyDp.coerceIn(0, LEGACY_MAX_BLUR_DP) * density.coerceAtLeast(0f))
            .roundToInt().coerceIn(0, MAX_BLUR_PX)
}
