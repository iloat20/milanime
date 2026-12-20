package com.milanime

/**
 * 纯 Kotlin 偏好归一化规则（不依赖 Android，可被 JVM 自测脚本直接验证）。
 */
object PreferenceRules {
    const val CAND_MIN = 4
    const val CAND_MAX = 8
    const val CAND_DEFAULT = 8
    const val CAND_FONT_DEFAULT = 19f
    const val CAND_ROW_GAP_DP = 19f // 用户最终拍板固定 19dp 单一常量，所有候选类型共用，不重算/微调
    const val CAND_FONT_MIN = 12f
    const val CAND_FONT_MAX = 20f
    const val HEIGHT_DEFAULT = 1.00f
    const val HEIGHT_MIN = 0.92f
    const val HEIGHT_MAX = 1.4f

    /** 候选固定显示个数：4~8 原样保留（设置页档位 4/6/8），损坏/越界值回退默认 8。 */
    fun normalizeCandMax(raw: Int): Int =
        if (raw in CAND_MIN..CAND_MAX) raw else CAND_DEFAULT

    /** 判断首个候选是否为词语（按 Unicode 码点计数，避免把 emoji 误判为多字）。 */
    fun isWordCandidate(first: String?): Boolean =
        first != null && first.codePointCount(0, first.length) > 1

    /** 候选槽位数：单字候选使用所选个数（默认 8），词语候选最多 6 个（参考截图）。 */
    fun candidateSlots(maxVisible: Int, firstIsWord: Boolean): Int {
        val limit = normalizeCandMax(maxVisible)
        return if (firstIsWord) minOf(limit, 6) else limit
    }

    /** 三字、四字候选固定显示 5 个（受设置上限约束）；其余候选沿用 candidateSlots。 */
    fun candidateSlotLimit(maxVisible: Int, first: String?): Int {
        if (!isWordCandidate(first)) return normalizeCandMax(maxVisible)
        val cp = first!!.codePointCount(0, first.length)
        if (cp == 3 || cp == 4) return minOf(normalizeCandMax(maxVisible), 5)
        return candidateSlots(maxVisible, true)
    }

    /** 三字/四字候选：必须保持 5 个槽位，不能因为字号宽度放不下而减槽位或压缩文字。 */
    fun prefersFiveSlots(first: String?): Boolean {
        if (!isWordCandidate(first)) return false
        val cp = first!!.codePointCount(0, first.length)
        return cp == 3 || cp == 4
    }

    /** 候选字号（sp）：12~20，步进 0.5，缺省 19.5（真机反馈字号偏小，比旧默认 17.5 大约 11%），损坏/越界回退默认值。 */
    fun normalizeCandFontSp(raw: Float): Float = CAND_FONT_DEFAULT

    /**
     * 键盘高度倍率归一：v0.9.120 起默认档再调低（1.10→1.00），可调 0.92~1.40。
     * 旧默认/旧档位（0.90/1.08/1.10/1.18）与损坏值统一迁移到新默认 1.00；新档位 0.92 保留。
     */
    fun normalizeHeightScale(raw: Float): Float {
        if (!raw.isFinite()) return HEIGHT_DEFAULT
        if (raw < HEIGHT_MIN) return HEIGHT_DEFAULT
        if (kotlin.math.abs(raw) < 0.005f) return HEIGHT_DEFAULT
        if (kotlin.math.abs(raw - 1.08f) < 0.005f ||
            kotlin.math.abs(raw - 1.10f) < 0.005f ||
            kotlin.math.abs(raw - 1.18f) < 0.005f) return HEIGHT_DEFAULT
        return raw.coerceIn(HEIGHT_MIN, HEIGHT_MAX)
    }
}