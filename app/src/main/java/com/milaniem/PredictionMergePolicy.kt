package com.milaniem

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

    fun merge(engineWords: List<String>, baseMap: IntArray?, localPreds: List<String>): Merged {
        val merged = ArrayList<String>(engineWords.size + localPreds.size)
        val mergedMap = ArrayList<Int>(engineWords.size + localPreds.size)
        val mergedLocal = ArrayList<String?>()
        for (lw in localPreds) {
            val enginePos = engineWords.indexOf(lw)
            if (enginePos >= 0) {
                merged.add(lw)
                mergedMap.add(baseMap?.get(enginePos) ?: enginePos)
                mergedLocal.add(null)
            } else {
                merged.add(lw)
                mergedMap.add(-1)
                mergedLocal.add(lw)
            }
        }
        for (j in engineWords.indices) {
            val w = engineWords[j]
            if (w in localPreds) continue
            merged.add(w)
            mergedMap.add(baseMap?.get(j) ?: j)
            mergedLocal.add(null)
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
