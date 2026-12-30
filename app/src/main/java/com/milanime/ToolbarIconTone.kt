package com.milanime

/**
 * 候选栏空闲态工具栏图标与候选展开/收起箭头的统一色调。
 *
 * v0.9.100 曾把浅色图标压成 58% 炭灰；v0.9.157 按用户提供的白天键盘参考图改为
 * `#151515` 实色（参考图工具图标实测 #151515），与字母/候选文字主墨色一致；
 * 深色主题（v0.9.248 按暗色截图校准）工具栏圆钮 #3A3C3D 上用高对比近白图标。
 */
object ToolbarIconTone {
    /** 浅色玻璃工具栏图标：参考图实测 #151515 */
    const val GLASS_STROKE_ARGB: Int = 0xFF151515.toInt()
    /** 深色主题工具栏图标：近白（90% 白），保证在 #3A3C3D 圆钮上清晰 */
    const val DARK_STROKE_ARGB: Int = 0xE6FFFFFF.toInt()
    /** 浅色玻璃工具栏按压态 */
    const val GLASS_PRESSED_ARGB: Int = 0xFF000000.toInt()
    /** 深色主题工具栏按压态 */
    const val DARK_PRESSED_ARGB: Int = 0xCCFFFFFF.toInt()

    /** 浅色候选展开/收起箭头：参考图实测 #151515 */
    const val GLASS_CHEVRON_ARGB: Int = 0xFF151515.toInt()
    /** 深色候选展开/收起箭头：近白（90% 白），与工具栏图标一致 */
    const val DARK_CHEVRON_ARGB: Int = 0xE6FFFFFF.toInt()
    /** 浅色候选箭头按压态 */
    const val GLASS_CHEVRON_PRESSED_ARGB: Int = 0xFF000000.toInt()
    /** 深色候选箭头按压态 */
    const val DARK_CHEVRON_PRESSED_ARGB: Int = 0xCCFFFFFF.toInt()

    const val GLASS_TOOL_STROKE_DP: Float = 1.8f
    const val DARK_TOOL_STROKE_DP: Float = 1.45f
    const val CHEVRON_STROKE_DP: Float = 1.05f

    fun alpha(argb: Int): Int = (argb ushr 24) and 0xFF

    /** 把半透明前景色按标准 source-over 叠到不透明背景上，返回不透明 RGB。 */
    fun compositeOver(fgArgb: Int, opaqueBgArgb: Int): Int {
        val a = alpha(fgArgb) / 255.0
        val r = (((fgArgb ushr 16) and 0xFF) * a + ((opaqueBgArgb ushr 16) and 0xFF) * (1.0 - a)).toInt().coerceIn(0, 255)
        val g = (((fgArgb ushr 8) and 0xFF) * a + ((opaqueBgArgb ushr 8) and 0xFF) * (1.0 - a)).toInt().coerceIn(0, 255)
        val b = ((fgArgb and 0xFF) * a + (opaqueBgArgb and 0xFF) * (1.0 - a)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** WCAG 2.x 相对亮度对比度（用于防止图标过虚而不可辨）。 */
    fun contrastOver(fgArgb: Int, opaqueBgArgb: Int): Double {
        fun channel(v: Int): Double {
            val c = v / 255.0
            return if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        fun lum(argb: Int): Double =
            0.2126 * channel((argb ushr 16) and 0xFF) +
                0.7152 * channel((argb ushr 8) and 0xFF) +
                0.0722 * channel(argb and 0xFF)
        val composed = compositeOver(fgArgb, opaqueBgArgb)
        val l1 = lum(composed)
        val l2 = lum(opaqueBgArgb)
        val hi = maxOf(l1, l2)
        val lo = minOf(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }
}
