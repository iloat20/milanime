package com.example.miniime

/**
 * 候选过滤（纯 Kotlin，可 JVM 自测）：
 * 只按用户主动隐藏的「不再推荐」词表过滤，不再按拼音音节数硬丢弃较长/较短候选。
 * 引擎本身已按拼音匹配度排序，硬过滤会把「你好像 / 你好多」等合理候选误删；
 * 重复尾字母纠错交给 CandidateRanker 做排序提升。
 * baseMap 只在过滤导致长度变化时非空：display 下标 → 引擎候选下标。
 */
object CandidateFilter {
    data class Result(val words: List<String>, val baseMap: IntArray?)

    fun filter(candidates: List<String>, hiddenWords: Set<String>): Result {
        if (hiddenWords.isEmpty()) return Result(candidates, null)
        val out = ArrayList<String>(candidates.size)
        var map: IntArray? = null
        for (i in candidates.indices) {
            val w = candidates[i]
            if (w in hiddenWords) {
                if (map == null) {
                    map = IntArray(candidates.size)
                    for (k in out.indices) map[k] = k
                }
                continue
            }
            if (map != null) map[out.size] = i
            out.add(w)
        }
        val trimmed = if (out.size != candidates.size) map?.copyOf(out.size) else null
        return Result(out, trimmed)
    }
}
