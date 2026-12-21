package com.milanime

/**
 * v0.9.103：带代价表的加权拼音编辑距离（纯 Kotlin，离线、无分配复用局部 DP 矩阵）。
 *
 * 把南方方言模糊音与一般拼写错误统一到同一把尺子上：
 * - 平翘舌 / 前后鼻音 / n-l / f-h / r-l 等模糊音替换走低代价（0.2~0.3）；
 * - 相邻换位、漏打、多打、邻键误触分别由位掩码开关控制，代价高于模糊音；
 * - 普通替换为高代价 1.0，避免把任意错串纠成不相干音节。
 * 该距离只用于纠错候选的召回校验与同代价排序，不参与引擎精确候选排序。
 */
object PinyinEditCost {
    const val RULE_TRANSPOSITION = 1
    const val RULE_NEIGHBOR = 2
    const val RULE_DELETION = 4
    const val RULE_INSERTION = 8
    const val RULE_FUZZY = 16
    const val RULE_ALL = RULE_TRANSPOSITION or RULE_NEIGHBOR or RULE_DELETION or RULE_INSERTION or RULE_FUZZY

    private const val COST_SUBSTITUTE = 1.0f
    private const val COST_NEIGHBOR = 0.45f
    private const val COST_TRANSPOSE = 0.4f
    private const val COST_DELETE = 0.6f
    private const val COST_INSERT = 0.7f
    private const val INF = 1e9f

    private data class FuzzyPair(val a: String, val b: String, val cost: Float)

    /** 与 Rust 引擎 13 组模糊音规则对齐；多字母对按整段低代价匹配，顺序长的在前。 */
    private val FUZZY_PAIRS = listOf(
        FuzzyPair("zh", "z", 0.3f),
        FuzzyPair("ch", "c", 0.3f),
        FuzzyPair("sh", "s", 0.3f),
        FuzzyPair("ian", "iang", 0.2f),
        FuzzyPair("uan", "uang", 0.2f),
        FuzzyPair("un", "ong", 0.25f),
        FuzzyPair("in", "ing", 0.2f),
        FuzzyPair("en", "eng", 0.2f),
        FuzzyPair("an", "ang", 0.2f),
        FuzzyPair("n", "l", 0.3f),
        FuzzyPair("f", "h", 0.3f),
        FuzzyPair("r", "l", 0.3f),
        FuzzyPair("k", "g", 0.3f)
    )

    private fun singleFuzzy(a: Char, b: Char): Float {
        if ((a == 'n' && b == 'l') || (a == 'l' && b == 'n')) return 0.3f
        if ((a == 'f' && b == 'h') || (a == 'h' && b == 'f')) return 0.3f
        if ((a == 'r' && b == 'l') || (a == 'l' && b == 'r')) return 0.3f
        if ((a == 'k' && b == 'g') || (a == 'g' && b == 'k')) return 0.3f
        return COST_SUBSTITUTE
    }

    /**
     * 加权编辑距离：typed 是用户输入字母串，candidate 是合法拼音候选串（均已去分隔符小写）。
     * 不分配除 DP 矩阵外的临时对象；短拼音串（<24 字母）耗时为微秒级。
     */
    fun distance(typed: String, candidate: String, rules: Int = RULE_ALL): Float {
        val n = typed.length
        val m = candidate.length
        if (n == 0) return if (rules and RULE_INSERTION != 0) m * COST_INSERT else if (m == 0) 0f else INF
        if (m == 0) return if (rules and RULE_DELETION != 0) n * COST_DELETE else INF
        val w = m + 1
        val dp = FloatArray((n + 1) * w) { INF }
        dp[0] = 0f
        for (j in 1..m) {
            if (rules and RULE_INSERTION != 0) dp[j] = j * COST_INSERT
        }
        for (i in 1..n) {
            val row = i * w
            val prevRow = (i - 1) * w
            if (rules and RULE_DELETION != 0) dp[row] = i * COST_DELETE
            for (j in 1..m) {
                var best = dp[prevRow + j - 1] + if (typed[i - 1] == candidate[j - 1]) 0f else substitutionCost(typed, candidate, i, j, rules)
                if (rules and RULE_DELETION != 0) {
                    val v = dp[prevRow + j] + COST_DELETE
                    if (v < best) best = v
                }
                if (rules and RULE_INSERTION != 0) {
                    val v = dp[row + j - 1] + COST_INSERT
                    if (v < best) best = v
                }
                if (rules and RULE_TRANSPOSITION != 0 && i >= 2 && j >= 2 &&
                    typed[i - 1] == candidate[j - 2] && typed[i - 2] == candidate[j - 1]) {
                    val v = dp[(i - 2) * w + (j - 2)] + COST_TRANSPOSE
                    if (v < best) best = v
                }
                if (rules and RULE_FUZZY != 0) {
                    for (p in FUZZY_PAIRS) {
                        if (i >= p.a.length && j >= p.b.length &&
                            typed.regionMatches(i - p.a.length, p.a, 0, p.a.length) &&
                            candidate.regionMatches(j - p.b.length, p.b, 0, p.b.length)) {
                            val v = dp[(i - p.a.length) * w + (j - p.b.length)] + p.cost
                            if (v < best) best = v
                        }
                        if (i >= p.b.length && j >= p.a.length &&
                            typed.regionMatches(i - p.b.length, p.b, 0, p.b.length) &&
                            candidate.regionMatches(j - p.a.length, p.a, 0, p.a.length)) {
                            val v = dp[(i - p.b.length) * w + (j - p.a.length)] + p.cost
                            if (v < best) best = v
                        }
                    }
                }
                dp[row + j] = best
            }
        }
        return dp[n * w + m]
    }

    /** 单字符替换代价：先查模糊单音，再看 QWERTY 邻键；对应规则关闭时退化为普通替换。 */
    private fun substitutionCost(typed: String, candidate: String, i: Int, j: Int, rules: Int): Float {
        val a = typed[i - 1]
        val b = candidate[j - 1]
        if (rules and RULE_FUZZY != 0) {
            val f = singleFuzzy(a, b)
            if (f < COST_SUBSTITUTE) return f
        }
        if (rules and RULE_NEIGHBOR != 0 && TouchPredecoder.neighborLetters(a).contains(b)) {
            return COST_NEIGHBOR
        }
        return COST_SUBSTITUTE
    }
}
