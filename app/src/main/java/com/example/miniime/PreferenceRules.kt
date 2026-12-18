package com.example.miniime

/**
 * 纯 Kotlin 偏好归一化规则（不依赖 Android，可被 JVM 自测脚本直接验证）。
 */
object PreferenceRules {
    const val CAND_MIN = 4
    const val CAND_MAX = 8
    const val CAND_DEFAULT = 8
    const val CAND_FONT_DEFAULT = 17.5f
    const val CAND_FONT_MIN = 12f
    const val CAND_FONT_MAX = 18f
    const val HEIGHT_DEFAULT = 1.10f
    const val HEIGHT_MIN = 1.10f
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

    /** 候选字号（sp）：12~18，步进 0.5，缺省 17.5（参考截图实测字高约 52px@3.5x ≈ 17.5sp），损坏/越界回退默认值。 */
    fun normalizeCandFontSp(raw: Float): Float {
        if (!raw.isFinite()) return CAND_FONT_DEFAULT
        val stepped = kotlin.math.round(raw * 2f) / 2f
        return if (stepped in CAND_FONT_MIN..CAND_FONT_MAX) stepped else CAND_FONT_DEFAULT
    }

    /** 旧版紧凑高度（<1.1）与旧默认大键盘 1.18 统一迁移到当前默认 1.10；其余限制在 1.10~1.4。 */
    fun normalizeHeightScale(raw: Float): Float =
        if (!raw.isFinite() || raw < 1.1f || kotlin.math.abs(raw - 1.18f) < 0.005f) HEIGHT_DEFAULT
        else raw.coerceIn(HEIGHT_MIN, HEIGHT_MAX)
}