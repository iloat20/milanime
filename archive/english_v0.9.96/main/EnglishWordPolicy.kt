package com.milaniem

/**
 * 26 键拼音组字态下的「整串常用英文词」判定（纯 Kotlin，主线程热路径）。
 *
 * 规则：
 * - 整串必须是纯小写字母（v0.9.86 起允许并忽略引擎音节分隔撇号 `'`，如 `ip'o`→`ipo`→`IPO`、
 *   `k'xian`→`kxian`→`K线`），长度 ≥ [MIN_LEN]；大写或其他字符仍不介入
 *   （中英混输尾词由 [CandidateRanker.englishTail] 处理，短词如 `ai`→`AI` 由现有纯英文完全匹配置顶处理）。
 * - 命中内置常用英文词表（[EnglishCommonWords]，离线按 SCOWL 词频 Top 6000 提取）：
 *   * 不能完整切成合法拼音音节 → [Verdict.TOP]：英文原词作为首候选；
 *   * 能完整切成合法拼音音节（如 you/are/can 这类英拼同形串）→ [Verdict.APPEND]：
 *     只低优先级追加，绝不置顶，避免干扰纯拼音首选。
 *
 * 查询为 HashSet O(1) + 短串音节 DP，每键不打开 SQLite、不做分配外的重活。
 */
object EnglishWordPolicy {
    enum class Verdict { NONE, TOP, APPEND }

    data class Match(val word: String, val verdict: Verdict)

    private const val MIN_LEN = 2

    /** 中文拼音候选里允许保留的短英文/热词：最多 2–4 字母；超长仅明确热词（K线/kxian 等）例外。 */
    private const val MAX_PINYIN_EN_LEN = 4

    /** 明确允许进入拼音候选的缩写/热词（展示形）；普通长英文词（shipping/teacher/glass/class）严禁注入。 */
    private val HOTWORDS: Map<String, String> = mapOf(
        "ai" to "AI",
        "ipo" to "IPO",
        "etf" to "ETF",
        "gdp" to "GDP",
        "cpi" to "CPI",
        "cfo" to "CFO",
        "gpu" to "GPU",
        "ppt" to "PPT",
        "wifi" to "wifi",
        "kxian" to "K线",
        "kline" to "K线"
    )

    fun isHotword(word: String): Boolean = HOTWORDS.containsKey(word.trim().lowercase(java.util.Locale.ROOT))

    fun isHotwordDisplay(word: String): Boolean {
        val lower = word.trim().lowercase(java.util.Locale.ROOT)
        return HOTWORDS.containsKey(lower) || HOTWORDS.values.any { it.equals(word, ignoreCase = true) }
    }

    /** 拼音候选/混输尾词是否允许英文词：仅 2–4 字母短词或明确热词；长普通英文词一律不进入拼音候选。 */
    fun isAllowedPinyinEnglishWord(word: String): Boolean {
        val w = word.trim().lowercase(java.util.Locale.ROOT)
        if (w.isEmpty()) return false
        if (HOTWORDS.containsKey(w)) return true
        return w.length <= MAX_PINYIN_EN_LEN && EnglishCommonWords.contains(w)
    }

    /** 纯英文输入模式（英文键位直输）可用英文词展示形；不受中文拼音候选的长度收紧限制。 */
    fun lookupEnglishModeDisplay(word: String): String? {
        val w = word.trim().lowercase(java.util.Locale.ROOT)
        if (w.isEmpty()) return null
        HOTWORDS[w]?.let { return it }
        if (!EnglishCommonWords.contains(w)) return null
        return EnglishCommonWords.displayOf(w)
    }

    /**
     * 判定预编辑串是否为整串常用英文词。返回 null 表示不注入英文候选。
     * [word] 为词典展示形（保留大小写，如 dvd→DVD）。
     */
    fun match(preedit: String): Match? {
        if (preedit.length < MIN_LEN) return null
        // 引擎按音节插入的撇号（如 ip'o / etf / kxian）只是展示分隔，判定英文整词时去掉；
        // 其余非小写字母字符仍拒绝（数字/符号/大写不在此策略范围）。
        var normalized = preedit
        if (normalized.indexOf('\'') >= 0) {
            val sb = StringBuilder(normalized.length)
            for (ch in normalized) if (ch != '\'') sb.append(ch)
            normalized = sb.toString()
        }
        if (normalized.length < MIN_LEN) return null
        for (ch in normalized) {
            if (ch !in 'a'..'z') return null
        }
        val hot = HOTWORDS[normalized]
        if (hot != null) return Match(hot, Verdict.TOP)
        if (!isAllowedPinyinEnglishWord(normalized)) return null
        val display = EnglishCommonWords.displayOf(normalized)
        val verdict = if (CandidateRanker.segmentCount(normalized) >= 1) Verdict.APPEND else Verdict.TOP
        return Match(display, verdict)
    }
}
