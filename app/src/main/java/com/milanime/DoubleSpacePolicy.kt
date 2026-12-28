package com.milanime

/**
 * v0.9.231：空闲时双击空格补句号（学习水杉 0.11.0 的 double_space_period）。
 *
 * 只有第一次确实提交了单个半角空格、第二次在 500 ms 内到达，且光标前是「非空白字符 + 半角空格」时，
 * 才删掉前一个空格并写回句号：中文模式 `。`，英文模式 `. `（带一个空格）。
 * 组字、候选上屏、空格转换、行首/连续缩进空格都不会 arm 或触发。
 *
 * 纯 Kotlin 策略，便于 JVM 单测；是否删除/上屏由 ImeService 核对编辑器真实前文后执行。
 */
object DoubleSpacePolicy {
    const val TIMEOUT_MS = 500L

    fun canArm(committedText: String): Boolean = committedText == " "

    /** 光标前 2 个 UTF-16 单元必须以半角空格结尾，且空格前一个字符不是空白或控制字符。 */
    fun isReplaceableSpaceContext(beforeCursor: CharSequence?): Boolean {
        if (beforeCursor == null || beforeCursor.length < 2) return false
        val last = beforeCursor.length - 1
        if (beforeCursor[last] != ' ') return false
        val previous = beforeCursor[last - 1]
        return !Character.isWhitespace(previous) && !Character.isISOControl(previous)
    }

    fun replacement(
        enabled: Boolean,
        nowMs: Long,
        armedAtMs: Long,
        replaceableContext: Boolean,
        english: Boolean,
    ): String? {
        if (!enabled || armedAtMs <= 0L || nowMs < armedAtMs) return null
        if (nowMs - armedAtMs > TIMEOUT_MS || !replaceableContext) return null
        return if (english) ". " else "。"
    }
}