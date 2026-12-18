package com.example.miniime

import java.util.Locale

/**
 * 上下文感知拼音纠错候选生成（纯 Kotlin，离线）：
 * - 只对「切不成合法全拼」的含噪字母串做纠错，正常全拼/声母简拼（w's'y'w）不动；
 * - 优先采用触点预解码器给出的落点邻键替换；
 * - 再按代价生成相邻字母颠倒、多打一字母（删除）、键位近邻替换、漏打一字母（插入）的合法全拼纠错串；
 * - 最终由 NativeBridge.probeCorrections 在原引擎会话里结合词频与上下文试算择优。
 */
object PinyinCorrection {
    /** 一次最多交给引擎试算的纠错串数量，避免逐键探测过重 */
    const val MAX_VARIANTS = 8

    /** 快速键位近邻表（避免每个字母临时扫全表） */
    private val KEY_NEIGHBORS: Map<Char, List<Char>> = buildMap {
        for (c in 'a'..'z') put(c, TouchPredecoder.neighborLetters(c))
    }

    /** 漏打字母时只尝试常见元音与 n/g，覆盖多数漏字错拼且避免全字母插入导致候选爆炸 */
    private const val INSERT_LETTERS = "aeiounhg"

    private fun isValid(raw: String): Boolean = CandidateRanker.segmentCount(raw) > 0

    /**
     * 生成纠错候选串（按优先级排序、已去重）。
     * touchDx/touchDy 与 raw 的字母按位置对齐；未知位置传 NaN。
     */
    fun variants(preedit: String, touchDx: FloatArray = FloatArray(0), touchDy: FloatArray = FloatArray(0)): List<String> {
        if (preedit.isEmpty()) return emptyList()
        val lower = preedit.lowercase(Locale.ROOT)
        val rawSb = StringBuilder(lower.length)
        var hasSeparator = false
        for (ch in lower) {
            when {
                ch in 'a'..'z' -> rawSb.append(ch)
                ch == '\'' -> hasSeparator = true
                else -> return emptyList()
            }
        }
        val raw = rawSb.toString()
        if (raw.length < 3 || raw.length > 24) return emptyList()
        // 声母简拼不是错拼：每个分段都是单字母（如 w's'y'w）时跳过
        if (hasSeparator) {
            var allSingle = true
            var segLen = 0
            for (ch in lower) {
                if (ch == '\'') {
                    if (segLen > 1) { allSingle = false; break }
                    segLen = 0
                } else {
                    segLen++
                }
            }
            if (allSingle && segLen <= 1) return emptyList()
        }
        // 已经是合法完整拼音（含模糊音组合）时不重复纠错，交给引擎自身排序/纠错
        if (isValid(raw)) return emptyList()

        val ranked = LinkedHashMap<String, Int>()
        fun offer(s: String, cost: Int) {
            if (s.length < 2 || s == raw || ranked.containsKey(s)) return
            if (isValid(s)) ranked[s] = cost
        }

        // 1) 触点预解码：落点偏到邻键的，优先尝试该邻键替换
        val n = raw.length
        for (i in 0 until n) {
            val dx = touchDx.getOrNull(i) ?: Float.NaN
            val dy = touchDy.getOrNull(i) ?: Float.NaN
            if (dx.isFinite() && dy.isFinite()) {
                for (alt in TouchPredecoder.preferredNeighbors(raw[i], dx, dy)) {
                    offer(raw.substring(0, i) + alt + raw.substring(i + 1), 1)
                }
            }
        }
        // 2) 相邻字母颠倒（如 nihoa → nihao）
        for (i in 0 until n - 1) {
            if (raw[i] == raw[i + 1]) continue
            offer(raw.substring(0, i) + raw[i + 1] + raw[i] + raw.substring(i + 2), 4)
        }
        // 3) 多打一字母（删除，如 nihkao → nihao / nikao）
        for (i in 0 until n) {
            offer(raw.substring(0, i) + raw.substring(i + 1), 5)
        }
        // 4) 键位近邻替换（实体/触屏按错相邻键）
        for (i in 0 until n) {
            for (alt in KEY_NEIGHBORS[raw[i]] ?: emptyList()) {
                offer(raw.substring(0, i) + alt + raw.substring(i + 1), 6)
            }
        }
        // 5) 漏打一字母（插入常见字母）
        for (i in 0..n) {
            for (ch in INSERT_LETTERS) {
                offer(raw.substring(0, i) + ch + raw.substring(i), 8)
            }
        }
        if (ranked.isEmpty()) return emptyList()
        return ranked.entries.sortedBy { it.value }.take(MAX_VARIANTS).map { it.key }
    }
}
