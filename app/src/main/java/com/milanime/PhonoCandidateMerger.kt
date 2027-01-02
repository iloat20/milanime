package com.milanime

/**
 * 把 PhonoP2C 整句候选作为「本地专属候选」插入现有候选列表（不改变 Rust 快照协议）。
 *
 * 默认插在引擎前 8 个候选之后：不改变引擎 Top1/Top5/Top8 的顺序与口径，同时让整句模型候选
 * 出现在候选栏横滑/展开网格中；无基础词典的实验模型因此只做增量补充，不取代生产排序。
 */
object PhonoCandidateMerger {
    data class Merged(val words: List<String>, val map: IntArray, val local: Array<String?>)

    /** 无有效 Phono 候选或全部与引擎重复时返回 null，调用方继续使用原始引擎列表。 */
    fun merge(
        engine: List<String>,
        phono: List<String>,
        maxPhono: Int = 3,
        maxWordChars: Int = 48,
        insertAfter: Int = 8,
    ): Merged? {
        if (phono.isEmpty() || maxPhono <= 0) return null
        val engineSet = HashSet<String>(engine.size * 2 + 1)
        for (w in engine) engineSet.add(w)
        val picked = ArrayList<String>(maxPhono)
        for (raw in phono) {
            if (picked.size >= maxPhono) break
            if (raw.isBlank() || raw.length > maxWordChars) continue
            if (engineSet.contains(raw) || picked.contains(raw)) continue
            picked.add(raw)
        }
        if (picked.isEmpty()) return null
        val total = engine.size + picked.size
        val words = ArrayList<String>(total)
        val map = ArrayList<Int>(total)
        val local = ArrayList<String?>(total)
        val phonoStart = insertAfter.coerceAtLeast(0).coerceAtMost(engine.size)
        for (i in 0 until phonoStart) {
            words.add(engine[i]); map.add(i); local.add(null)
        }
        for (w in picked) {
            words.add(w); map.add(-1); local.add(w)
        }
        for (i in phonoStart until engine.size) {
            words.add(engine[i]); map.add(i); local.add(null)
        }
        return Merged(words, map.toIntArray(), local.toTypedArray())
    }
}
