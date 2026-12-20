package com.milanime

/**
 * v0.9.100：候选栏空闲态工具栏图标与候选展开/收起箭头的统一“轻/虚”色调。
 *
 * 设计目标（对照 v0.9.99）：
 *  - 浅色液态玻璃：原 `#181818` 100% 实黑（对比约 16:1）→ 中性炭灰 `#2C2C32` 58% (0x94) 叠在玻璃上约 3.6:1；
 *  - 深色主题：原 `#DEDEDE` 100% 实白（对比约 10.7:1）→ 柔白 `#E8E8EC` 60% (0x99) 叠在 #2A2A2A 上约 5.2:1；
 *  - 候选行展开/收起小箭头：浅色 80%→60%，深色 100%→65%；
 *  - 线稿线宽：玻璃工具栏 2.4dp→1.8dp；深色 1.55dp→1.45dp；箭头 1.15dp→1.05dp。
 * 保持圆钮背景/毛玻璃、投影、圆钮几何、图标包围盒、可点击热区与布局坐标完全不变；
 * 两个主题的合成对比均 ≥3:1（非文本图标可辨下限），避免“虚到看不清”。
 */
object ToolbarIconTone {
    /** 浅色玻璃工具栏图标：ARGB，alpha 0x94=148/255≈58% */
    const val GLASS_STROKE_ARGB: Int = 0x942C2C32.toInt()
    /** 深色主题工具栏图标：alpha 0x99=153/255=60% */
    const val DARK_STROKE_ARGB: Int = 0x99E8E8EC.toInt()
    /** 浅色玻璃工具栏按压态：比常态略深但仍不满黑 */
    const val GLASS_PRESSED_ARGB: Int = 0xBF242428.toInt()
    /** 深色主题工具栏按压态 */
    const val DARK_PRESSED_ARGB: Int = 0xCCFFFFFF.toInt()

    /** 浅色候选展开/收起箭头：原 0xCC17171A（80% 近黑）→ 0x992A2A2E（60% 柔和炭灰） */
    const val GLASS_CHEVRON_ARGB: Int = 0x992A2A2E.toInt()
    /** 深色候选展开/收起箭头：原 0xFFE7E7E7（100%）→ 0xA6E7E7EA（65%） */
    const val DARK_CHEVRON_ARGB: Int = 0xA6E7E7EA.toInt()
    /** 浅色候选箭头按压态 */
    const val GLASS_CHEVRON_PRESSED_ARGB: Int = 0xBF242428.toInt()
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
