package com.milanime

/**
 * v0.9.231：学习水杉输入法 0.11.0 的「智能标点上下文」。
 *
 * 仅在中文标点模式、智能标点开启、没有组字时：
 * ASCII 数字或字母后面输入 `,`、`.`、`:` 保持半角 ASCII（如 `3.14`、`12:30`、`v1.2`），
 * 其余标点（包括 `!`、`?`、`;`）仍走中文全角映射。
 *
 * 纯 Kotlin 策略，不依赖 Android；编辑器前文读取失败时传 null，策略自动回退中文标点。
 */
object PunctuationPolicy {
    private val SMART_KEYS = setOf(',', '.', ':')

    fun isSmartKey(key: String): Boolean = key.length == 1 && key[0] in SMART_KEYS

    /** 读取光标前最后一个码点；null/空串/孤立代理项返回 0，调用方按「上下文不可用」回退。 */
    fun precedingCodePoint(beforeCursor: CharSequence?): Int {
        if (beforeCursor == null || beforeCursor.isEmpty()) return 0
        val codePoint = Character.codePointBefore(beforeCursor, beforeCursor.length)
        if (codePoint in 0xD800..0xDFFF) return 0
        return codePoint
    }

    /** 光标前字符是否为 ASCII 数字或 ASCII 字母（与上游 direct_digit / direct_letter 一致）。 */
    fun isAsciiAlphanumeric(codePoint: Int): Boolean =
        codePoint in '0'.code..'9'.code ||
            codePoint in 'A'.code..'Z'.code ||
            codePoint in 'a'.code..'z'.code

    fun shouldUseAscii(
        chineseMode: Boolean,
        smartPunctuation: Boolean,
        composing: Boolean,
        key: String,
        precedingCodePoint: Int,
    ): Boolean {
        if (!chineseMode || !smartPunctuation || composing) return false
        if (!isSmartKey(key)) return false
        return isAsciiAlphanumeric(precedingCodePoint)
    }

    /** 便捷入口：直接传入编辑器读到的最多 2 个 UTF-16 单元。 */
    fun shouldUseAscii(
        chineseMode: Boolean,
        smartPunctuation: Boolean,
        composing: Boolean,
        key: String,
        beforeCursor: CharSequence?,
    ): Boolean = shouldUseAscii(
        chineseMode = chineseMode,
        smartPunctuation = smartPunctuation,
        composing = composing,
        key = key,
        precedingCodePoint = precedingCodePoint(beforeCursor),
    )
}