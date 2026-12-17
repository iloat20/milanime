package com.example.miniime

/**
 * 纯 Kotlin 偏好归一化规则（不依赖 Android，可被 JVM 自测脚本直接验证）。
 */
object PreferenceRules {
    const val CAND_MIN = 4
    const val CAND_MAX = 8
    const val CAND_DEFAULT = 8
    const val CAND_FONT_DEFAULT = 14.5f
    const val CAND_FONT_MIN = 12f
    const val CAND_FONT_MAX = 18f
    const val HEIGHT_DEFAULT = 1.18f
    const val HEIGHT_MIN = 1.18f
    const val HEIGHT_MAX = 1.4f

    /** 候选固定显示个数：4~8 原样保留（设置页档位 4/6/8），损坏/越界值回退默认 8。 */
    fun normalizeCandMax(raw: Int): Int =
        if (raw in CAND_MIN..CAND_MAX) raw else CAND_DEFAULT

    /** 候选字号（sp）：12~18，步进 0.5，缺省 14.5（与参考截图一致），损坏/越界回退默认值。 */
    fun normalizeCandFontSp(raw: Float): Float {
        if (!raw.isFinite()) return CAND_FONT_DEFAULT
        val stepped = kotlin.math.round(raw * 2f) / 2f
        return if (stepped in CAND_FONT_MIN..CAND_FONT_MAX) stepped else CAND_FONT_DEFAULT
    }

    /** 旧版紧凑高度（<1.1）统一迁移到大键盘默认 1.18；其余限制在 1.18~1.4。 */
    fun normalizeHeightScale(raw: Float): Float =
        if (raw < 1.1f) HEIGHT_DEFAULT else raw.coerceIn(HEIGHT_MIN, HEIGHT_MAX)
}