package com.milanime

/**
 * 26 键字母键上滑输入键顶符号/数字的纯策略（v0.9.233，对齐水杉 0.11.0 的 SwipeHintPolicy 思路）。
 *
 * 字母键键顶已经有符号/数字提示（q 上 1、a 上 -、z 上 @ 等）。按住字母向上滑过 14dp
 * 即改上屏该提示字符，预览气泡同步显示提示字符；组字中（候选栏可见）关闭上滑，
 * 避免选词时手指轻微纵向漂移误把拼音变成符号。长按仍按原逻辑输出提示字符。
 */
object SwipeSymbolPolicy {
    /** 触发阈值（dp）：必须严格大于该值才进入上滑符号状态，与设置里的滑动距离下限一致 */
    const val THRESHOLD_DP = 14f

    fun isCandidate(isLetterKey: Boolean, longSub: String?): Boolean =
        isLetterKey && !longSub.isNullOrEmpty()

    /** 只支持向上滑：纵坐标向下为正，所以按下减当前 > 阈值 */
    fun swiped(downYDp: Float, currentYDp: Float, thresholdDp: Float = THRESHOLD_DP): Boolean =
        downYDp - currentYDp > thresholdDp

    fun shouldArm(
        swipeEnabled: Boolean,
        composing: Boolean,
        isLetterKey: Boolean,
        longSub: String?,
        downYDp: Float,
        currentYDp: Float,
        thresholdDp: Float = THRESHOLD_DP,
    ): Boolean = swipeEnabled &&
        !composing &&
        isCandidate(isLetterKey, longSub) &&
        swiped(downYDp, currentYDp, thresholdDp)

    /** 抬手时应上屏的文本：处于上滑状态且有键顶提示时输出提示，否则按普通字母处理 */
    fun output(keyValue: String, longSub: String?, armed: Boolean): String =
        if (armed && !longSub.isNullOrEmpty()) longSub else keyValue
}