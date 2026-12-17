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
        var clean = true
        for (ch in preedit) {
            if (ch == '\'' || ch in 'A'..'Z') { clean = false; break }
        }
        val raw = if (clean) preedit else preedit.replace("'", "").lowercase(Locale.ROOT)
        val hasPreedit = preedit.isNotEmpty() && raw.isNotEmpty()
        val expectedTail = if (hasPreedit) CandidateRanker.englishTail(preedit)?.tail else null
        // 预扫描：是否含中文/非 ASCII 候选、是否存在纯英文候选（含原始拼音串）
        var hasHidden = false
        var hasAscii = false
        var hasMixed = false
        var hasNonAscii = false
        for (i in 0 until n) {
            val w = candidates[i]
            if (hiddenWords.isNotEmpty() && w in hiddenWords) hasHidden = true
            if (isPureAsciiWord(w)) hasAscii = true
            else if (w.isNotEmpty()) {
                hasNonAscii = true
                if (isMixedHanAscii(w)) hasMixed = true
            }
        }
        if (!hasHidden && (!hasPreedit || (!hasAscii && !hasMixed))) return Result(candidates, null)

        // 候选过滤规则：
        // 1) 用户主动隐藏的词一律剔除；
        // 2) 组字态里混入的纯英文/拼音候选（如 nih 的 nihilism、ni'hao）不推荐：
        //    有中文等非英文候选时全部剔除；没有任何中文候选时才保留与原始输入完全一致的英文词。
        val out = ArrayList<String>(n)
        val ids = IntArray(n)
        var count = 0
        for (i in 0 until n) {
            val w = candidates[i]
            if (hiddenWords.isNotEmpty() && w in hiddenWords) continue
            if (hasPreedit && isPureAsciiWord(w)) {
                if (hasNonAscii) continue
                if (!w.equals(raw, ignoreCase = true) || w.indexOf('\'') >= 0) continue
            }
            // 汉字 + 英文/拼音混合候选：只保留尾部与当前输入英文尾词完全一致的结果，
            // 过滤「变小nxiao」「拿啊ssx」这类引擎/旧逻辑拼出的伪混输候选。
            if (hasPreedit && isMixedHanAscii(w)) {
                val ascii = asciiPart(w)
                if (expectedTail == null || !ascii.equals(expectedTail, ignoreCase = true)) continue
            }
            out.add(w)
            ids[count++] = i
        }
        // 顺序/元素都没变时返回原列表引用，配合上游 CandidateBar 引用缓存
        var identity = count == n
        if (identity) {
            for (i in 0 until n) if (ids[i] != i) { identity = false; break }
        }
        return if (identity) Result(candidates, null) else Result(out, ids.copyOf(count))
    }

    private fun isMixedHanAscii(w: String): Boolean {
        var han = false
        var ascii = false
        for (ch in w) {
            if (ch in '\u4e00'..'\u9fff') han = true
            else if (ch in 'a'..'z' || ch in 'A'..'Z') ascii = true
            if (han && ascii) return true
        }
        return false
    }

    private fun asciiPart(w: String): String {
        val sb = StringBuilder(8)
        for (ch in w) if (ch in 'a'..'z' || ch in 'A'..'Z') sb.append(ch)
        return sb.toString()
    }

    private fun isPureAsciiWord(w: String): Boolean {
        if (w.isEmpty()) return false
        for (ch in w) {
            if (!(ch in 'a'..'z' || ch in 'A'..'Z' || ch == '\'' || ch == '-')) return false
        }
        return true
    }
}
