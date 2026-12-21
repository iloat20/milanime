package com.milanime

import java.util.Locale

/**
 * 上下文感知拼音纠错候选生成（纯 Kotlin / 纯 JVM，离线、无 Android API、确定性）：
 * - 只对「切不成合法全拼」的含噪字母串做纠错；正常全拼与纯声母简拼（w's'y'w）不动；
 * - 纠错手段按代价从低到高：触点方向邻键替换、模糊音/前后鼻音替换（zh/z、ch/c、sh/s、
 *   n/l、f/h、r/l、an/ang、en/eng、in/ing、uan/uang）、相邻颠倒、多打一字母（删除）、
 *   键位近邻替换、漏打一字母（插入）；带分隔符的输入再做分段级纠错；
 * - 每个候选都必须能被 [CandidateRanker.segmentCount] 完整切分为合法音节才保留；
 * - 最终由 NativeBridge.probeCorrections 在原引擎会话里结合词频、上下文与本机学习择优。
 *
 * 性能约束：输入字母数上限 [MAX_RAW_LETTERS]，单层编辑候选数 O(n × 字母表常数)，
 * 每个候选只做一次 O(n×6) 的音节切分 DP；不做笛卡尔积组合，避免 O(n³) 爆炸。
 */
object PinyinCorrection {
    /** 一次最多交给引擎试算的纠错串数量，避免逐键探测过重（ImeService 按此常量截断） */
    const val MAX_VARIANTS = 8

    /** 输入字母数硬上限，超长直接放弃，保证单次调用耗时可控 */
    private const val MAX_RAW_LETTERS = 24

    /** v0.9.103：逐类纠错规则位掩码（与 [PinyinEditCost] 共用），默认全开；可逐类验证误改率。 */
    const val RULE_TRANSPOSITION = PinyinEditCost.RULE_TRANSPOSITION
    const val RULE_NEIGHBOR = PinyinEditCost.RULE_NEIGHBOR
    const val RULE_DELETION = PinyinEditCost.RULE_DELETION
    const val RULE_INSERTION = PinyinEditCost.RULE_INSERTION
    const val RULE_FUZZY = PinyinEditCost.RULE_FUZZY
    const val RULE_ALL = PinyinEditCost.RULE_ALL

    /** 快速键位近邻表（避免每个字母临时扫全表） */
    private val KEY_NEIGHBORS: Map<Char, List<Char>> = buildMap {
        for (c in 'a'..'z') put(c, TouchPredecoder.neighborLetters(c))
    }

    /** 漏打字母时只尝试常见元音与 n/g，覆盖多数漏字错拼且避免全字母插入导致候选爆炸 */
    private const val INSERT_LETTERS = "aeiounhg"

    /** 合法声母简拼单字母（b p m f d t n l g k h j q x r z c s y w）；元音单字母不算简拼 */
    private val INITIALS = "bpmfdtnlgkhjqxrzcsyw".toSet()

    /** 多字母模糊音 / 前后鼻音对：双向尝试替换，长串在前避免被单字母规则抢先 */
    private val FUZZY_MULTI: List<Pair<String, String>> = listOf(
        "zh" to "z", "ch" to "c", "sh" to "s",
        "iang" to "ian", "uang" to "uan", "ang" to "an",
        "eng" to "en", "ing" to "in", "ong" to "un"
    )

    /** 单字母模糊音：n/l、f/h、r/l、k/g（双向） */
    private val FUZZY_SINGLE: List<Pair<String, String>> = listOf(
        "n" to "l", "f" to "h", "r" to "l", "k" to "g"
    )

    /** 模糊音替换代价：属于发音相近的低代价纠错 */
    private const val COST_FUZZY = 2

    private fun isValid(raw: String): Boolean = CandidateRanker.segmentCount(raw) > 0

    /**
     * 短错拼纠错结果是否允许提到候选首位：仅 3..8 个字母、非纯声母简拼、且整串确实切不成合法音节。
     * 长句/中英混输（>8 字母）仍只追加尾部，避免用短纠错词覆盖整句。
     */
    fun shouldPromoteShortCorrection(preedit: String): Boolean {
        val lower = preedit.lowercase(Locale.ROOT)
        val rawSb = StringBuilder(lower.length)
        var hasSep = false
        for (ch in lower) {
            when {
                ch in 'a'..'z' -> rawSb.append(ch)
                ch == '\'' -> hasSep = true
                else -> return false
            }
        }
        val raw = rawSb.toString()
        // 仅限短双段错拼（4..6 字母、≤2 段）：排除 xie'x'e 这类多段可还原输入和 wo'yao'ip'o 混输长串
        if (raw.length !in 4..6) return false
        if (hasSep) {
            val segs = lower.split('\'')
            if (segs.size > 2) return false
            if (segs.all { it.isNotEmpty() && it.length == 1 && it[0] in INITIALS }) return false
        }
        return !isValid(raw)
    }

    /**
     * v0.9.95：本身就是合法音节、但存在低风险可恢复笔误的长串：
     * 1) 末尾重复字母（zhongguoo / jintiantianqizhenhaoo）删去最后一个重复字母后仍是合法拼音；
     * 2) 6 字母及以上的相邻换位（zhonggou ↔ zhongguo）换位后是合法拼音。
     * 只有引擎 probe 确认同长度词频显著更优后，纠错结果才允许提到首位（见 [correctionOrder]）。
     * 短词（<6 且非重复尾字母）与声母简拼不在此列，避免误伤正常输入。
     */
    fun isRecoverableValidTypo(preedit: String): Boolean {
        val raw = normalizedRaw(preedit) ?: return false
        if (raw.length < 4 || !isValid(raw)) return false
        if (raw[raw.length - 1] == raw[raw.length - 2] && isValid(raw.dropLast(1))) return true
        return isRecoverableTransposition(preedit)
    }

    /** 合法音节相邻换位（≥6 字母、换位后音节数不变，如 zhonggou→zhongguo）——高置信笔误，可覆盖普通精确候选。 */
    fun isRecoverableTransposition(preedit: String): Boolean {
        val raw = normalizedRaw(preedit) ?: return false
        if (raw.length < 6 || !isValid(raw)) return false
        // 末尾重复字母（zhongguoo）保留原始整句首选，不按换位笔误强推
        if (raw[raw.length - 1] == raw[raw.length - 2] && isValid(raw.dropLast(1))) return false
        val rawSyllables = CandidateRanker.segmentCount(raw)
        for (i in 0 until raw.length - 1) {
            if (raw[i] == raw[i + 1]) continue
            val swapped = raw.substring(0, i) + raw[i + 1] + raw[i] + raw.substring(i + 2)
            // 只接受换位后音节数不变的合法串（zhonggou↔zhongguo 均为 2 段）；bianxiao 换位成 binaxiao 会变 3 段，不是同一次笔误
            if (isValid(swapped) && CandidateRanker.segmentCount(swapped) == rawSyllables) return true
        }
        return false
    }

    private fun normalizedRaw(preedit: String): String? {
        val lower = preedit.lowercase(Locale.ROOT)
        val rawSb = StringBuilder(lower.length)
        for (ch in lower) {
            when {
                ch in 'a'..'z' -> rawSb.append(ch)
                ch == '\'' -> Unit
                else -> return null
            }
        }
        return rawSb.toString()
    }

    /** 纠错候选合并顺序：仅当精确桶为空/允许补位且 probe 通过时才把前 2 条纠错词提到前面，其余未出现词追加尾部。 */
    data class CorrectionOrder(val front: List<String>, val tail: List<String>)

    /**
     * v0.9.103 硬分层：`allowPromote` 为 false（候选里已有精确/简拼/模糊/补全）时，
     * 纠错词只作为尾部附加项，绝不覆盖更高优先级候选；为 true 时才允许在精确候选不足时补位。
     */
    fun correctionOrder(
        preedit: String,
        corr: List<String>,
        existing: List<String>,
        allowPromote: Boolean = true
    ): CorrectionOrder {
        if (corr.isEmpty()) return CorrectionOrder(emptyList(), emptyList())
        val existingSet = HashSet<String>(existing.size * 2)
        existingSet.addAll(existing)
        val cands = ArrayList<String>(corr.size)
        val seenCand = HashSet<String>(corr.size * 2)
        for (w in corr) if (w.isNotEmpty() && seenCand.add(w)) cands.add(w)
        if (cands.isEmpty()) return CorrectionOrder(emptyList(), emptyList())
        if (allowPromote && (shouldPromoteShortCorrection(preedit) || isRecoverableValidTypo(preedit))) {
            val front = cands.take(2)
            val frontSet = HashSet<String>(2)
            frontSet.addAll(front)
            val tail = cands.filter { it !in frontSet && it !in existingSet }
            return CorrectionOrder(front, tail)
        }
        val tail = cands.filter { it !in existingSet }
        return CorrectionOrder(emptyList(), tail)
    }

    /** 纠错合并结果：words/map/localWords 与 ImeService.MergedDisplay 同构，供 ImeService 与 JVM 产品评测共享。 */
    data class CorrectionMerge(val words: List<String>, val map: IntArray, val local: Array<String?>?)

    /**
     * 执行纠错合并：
     * - front 中的词若已在现有候选里，移动到首位并保留其引擎下标映射；不在的先合成（map=-1/local=word）；
     * - 其余现有候选保持相对顺序；tail 仅追加新词（map=-1/local=word）。
     * 返回 null 表示无需改动。
     */
    fun mergeCorrections(order: CorrectionOrder, words: List<String>, map: IntArray?, local: Array<String?>?): CorrectionMerge? {
        if (order.front.isEmpty() && order.tail.isEmpty()) return null
        val consumed = BooleanArray(words.size)
        val total = order.front.size + words.size + order.tail.size
        val outWords = ArrayList<String>(total)
        val outMap = IntArray(total)
        val outLocal = ArrayList<String?>(total)
        var pos = 0
        for (w in order.front) {
            var hit = -1
            for (i in words.indices) if (!consumed[i] && words[i] == w) { hit = i; break }
            if (hit >= 0) {
                consumed[hit] = true
                val id = map?.getOrNull(hit) ?: hit
                outWords.add(words[hit]); outMap[pos] = id
                outLocal.add(if (id < 0) (local?.getOrNull(hit) ?: words[hit]) else null)
            } else {
                outWords.add(w); outMap[pos] = -1; outLocal.add(w)
            }
            pos++
        }
        for (i in words.indices) {
            if (consumed[i]) continue
            val w = words[i]
            val id = map?.getOrNull(i) ?: i
            outWords.add(w); outMap[pos] = id
            outLocal.add(if (id < 0) (local?.getOrNull(i) ?: w) else null)
            pos++
        }
        for (w in order.tail) {
            outWords.add(w); outMap[pos] = -1; outLocal.add(w); pos++
        }
        return CorrectionMerge(outWords, outMap, outLocal.toTypedArray())
    }

    /**
     * 生成纠错候选串（按代价排序、已去重）。
     * touchDx/touchDy 与 raw 的字母按位置对齐；未知位置传 NaN。
     */
    fun variants(
        preedit: String,
        touchDx: FloatArray = FloatArray(0),
        touchDy: FloatArray = FloatArray(0),
        rules: Int = RULE_ALL
    ): List<String> {
        val key = variantCacheKey(preedit, touchDx, touchDy, rules)
        synchronized(variantCache) { variantCache[key]?.let { return it } }
        val result = variantsUncached(preedit, touchDx, touchDy, rules)
        synchronized(variantCache) { variantCache[key] = result }
        return result
    }

    /** v0.9.96（P2-2）：相同 preedit + 触点偏移不重复生成/排序；小型 LRU 最多 32 条，确定性纯函数结果可复用。 */
    private val variantCache = object : LinkedHashMap<String, List<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean = size > 32
    }

    private fun variantCacheKey(preedit: String, touchDx: FloatArray, touchDy: FloatArray, rules: Int): String {
        if (touchDx.isEmpty() && touchDy.isEmpty() && rules == RULE_ALL) return preedit
        val sb = StringBuilder(preedit.length + 20 + (touchDx.size + touchDy.size) * 6)
        sb.append(preedit).append('|').append(rules).append('|')
        for (v in touchDx) sb.append(v).append(',')
        sb.append('|')
        for (v in touchDy) sb.append(v).append(',')
        return sb.toString()
    }

    private fun variantsUncached(
        preedit: String,
        touchDx: FloatArray,
        touchDy: FloatArray,
        rules: Int
    ): List<String> {
        if (preedit.isEmpty()) return emptyList()
        val lower = preedit.lowercase(Locale.ROOT)
        val rawSb = StringBuilder(lower.length)
        var hasSeparator = false
        for (ch in lower) {
            when {
                ch in 'a'..'z' -> rawSb.append(ch)
                ch == '\'' -> hasSeparator = true
                else -> return emptyList() // 非法字符（空格/数字/标点）安全放弃
            }
        }
        val raw = rawSb.toString()
        if (raw.length < 3 || raw.length > MAX_RAW_LETTERS) return emptyList()

        val segments = if (hasSeparator) lower.split('\'') else listOf(raw)
        // 纯声母简拼不是错拼：每段都是合法单字母声母（如 w's'y'w）时跳过；
        // 含元音单字母段（如 o'o'y 的 o）不算简拼，继续走纠错。
        if (hasSeparator && segments.all { it.length == 1 && it[0] in INITIALS }) return emptyList()
        // 已经是合法完整拼音（含连写可切分的整串，如 bianxiao）时默认不重复纠错；
        // v0.9.95 仅对两类可恢复笔误生成纠错串：末尾重复字母（删最后一个重复字母）与
        // 6+ 字母的相邻换位（如 zhonggou→zhongguo）。最终仍由引擎 probe 同长度词频≥3倍门禁确认。
        if (isValid(raw)) {
            val recovered = LinkedHashMap<String, Int>()
            fun offerRecovered(s: String, cost: Int) {
                if (s.length >= 2 && s != raw && !recovered.containsKey(s) && isValid(s)) recovered[s] = cost
            }
            if (rules and RULE_DELETION != 0 && raw.length >= 4 && raw[raw.length - 1] == raw[raw.length - 2]) {
                offerRecovered(raw.dropLast(1), 1)
            }
            if (rules and RULE_TRANSPOSITION != 0 && raw.length >= 6) {
                val rawSyllables = CandidateRanker.segmentCount(raw)
                for (i in 0 until raw.length - 1) {
                    if (raw[i] == raw[i + 1]) continue
                    val swapped = raw.substring(0, i) + raw[i + 1] + raw[i] + raw.substring(i + 2)
                    if (CandidateRanker.segmentCount(swapped) == rawSyllables) offerRecovered(swapped, 4)
                }
            }
            if (recovered.isEmpty()) return emptyList()
            return recovered.entries.sortedBy { it.value }.take(MAX_VARIANTS).map { it.key }
        }

        val ranked = LinkedHashMap<String, Int>()
        val offer: (String, Int) -> Unit = { s, cost ->
            if (s.length >= 2 && s != raw && !ranked.containsKey(s) && isValid(s)) ranked[s] = cost
        }

        val n = raw.length

        // 1) 触点预解码：落点偏到邻键的，优先尝试该邻键替换
        if (rules and RULE_NEIGHBOR != 0) for (i in 0 until n) {
            val dx = touchDx.getOrNull(i) ?: Float.NaN
            val dy = touchDy.getOrNull(i) ?: Float.NaN
            if (dx.isFinite() && dy.isFinite()) {
                for (alt in TouchPredecoder.preferredNeighbors(raw[i], dx, dy)) {
                    offer(raw.substring(0, i) + alt + raw.substring(i + 1), 1)
                }
            }
        }
        // 2) 多字母模糊音 / 前后鼻音替换
        if (rules and RULE_FUZZY != 0) {
            applyFuzzyMulti(raw, offer)
            // 3) 单字母模糊音 n/l、f/h、r/l
            applyFuzzySingle(raw, offer)
        }
        // 4) 相邻字母颠倒（如 nihoa → nihao）
        if (rules and RULE_TRANSPOSITION != 0) for (i in 0 until n - 1) {
            if (raw[i] == raw[i + 1]) continue
            offer(raw.substring(0, i) + raw[i + 1] + raw[i] + raw.substring(i + 2), 4)
        }
        // 5) 多打一字母（删除，如 nihkao → nihao / nikao）
        if (rules and RULE_DELETION != 0) for (i in 0 until n) {
            offer(raw.substring(0, i) + raw.substring(i + 1), 5)
        }
        // 6) 键位近邻替换（实体/触屏按错相邻键）
        if (rules and RULE_NEIGHBOR != 0) for (i in 0 until n) {
            for (alt in KEY_NEIGHBORS[raw[i]] ?: emptyList()) {
                offer(raw.substring(0, i) + alt + raw.substring(i + 1), 6)
            }
        }
        // 7) 漏打一字母（插入常见字母）
        if (rules and RULE_INSERTION != 0) for (i in 0..n) {
            for (ch in INSERT_LETTERS) {
                offer(raw.substring(0, i) + ch + raw.substring(i), 8)
            }
        }
        // 8) 分段级纠错：带分隔符输入逐段纠正为合法音节，再整串校验（避免跨段合并噪声）
        if (hasSeparator && segments.size > 1) {
            segmentLevelCorrect(segments, raw, offer, rules)
        }

        if (ranked.isEmpty()) return emptyList()
        // 既有启发式代价优先；同代价时用加权编辑距离精排（模糊音 0.2/0.3 < 普通替换 1.0）。
        return ranked.entries
            .sortedWith(compareBy<Map.Entry<String, Int>> { it.value }
                .thenBy { PinyinEditCost.distance(raw, it.key, rules) })
            .take(MAX_VARIANTS).map { it.key }
    }

    /** 对整串做双向多字母模糊音/鼻音替换，代价 [COST_FUZZY] */
    private fun applyFuzzyMulti(s: String, offer: (String, Int) -> Unit) {
        for ((a, b) in FUZZY_MULTI) {
            for ((left, right) in arrayOf(a to b, b to a)) {
                var i = 0
                while (i <= s.length - left.length) {
                    if (s.regionMatches(i, left, 0, left.length)) {
                        offer(s.substring(0, i) + right + s.substring(i + left.length), COST_FUZZY)
                    }
                    i++
                }
            }
        }
    }

    /** 对整串做双向单字母模糊音替换，代价 [COST_FUZZY] */
    private fun applyFuzzySingle(s: String, offer: (String, Int) -> Unit) {
        for ((a, b) in FUZZY_SINGLE) {
            for ((left, right) in arrayOf(a to b, b to a)) {
                for (i in s.indices) {
                    if (s.startsWith(left, i)) {
                        offer(s.substring(0, i) + right + s.substring(i + left.length), COST_FUZZY)
                    }
                }
            }
        }
    }

    /**
     * 分段级纠错：先为每段生成可切分为合法音节的低代价改法，
     * 以「各段最优改法」拼出基线候选；再逐段尝试该段其余合法改法（其余段保持基线）。
     * 只做单层段内编辑，段间不做笛卡尔积，控制候选规模。
     */
    private fun segmentLevelCorrect(
        segments: List<String>,
        raw: String,
        offer: (String, Int) -> Unit,
        rules: Int
    ) {
        val alts: List<List<Pair<String, Int>>> = segments.map { segmentCandidates(it, rules) }
        val baseline = segments.mapIndexed { i, seg -> alts[i].firstOrNull()?.first ?: seg }
        val baseCost = alts.sumOf { it.firstOrNull()?.second ?: 0 }
        val base = baseline.joinToString("")
        if (base != raw) offer(base, baseCost)

        alts.forEachIndexed { i, list ->
            if (list.size <= 1) return@forEachIndexed
            val keepCost = list.first().second
            for ((alt, cost) in list.drop(1)) {
                val parts = baseline.toMutableList()
                parts[i] = alt
                offer(parts.joinToString(""), baseCost - keepCost + cost)
            }
        }
    }

    /** 单段的合法音节改法（按代价升序）；原段本身合法时以代价 0 保留 */
    private fun segmentCandidates(seg: String, rules: Int): List<Pair<String, Int>> {
        val out = LinkedHashMap<String, Int>()
        val offer: (String, Int) -> Unit = { a, cost ->
            if (a.isNotEmpty() && CandidateRanker.segmentCount(a) > 0) {
                out[a] = minOf(out[a] ?: Int.MAX_VALUE, cost)
            }
        }
        if (rules and RULE_FUZZY != 0) {
            applyFuzzyMulti(seg, offer)
            applyFuzzySingle(seg, offer)
        }
        if (rules and RULE_TRANSPOSITION != 0) for (i in 0 until seg.length - 1) {
            if (seg[i] == seg[i + 1]) continue
            offer(seg.substring(0, i) + seg[i + 1] + seg[i] + seg.substring(i + 2), 4)
        }
        if (rules and RULE_DELETION != 0) for (i in seg.indices) offer(seg.substring(0, i) + seg.substring(i + 1), 5)
        if (rules and RULE_INSERTION != 0) for (i in 0..seg.length) {
            for (ch in INSERT_LETTERS) offer(seg.substring(0, i) + ch + seg.substring(i), 6)
        }
        if (rules and RULE_NEIGHBOR != 0) for (i in seg.indices) {
            for (alt in KEY_NEIGHBORS[seg[i]] ?: emptyList()) {
                offer(seg.substring(0, i) + alt + seg.substring(i + 1), 7)
            }
        }
        if (CandidateRanker.segmentCount(seg) > 0) out[seg] = 0
        return out.entries.sortedBy { it.value }.map { it.key to it.value }
    }
}
