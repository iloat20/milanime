package com.example.miniime

/**
 * 候选行可变宽度排布（纯 Kotlin，JVM 单测可覆盖）：
 * 每个候选按自身文字宽度占槽，剩余空间平均分成槽位外扩量，
 * 这样 4 字词拿更多宽度、3 字词少占宽度，字多时后续候选自然右移，候选之间保持等距不挤压。
 */
object CandidateSpacing {
    /** 5 槽 + 右侧箭头模式下，候选间舒适间距阈值（dp）；低于它就把箭头移到拼音行换取完整宽度 */
    const val MIN_COMFORT_GAP_DP = 8f

    /** 尝试槽位时保留的最小候选间间距（dp），低于它则减少槽位数/列数 */
    const val MIN_SLOT_GAP_DP = 4f

    /**
     * 计算每个可见候选的槽宽（px）。槽宽 = 文字宽 + 均分余量；
     * 余量可以为负（极窄屏放不下时让文字对称收拢，而不是全部向右溢出）。
     */
    fun distributeWidths(textWidthsPx: FloatArray, count: Int, availablePx: Float): FloatArray {
        if (count <= 0) return FloatArray(0)
        var total = 0f
        for (i in 0 until minOf(count, textWidthsPx.size)) total += textWidthsPx[i]
        val extra = (availablePx - total) / count
        return FloatArray(count) { i -> (if (i < textWidthsPx.size) textWidthsPx[i] else 0f) + extra }
    }

    /** 前 visible 个候选按自身文字宽度 + 最小间距，是否能放进 availablePx */
    fun fits(textWidthsPx: FloatArray, visible: Int, availablePx: Float, density: Float): Boolean {
        if (visible <= 0) return true
        var total = 0f
        for (i in 0 until minOf(visible, textWidthsPx.size)) total += textWidthsPx[i]
        val gaps = (visible - 1) * MIN_SLOT_GAP_DP * density
        return total + gaps <= availablePx + 0.5f * density
    }

    /**
     * 前 5 个候选在「右侧保留箭头」的普通模式下，均分后的候选间距是否不足舒适阈值。
     * 不足时调用方应切到顶部箭头模式，把候选行右侧 42dp 让出来。
     */
    fun needsTopChevron(
        textWidthsPx: FloatArray,
        availableWithDividerPx: Float,
        density: Float
    ): Boolean {
        if (textWidthsPx.size < 5) return false
        var total = 0f
        for (i in 0 until 5) total += textWidthsPx[i]
        val gap = (availableWithDividerPx - total) / 5f
        return gap < MIN_COMFORT_GAP_DP * density
    }
}
