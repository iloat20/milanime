package com.milanime

/**
 * 中文逗号键长按常用标点浮层的纯策略（v0.9.233）。
 *
 * 长按逗号 450ms 后不立刻上屏句号，而是在逗号键上方弹出常用中文标点条：
 * 默认选中「。」，按住手指向右每滑 18dp 切换下一项，松手上屏当前选中项。
 * 不滑动直接松手仍是「。」，兼容原有长按逗号出句号的习惯。
 */
object CommaLongPressPolicy {
    /** 浮层从左到右的标点；第一项为默认项，与旧版长按逗号输出一致 */
    val OPTIONS: List<String> = listOf("。", "！", "？", "、", "；", "：")

    /** 每滑动多少 dp 切换一个标点 */
    const val STEP_DP = 18f

    fun isCommaKey(keyValue: String?): Boolean = keyValue == ","

    fun indexForDx(dxDp: Float, stepDp: Float = STEP_DP): Int {
        if (dxDp <= 0f || stepDp <= 0f) return 0
        return (dxDp / stepDp).toInt().coerceIn(0, OPTIONS.lastIndex)
    }

    fun indexForDxPx(dxPx: Float, density: Float, stepDp: Float = STEP_DP): Int {
        if (density <= 0f) return 0
        return indexForDx(dxPx / density, stepDp)
    }

    fun optionAt(index: Int): String = OPTIONS[index.coerceIn(0, OPTIONS.lastIndex)]

    fun selectedForDxPx(dxPx: Float, density: Float): String =
        optionAt(indexForDxPx(dxPx, density))
}