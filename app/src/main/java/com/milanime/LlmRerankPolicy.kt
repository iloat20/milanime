package com.milanime

/**
 * 小 LLM 重排策略（纯 Kotlin，可单测）：
 * - 只接受前 5 个候选的有效平均 log-prob（负值，越大越优）；
 * - 默认保留引擎首选，仅对第 2 位起的尾部按 LLM 分数重排；
 * - 只有当其他候选超出首选 [TOP_MARGIN] 时才改首位，避免小模型噪声造成“奇怪首选”；
 * - 任何无效分数（NaN / 错误哨兵）直接保持原顺序。
 */
object LlmRerankPolicy {
    const val MAX_CANDIDATES = 5
    const val TOP_MARGIN = 0.35f

    fun sanitize(scores: FloatArray, count: Int): FloatArray {
        val n = minOf(count, MAX_CANDIDATES)
        val out = FloatArray(n) { Float.NEGATIVE_INFINITY }
        for (i in 0 until n) {
            val v = scores.getOrNull(i) ?: Float.NaN
            if (v.isFinite() && v > -1e10f) out[i] = v
        }
        return out
    }

    /** 展示列表重排后，新位置对应候选的引擎下标：原映射为空（恒等）时也必须用旧位置 order[i] 回指 */
    fun remapEngineIndex(oldPosition: Int, oldMap: IntArray?): Int =
        oldMap?.getOrNull(oldPosition) ?: oldPosition

    /** 返回原下标的展示顺序；长度恒为 count。scores 未覆盖的尾部候选保持原顺序。 */
    fun reorder(scores: FloatArray, count: Int): IntArray {
        val identity = IntArray(count) { it }
        if (count <= 1) return identity
        val m = minOf(count, scores.size, MAX_CANDIDATES)
        if (m <= 1) return identity
        val clean = FloatArray(m) { i ->
            val v = scores[i]
            if (v.isFinite() && v > -1e10f) v else Float.NEGATIVE_INFINITY
        }
        if (clean.any { !it.isFinite() } || clean.all { it == clean[0] }) return identity
        val scoredOrder = (0 until m).sortedWith(compareByDescending<Int> { clean[it] }.thenBy { it })
        val best = scoredOrder[0]
        val out = ArrayList<Int>(count)
        val tailStart: Int
        if (clean[best] > clean[0] + TOP_MARGIN) {
            out.add(best)
            tailStart = 0
        } else {
            out.add(0)
            tailStart = 1
        }
        for (i in scoredOrder) {
            if (i in out) continue
            if (i >= tailStart) out.add(i)
        }
        for (i in m until count) out.add(i)
        return out.toIntArray()
    }
}
