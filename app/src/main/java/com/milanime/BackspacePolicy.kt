package com.milanime

/**
 * 退格连删加速 + 上滑快删的纯策略（v0.9.232，学习水杉 0.11.0 的节奏）。
 *
 * 连删：按住 420ms 后开始，前 8 次间隔 70ms，接着 12 次 45ms，之后每 30ms。
 * 上滑：按住退格向上滑出 8dp 进入「快速删除待命」，松手清空光标前文本；滑回 3dp 内取消。
 * 只按位移判定，不保存输入内容。
 */
object BackspacePolicy {
    const val HOLD_DELAY_MS = 420L
    const val FAST_STAGE_1_COUNT = 8
    const val FAST_STAGE_2_COUNT = 12
    const val FAST_STAGE_1_MS = 70L
    const val FAST_STAGE_2_MS = 45L
    const val FAST_STAGE_3_MS = 30L

    /** 第 step 次（0 起）连删之后到下一次删除的等待毫秒。 */
    fun repeatDelayMs(step: Int): Long = when {
        step < FAST_STAGE_1_COUNT -> FAST_STAGE_1_MS
        step < FAST_STAGE_1_COUNT + FAST_STAGE_2_COUNT -> FAST_STAGE_2_MS
        else -> FAST_STAGE_3_MS
    }

    /** 上滑快删待命阈值：向上滑出至少 8dp 进入待命。 */
    fun shouldArmQuickDelete(dyDp: Float): Boolean = dyDp <= -8f

    /** 已进入待命后滑回（高于 -3dp）取消，避免误删整段。 */
    fun shouldCancelQuickDelete(dyDp: Float): Boolean = dyDp > -3f
}
