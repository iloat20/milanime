package com.milanime

/**
 * 联想候选展示与异步回填的纯策略：
 * - 本地词对非空时仍应安排引擎回填，避免单条垃圾学习词短路完整联想；
 * - 单次偶发的单字词对（如“会议 → 痪”）不展示，重复≥2 次或多字词对保留。
 */
object PredictionHygienePolicy {
    fun shouldScheduleRefill(composing: Boolean, predictionAllowed: Boolean, predicting: Boolean): Boolean =
        !composing && predictionAllowed && !predicting

    fun displayable(previous: String, next: String, count: Int): Boolean {
        if (previous.isEmpty() || next.isEmpty() || next == previous || count <= 0) return false
        if (next.length > 6) return false
        for (ch in next) if (ch.code !in 0x4E00..0x9FFF) return false
        return next.length >= 2 || count >= 2
    }
}