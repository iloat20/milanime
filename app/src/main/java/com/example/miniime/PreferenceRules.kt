package com.example.miniime

/**
 * 纯 Kotlin 偏好归一化规则（不依赖 Android，可被 JVM 自测脚本直接验证）。
 */
object PreferenceRules {
    const val CAND_MIN = 4
    const val CAND_MAX = 8
    const val CAND_DEFAULT = 8
    const val HEIGHT_DEFAULT = 1.18f
    const val HEIGHT_MIN = 1.18f
    const val HEIGHT_MAX = 1.4f

    /** 候选固定显示个数：4~8 原样保留（设置页档位 4/6/8），损坏/越界值回退默认 8。 */
    fun normalizeCandMax(raw: Int): Int =
        if (raw in CAND_MIN..CAND_MAX) raw else CAND_DEFAULT

    /** 旧版紧凑高度（<1.1）统一迁移到大键盘默认 1.18；其余限制在 1.18~1.4。 */
    fun normalizeHeightScale(raw: Float): Float =
        if (raw < 1.1f) HEIGHT_DEFAULT else raw.coerceIn(HEIGHT_MIN, HEIGHT_MAX)
}