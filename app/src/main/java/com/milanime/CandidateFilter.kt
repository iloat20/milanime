package com.milanime

import java.util.Locale

/**
 * 候选过滤与稳定重排（纯 Kotlin，可 JVM 自测）：
 * 1. 只按用户主动隐藏的「不再推荐」词表过滤，不再按拼音音节数硬丢弃较长/较短候选；
 * 2. v0.9.97 精简回拼音核心：组字态里引擎混入的纯英文候选/汉字+英文伪混输候选一律剔除
 *    （有中文候选时纯英文全部剔除；无中文候选时仅保留与原始输入完全一致的英文词）。
 * baseMap 表示 display 下标 → 原引擎候选下标；顺序与元素都未变时返回 null。
 */
object CandidateFilter {
    data class Result(val words: List<String>, val baseMap: IntArray?, val sources: IntArray? = null)

    fun filter(candidates: List<String>, hiddenWords: Set<String>): Result =
        filter(candidates, hiddenWords, "")

    fun filter(candidates: List<String>, hiddenWords: Set<String>, preedit: String): Result =
        filter(candidates, hiddenWords, preedit, null)

    fun filter(candidates: List<String>, hiddenWords: Set<String>, preedit: String, sourceIn: IntArray?): Result {
        val n = candidates.size
        if (n == 0) return Result(candidates, null, sourceIn)
        val src = sourceIn?.takeIf { it.size == n }
        // v0.9.129：先判定是否存在需要过滤的英文/混输候选；纯中文候选的常见路径不再为带撇号预编辑
        // 预先 replace+lowercase 分配一份 raw 串。
        var hasPreedit = false
        for (ch in preedit) {
            if (ch != '\'') { hasPreedit = true; break }
        }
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
        if (!hasHidden && (!hasPreedit || (!hasAscii && !hasMixed))) return Result(candidates, null, src)

        var clean = true
        for (ch in preedit) {
            if (ch == '\'' || ch in 'A'..'Z') { clean = false; break }
        }
        val raw = if (clean) preedit else preedit.replace("'", "").lowercase(Locale.ROOT)

        // 候选过滤规则：
        // 1) 用户主动隐藏的词一律剔除；
        // 2) 组字态里混入的纯英文/拼音候选（如 nih 的 nihilism、ni'hao）不推荐：
        //    有中文等非英文候选时全部剔除；没有任何中文候选时才保留与原始输入完全一致的英文词。
        val out = ArrayList<String>(n)
        val ids = IntArray(n)
        val outSrc = if (src != null) IntArray(n) else null
        var count = 0
        for (i in 0 until n) {
            val w = candidates[i]
            if (hiddenWords.isNotEmpty() && w in hiddenWords) continue
            if (hasPreedit && isPureAsciiWord(w)) {
                // v0.9.97 纯拼音核心：已有中文候选时所有纯英文候选一律剔除（热词英文路径已移除）；
                // 仅无任何中文候选时保留与原始输入完全一致的英文词。
                if (hasNonAscii) {
                    continue
                } else if (!w.equals(raw, ignoreCase = true) || w.indexOf('\'') >= 0) {
                    continue
                }
            }
            // 汉字 + 英文/拼音混合候选（如「变小nxiao」）：v0.9.97 起不再合成/保留任何英文尾词。
            if (hasPreedit && isMixedHanAscii(w)) continue
            out.add(w)
            ids[count] = i
            outSrc?.set(count, src?.get(i) ?: 0)
            count++
        }
        // 顺序/元素都没变时返回原列表引用，配合上游 CandidateBar 引用缓存
        var identity = count == n
        if (identity) {
            for (i in 0 until n) if (ids[i] != i) { identity = false; break }
        }
        return if (identity) Result(candidates, null, src)
        else Result(out, ids.copyOf(count), outSrc?.copyOf(count))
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

    private fun isPureAsciiWord(w: String): Boolean {
        if (w.isEmpty()) return false
        for (ch in w) {
            if (!(ch in 'a'..'z' || ch in 'A'..'Z' || ch == '\'' || ch == '-')) return false
        }
        return true
    }
}
