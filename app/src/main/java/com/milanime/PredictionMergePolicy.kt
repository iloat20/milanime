package com.milanime

/**
 * 预测态（preedit 为空，prediction=true）把本地学到的联想词合并进引擎联想候选时，
 * 统一生成 显示下标 → 引擎快照下标 / 本地词 的映射，保证点击上屏的就是看到的那个词。
 * - 本地词在引擎列表里存在：复用引擎下标，避免 selectSnapshot 落到别的词；
 * - 纯本地词：map=-1，local[display]=词本身；
 * - 引擎词：map=baseMap[enginePos] ?: enginePos（baseMap 是过滤前快照下标）。
 * 顺序与元素都未变时 map 返回 null（identity）。
 */
object PredictionMergePolicy {
    data class Merged(
        val words: List<String>,
        val map: IntArray?,
        val localWords: Array<String?>,
    )

    fun merge(
        engineWords: List<String>,
        baseMap: IntArray?,
        localPreds: List<String>,
        maxWords: Int = CandidateUi.MAX_CANDIDATES
    ): Merged {
        val cap = maxWords.coerceAtLeast(0)
        val merged = ArrayList<String>(minOf(cap, engineWords.size + localPreds.size))
        val mergedMap = ArrayList<Int>(minOf(cap, engineWords.size + localPreds.size))
        val mergedLocal = ArrayList<String?>()
        val seen = HashSet<String>(engineWords.size + localPreds.size)
        fun append(word: String, enginePos: Int): Boolean {
            if (merged.size >= cap || !seen.add(word)) return false
            merged.add(word)
            if (enginePos >= 0) {
                mergedMap.add(baseMap?.getOrNull(enginePos) ?: enginePos)
                mergedLocal.add(null)
            } else {
                mergedMap.add(-1)
                mergedLocal.add(word)
            }
            return true
        }
        for (lw in localPreds) {
            if (lw.isEmpty()) continue
            val enginePos = engineWords.indexOf(lw)
            append(lw, enginePos)
            if (merged.size >= cap) break
        }
        if (merged.size < cap) {
            for (j in engineWords.indices) {
                append(engineWords[j], j)
                if (merged.size >= cap) break
            }
        }
        var identity = mergedMap.size == merged.size
        if (identity) {
            for (i in mergedMap.indices) {
                if (mergedMap[i] != i) { identity = false; break }
            }
        }
        return Merged(merged, if (identity) null else mergedMap.toIntArray(), mergedLocal.toTypedArray())
    }

    /** 联想态首次退格只退出联想（不删已有文字）；组字/普通态退格走原路径。 */
    fun shouldDismissPredictionOnBackspace(chinese: Boolean, predictionShowing: Boolean, composing: Boolean): Boolean =
        chinese && !composing && predictionShowing
}
