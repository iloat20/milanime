package com.milanime

/**
 * v0.9.96：候选来源标签与配额隔离。
 * Rust 快照每个候选以 `\u0001<来源数字><词面>` 编码，经 JNI 原样送到 Kotlin；
 * 来源：0 精确全拼 / 1 简拼 / 2 模糊 / 3 纠错 / 4 混输 / 5 联想 / 6 动态（整句合成/快捷短语/个人/兜底）/ 7 补全 / 8 行内上下文建议 / 9 前缀候选。
 * v0.9.125：模糊音不再整体排在精确之后，而是与精确/简拼同属主层，按引擎词频竞争
 * （单音节按词频合并，多音节整词模糊优先于替补整句），确保 s/sh、un/ong 等真正可见。
 * 分层：精确+简拼+模糊+行内建议（0/1/2/8）→ 补全（7）→ 纠错（3）→ 辅助（4/5/6/9）；补全仍后置但不再挡住模糊。
 * map/local 同步重排。
 */
object CandidateSources {
    const val EXACT = 0
    const val JIANPIN = 1
    const val FUZZY = 2
    const val CORRECTION = 3
    const val MIXED = 4
    const val PREDICTION = 5
    const val DYNAMIC = 6
    const val COMPLETION = 7
    const val INLINE = 8
    const val PREFIX = 9
    private const val ENCODE_PREFIX = '\u0001'
    const val CORRECTION_CAP = 4
    const val MIXED_CAP = 4
    const val DYNAMIC_CAP = 48

    data class Decoded(val word: String, val source: Int)

    /** 解析 JNI 候选串；旧格式/无前缀按精确来源兜底，保持向后兼容。 */
    fun decode(encoded: String): Decoded {
        if (encoded.length >= 2 && encoded[0] == ENCODE_PREFIX && encoded[1] in '0'..'9') {
            return Decoded(encoded.substring(2), encoded[1] - '0')
        }
        return Decoded(encoded, EXACT)
    }

    fun encode(word: String, source: Int): String = "$ENCODE_PREFIX${source.coerceIn(0, 9)}$word"

    data class QuotaResult(
        val words: List<String>,
        val map: IntArray?,
        val local: Array<String?>?,
        val sources: IntArray
    )

    /** 优先级桶号：精确/简拼/模糊 0，补全 1，纠错 2，其余辅助 3。 */
    fun layerOf(source: Int): Int = when (source) {
        EXACT, JIANPIN, FUZZY, INLINE -> 0
        COMPLETION -> 1
        CORRECTION -> 2
        else -> 3
    }

    /** 是否存在比纠错更高优先级的候选（精确/简拼/模糊/补全）；存在时纠错不得被提到首位。 */
    fun hasHigherPriorityThanCorrection(sources: IntArray?): Boolean {
        if (sources == null) return false
        for (s in sources) if (layerOf(s) < layerOf(CORRECTION)) return true
        return false
    }

    /** 是否存在强精确候选（精确/简拼/行内建议；模糊属于软召回，不算强精确）。仅模糊/补全/前缀存在时允许纠错补位到前排。 */
    fun hasStrongExactCandidate(sources: IntArray?): Boolean {
        if (sources == null) return false
        for (s in sources) {
            if (s == EXACT || s == JIANPIN || s == INLINE) return true
        }
        return false
    }

    /**
     * 稳定硬分层 + 来源配额：
     * 1. 先按 精确/简拼/模糊 → 补全 → 纠错 → 辅助 分桶，桶内保持原有相对次序；
     * 2. 存在正常候选时，纠错/混输/动态超过配额的部分稳定移到全表尾部（不丢候选）；
     * 3. 返回 null 表示无需调整。
     */
    fun enforceQuota(
        words: List<String>,
        map: IntArray?,
        local: Array<String?>?,
        sources: IntArray?
    ): QuotaResult? {
        val n = words.size
        if (n <= 1 || sources == null || sources.size != n) return null
        // v0.9.129：常见路径（已按来源分层且未超配额）零分配直接返回。
        // 旧实现每次按键都新建 BooleanArray(n)+IntArray(12)，即使最终无需调整也产生两次分配。
        var primary = 0
        var corr = 0
        var mixed = 0
        var dynamic = 0
        var quotaOverflow = false
        var ordered = true
        var prevLayer = -1
        for (i in 0 until n) {
            val s = sources[i]
            val layer = layerOf(s)
            if (layer <= 1) primary++
            when (s) {
                CORRECTION -> {
                    corr++
                    if (corr > CORRECTION_CAP) quotaOverflow = true
                }
                MIXED -> {
                    mixed++
                    if (mixed > MIXED_CAP) quotaOverflow = true
                }
                DYNAMIC -> {
                    dynamic++
                    if (dynamic > DYNAMIC_CAP) quotaOverflow = true
                }
            }
            if (layer < prevLayer) ordered = false
            prevLayer = layer
        }
        if (ordered && (primary == 0 || !quotaOverflow)) return null

        val keep = BooleanArray(n) { true }
        if (primary > 0 && quotaOverflow) {
            corr = 0
            mixed = 0
            dynamic = 0
            for (i in 0 until n) {
                when (sources[i]) {
                    CORRECTION -> if (++corr > CORRECTION_CAP) keep[i] = false
                    MIXED -> if (++mixed > MIXED_CAP) keep[i] = false
                    DYNAMIC -> if (++dynamic > DYNAMIC_CAP) keep[i] = false
                }
            }
        }
        // 稳定计数排序键：0..3 正常分层；8..11 为配额溢出项（全部排到正常项之后）。
        val keyCount = 12
        val counts = IntArray(keyCount)
        fun keyAt(i: Int): Int = layerOf(sources[i]) + if (keep[i]) 0 else 8
        for (i in 0 until n) {
            counts[keyAt(i)]++
        }
        val cursor = IntArray(keyCount)
        for (k in 1 until keyCount) cursor[k] = cursor[k - 1] + counts[k - 1]
        val order = IntArray(n)
        for (i in 0 until n) order[cursor[keyAt(i)]++] = i

        val outWords = ArrayList<String>(n)
        val outSrc = ArrayList<Int>(n)
        val outMapList = IntArray(n)
        val outLocalList = ArrayList<String?>(n)
        var outCount = 0
        for (i in order) {
            val id = map?.getOrNull(i) ?: i
            outWords.add(words[i])
            outSrc.add(sources[i])
            outMapList[outCount] = id
            outLocalList.add(if (id < 0) (local?.getOrNull(i) ?: words[i]) else null)
            outCount++
        }
        var hasSynthetic = false
        for (i in 0 until outCount) if (outMapList[i] < 0) hasSynthetic = true
        val newLocal = if (!hasSynthetic) null else outLocalList.toTypedArray()
        return QuotaResult(outWords, outMapList, newLocal, outSrc.toIntArray())
    }
}
