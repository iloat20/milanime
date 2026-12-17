package com.example.miniime

import java.util.Locale

/**
 * 候选过滤与稳定重排（纯 Kotlin，可 JVM 自测）：
 * 1. 只按用户主动隐藏的「不再推荐」词表过滤，不再按拼音音节数硬丢弃较长/较短候选；
 * 2. 当输入本身已是完整拼音（如 ni / shi / zhongguo）时，把引擎混入的纯英文候选稳定移到末尾，
 *    避免「ni」的第 2 个候选是 night 这类英文词挤掉「泥 / 拟 / 腻」等中文候选；
 *    非完整拼音（meeting / wifi）或带英文尾词的混输保持原位，由 CandidateRanker 处理。
 * baseMap 表示 display 下标 → 原引擎候选下标；顺序与元素都未变时返回 null。
 */
object CandidateFilter {
    data class Result(val words: List<String>, val baseMap: IntArray?)

    fun filter(candidates: List<String>, hiddenWords: Set<String>): Result =
        filter(candidates, hiddenWords, "")

    fun filter(candidates: List<String>, hiddenWords: Set<String>, preedit: String): Result {
        val raw = preedit.replace("'", "").lowercase(Locale.ROOT)
        val completePinyin = raw.isNotEmpty() && raw.length >= 2 &&
            raw.all { it in 'a'..'z' } && CandidateRanker.segmentCount(raw) >= 0
        if (hiddenWords.isEmpty() && !completePinyin) return Result(candidates, null)

        val n = candidates.size
        val out = ArrayList<String>(n)
        val ids = IntArray(n)
        var count = 0
        fun add(i: Int) {
            out.add(candidates[i])
            ids[count++] = i
        }
        if (completePinyin) {
            // 两趟稳定分区：先汉字/非纯英文，再纯英文，保持各自原有相对顺序
            for (i in 0 until n) {
                val w = candidates[i]
                if (w !in hiddenWords && !isPureAsciiWord(w)) add(i)
            }
            for (i in 0 until n) {
                val w = candidates[i]
                if (w !in hiddenWords && isPureAsciiWord(w)) add(i)
            }
        } else {
            for (i in 0 until n) {
                if (candidates[i] !in hiddenWords) add(i)
            }
        }
        var identity = count == n
        if (identity) {
            for (i in 0 until n) if (ids[i] != i) { identity = false; break }
        }
        val map = if (identity) null else ids.copyOf(count)
        return Result(out, map)
    }

    private fun isPureAsciiWord(w: String): Boolean {
        if (w.isEmpty()) return false
        for (ch in w) {
            if (!(ch in 'a'..'z' || ch in 'A'..'Z' || ch == '\'' || ch == '-')) return false
        }
        return true
    }
}
