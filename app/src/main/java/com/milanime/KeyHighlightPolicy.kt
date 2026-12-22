package com.milanime

/**
 * 功能键激活态（Shift / Caps Lock / 数字·符号页切换 / 英中语言切换等）的柔和高亮策略（v0.9.85，纯 JVM 可测）。
 *
 * 取代旧实现里「Shift 激活 = 纯白实底 + 白图标」（深色键盘上突兀且图标几乎看不清）：
 * 统一为半透明蓝灰玻璃 tint（30%–40% 不透明度）+ 1.2dp 细描边 + 亮色图标/文字，
 * 深色液态玻璃模式与纯色模式共用同一套色板，只是玻璃模式透明度略高。
 */
object KeyHighlightPolicy {
    /** 纯色模式激活底：30% 蓝灰强调色（叠在 #060606 深底上得到柔和蓝灰键帽） */
    const val ACTIVE_FILL_FLAT = 0x4D7FA6E8

    /** 玻璃模式激活底：40% 蓝灰玻璃，保持透感，绝不用不透明大色块 */
    const val ACTIVE_FILL_GLASS = 0x6687AEE8

    /** 激活态细描边（顶部高光感） */
    const val ACTIVE_STROKE = 0x73C4D8F5.toInt()

    /** 激活态图标/文字：亮冷白，保证在蓝灰底上对比度充足 */
    const val ACTIVE_TEXT = 0xFFEAF2FF.toInt()

    /** 激活态按下反馈：在 tint 上再叠一层轻微提亮 */
    const val ACTIVE_PRESS_OVERLAY = 0x1FFFFFFF

    /** 浅色液态玻璃主题的激活态前景：深海军蓝，叠在浅蓝半透明激活底/浅玻璃上对比度充足 */
    const val ACTIVE_TEXT_LIGHT_GLASS = 0xFF12294A.toInt()

    /** 按主题取激活态前景：浅色玻璃（glassMode=true）用深色字，深色扁平（glassMode=false）用亮冷白 */
    fun activeForeground(glassMode: Boolean): Int =
        if (glassMode) ACTIVE_TEXT_LIGHT_GLASS else ACTIVE_TEXT

    /** 语言切换键（拼/英）在浅/深主题下的主字/副字/换向弧线颜色 */
    data class LanguageKeyColors(val primary: Int, val secondary: Int, val arc: Int)

    /**
     * v0.9.86 真机反馈「拼音/英文切换键有问题」：浅色玻璃下英文态（语言键高亮）把「拼/英」文字画成近白色，
     * 叠在浅玻璃上几乎看不见；且 Shift 激活时视觉更糟。
     * 这里按主题统一取色，完全不受 Shift/Caps 激活影响：
     * - 浅色玻璃主题（glassMode=true）：主/副字都用深灰/深蓝黑，弧线深色半透明；
     * - 深色主题（glassMode=false）：主/副字用浅色，弧线浅色半透明。
     */
    fun languageKeyColors(glassMode: Boolean, chineseMode: Boolean): LanguageKeyColors {
        val active = !chineseMode
        return if (glassMode) {
            if (active) {
                LanguageKeyColors(primary = 0xFF10284A.toInt(), secondary = 0xCC1E3A5E.toInt(), arc = 0x66000000)
            } else {
                LanguageKeyColors(primary = 0xFF151515.toInt(), secondary = 0xCC4F4F4F.toInt(), arc = 0x66000000)
            }
        } else {
            if (active) {
                LanguageKeyColors(primary = ACTIVE_TEXT, secondary = 0xCCEAF2FF.toInt(), arc = 0x66FFFFFF)
            } else {
                LanguageKeyColors(primary = 0xFFE9E9E9.toInt(), secondary = 0xCCB8B8B8.toInt(), arc = 0x66FFFFFF)
            }
        }
    }

    /** 键盘底色（用于对比度计算的合成背景） */
    const val KEYBOARD_BG = 0xFF050505.toInt()

    /** 激活态底色 */
    fun activeFill(glassMode: Boolean): Int = if (glassMode) ACTIVE_FILL_GLASS else ACTIVE_FILL_FLAT

    /** 激活态描边色 */
    fun activeStroke(): Int = ACTIVE_STROKE

    /** 激活态前景色（图标/文字） */
    fun activeText(): Int = ACTIVE_TEXT

    /**
     * 是否为「激活态」功能键：
     * - Shift：上档已开（Shift 激活）或 Caps Lock 锁定；
     * - 数字/符号/表情页键：当前已处于对应页面；
     * - 语言键：当前为英文直输态（非中文拼音）。
     * 普通字母键、空格、退格、动作键、逗号键不参与。
     */
    fun isActive(
        keyValue: String,
        effectiveShift: Boolean,
        capsLocked: Boolean,
        page: Int,
        chineseMode: Boolean
    ): Boolean = when {
        keyValue == KeyboardUi.KEY_SHIFT -> effectiveShift || capsLocked
        keyValue == KeyboardUi.KEY_NUM || keyValue == KeyboardUi.KEY_SYM -> page == KeyboardUi.PAGE_NUM
        keyValue == KeyboardUi.KEY_SYMBOL -> page == KeyboardUi.PAGE_SYMBOL
        keyValue == KeyboardUi.KEY_LANG -> !chineseMode
        else -> false
    }

    /** 将半透明前景色按 alpha 合成到不透明背景上，返回不透明 ARGB */
    fun compositeOver(foreground: Int, background: Int): Int {
        val a = ((foreground ushr 24) and 0xFF) / 255f
        fun ch(shift: Int): Int {
            val fg = (foreground shr shift) and 0xFF
            val bg = (background shr shift) and 0xFF
            return (fg * a + bg * (1f - a)).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** WCAG 相对亮度 */
    fun relativeLuminance(argb: Int): Double {
        fun lin(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        val r = lin((argb shr 16) and 0xFF)
        val g = lin((argb shr 8) and 0xFF)
        val b = lin(argb and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /** WCAG 对比度（1..21） */
    fun contrastRatio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        val hi = maxOf(la, lb)
        val lo = minOf(la, lb)
        return (hi + 0.05) / (lo + 0.05)
    }

    /** 激活态键帽在键盘底色上的合成色（用于对比度与观感校验） */
    fun activeComposite(glassMode: Boolean): Int = compositeOver(activeFill(glassMode), KEYBOARD_BG)
}