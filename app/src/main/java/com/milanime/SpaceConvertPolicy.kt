package com.milanime

/**
 * v0.9.230：学习水杉输入法 0.11.0 的「中文标点后按空格转换」规则。
 * v0.9.231：补齐顿号 `、` 与直角/方头引号映射；`、` 转 ASCII 逗号但不补空格。
 *
 * 只在其实际行为仍与刚上屏的中文标点一致时改写：
 * - 中文模式下，刚由标点键上屏单个中文标点，随后紧接按空格；
 * - 组字中、切换输入框、光标移走、或中间又输入/上屏了其他内容时不触发；
 * - `，。！？；：` 转成对应 ASCII 标点并补一个空格（英文句读后本就该有空格）；
 * - 括号、引号、书名号、顿号只转 ASCII，不补空格（避免 `( `、`" `、`, ` 这类错误空格）。
 *
 * 纯 Kotlin 策略，便于 JVM 单测；是否真正删除/上屏由 ImeService 读取光标前真实文本后决定。
 */
object SpaceConvertPolicy {
    /** 中文标点 → 对应 ASCII 标点；没有对应键的返回 null。 */
    fun asciiFor(chinese: Char): Char? = when (chinese) {
        '。' -> '.'
        '，' -> ','
        '、' -> ','
        '！' -> '!'
        '？' -> '?'
        '；' -> ';'
        '：' -> ':'
        '“', '”' -> '"'
        '‘', '’' -> '\''
        '「', '」' -> '\''
        '『', '』' -> '"'
        '（' -> '('
        '）' -> ')'
        '《' -> '<'
        '》' -> '>'
        '〈' -> '<'
        '〉' -> '>'
        '【', '〖' -> '['
        '】', '〗' -> ']'
        else -> null
    }

    /** 分句、句末标点在英文里后面本来要接空格，转换时一并补上；顿号只转逗号、不补空格。 */
    fun trailsSpace(mark: Char, ascii: Char): Boolean =
        ascii in ",.!?;:" && mark != '、'

    /** 空格转换最终写回编辑器的文本（不含另一次普通空格插入）。 */
    fun replacementText(mark: Char, ascii: Char): String =
        if (trailsSpace(mark, ascii)) "$ascii " else ascii.toString()

    /**
     * 判断这次空格是否应触发转换，返回要写回的文本；不触发返回 null。
     *
     * @param mark 已 arm 的中文标点
     * @param ascii 已 arm 的 ASCII 目标
     * @param armedSession 标点上屏时的输入会话 token
     * @param currentSession 当前输入会话 token
     * @param beforeCursor 编辑器光标前真实文本（1 个字符；读不到时传 null）
     */
    fun replacement(
        mark: Char,
        ascii: Char,
        armedSession: Long,
        currentSession: Long,
        enabled: Boolean,
        chineseMode: Boolean,
        composing: Boolean,
        beforeCursor: String?,
    ): String? {
        if (!enabled || !chineseMode || composing) return null
        if (armedSession != currentSession) return null
        if (mark == '\u0000' || ascii == '\u0000') return null
        if (beforeCursor != mark.toString()) return null
        return replacementText(mark, ascii)
    }
}