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
        val n = candidates.size
        if (n == 0) return Result(candidates, null)
        // 常见逐键输入已是小写且无分隔符，跳过 replace/lowercase 的临时字符串
        var clean = true
        for (ch in preedit) {
            if (ch == '\'' || ch in 'A'..'Z') { clean = false; break }
        }
        val raw = if (clean) preedit else preedit.replace("'", "").lowercase(Locale.ROOT)
        var asciiLetters = raw.length >= 2
        if (asciiLetters) {
            for (ch in raw) if (ch !in 'a'..'z') { asciiLetters = false; break }
        }
        val completePinyin = asciiLetters && CandidateRanker.segmentCount(raw) >= 0
        if (!completePinyin && hiddenWords.isEmpty()) return Result(candidates, null)

        // 零分配预扫描：绝大多数按键既不命中隐藏词、也没有英文候选可后移，
        // 直接复用原候选列表（同时让 CandidateBar 的引用相等缓存命中，避免重复测宽/重排）。
        var hasHidden = false
        var hasAscii = false
        for (i in 0 until n) {
            val w = candidates[i]
            if (hiddenWords.isNotEmpty() && w in hiddenWords) hasHidden = true
            if (completePinyin && !hasAscii && isPureAsciiWord(w)) hasAscii = true
            if ((hiddenWords.isEmpty() || hasHidden) && (!completePinyin || hasAscii)) break
        }
        if (!hasHidden && !hasAscii) return Result(candidates, null)

        val out = ArrayList<String>(n)
        val ids = IntArray(n)
        var count = 0
        fun add(i: Int) {
            out.add(candidates[i])
            ids[count++] = i
        }
        if (hasAscii) {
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
        // 顺序/元素都没变时返回原列表引用，配合上游 CandidateBar 引用缓存
        return if (identity) Result(candidates, null) else Result(out, ids.copyOf(count))
    }

    private fun isPureAsciiWord(w: String): Boolean {
        if (w.isEmpty()) return false
        for (ch in w) {
            if (!(ch in 'a'..'z' || ch in 'A'..'Z' || ch == '\'' || ch == '-')) return false
        }
        return true
    }
}
