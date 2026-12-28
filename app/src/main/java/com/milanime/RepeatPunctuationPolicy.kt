package com.milanime

/**
 * v0.9.231：学习水杉输入法 0.11.0 的「重复标点转中文」（2 秒反悔手势）。
 *
 * 智能标点在数字/英文后输出半角 `,`/`.`/`:` 后，若 2 秒内再次按同一个键，
 * 且编辑器光标前仍是刚上屏的那个半角字符、没有组字/候选、输入会话未切换，
 * 就把这个半角标点替换为对应中文 `，`/`。`/`：`。
 *
 * 纯 Kotlin 策略；真正删除/写回由 ImeService 读取光标前真实字符后执行。
 */
object RepeatPunctuationPolicy {
    const val WINDOW_MS = 2000L

    data class Snapshot(
        val ascii: Char,
        val armedSession: Long,
        val armedAtMs: Long,
    )

    fun chineseFor(ascii: Char): Char? = when (ascii) {
        ',' -> '，'
        '.' -> '。'
        ':' -> '：'
        else -> null
    }

    /** 仅在智能标点实际提交了单个 ASCII `,`/`.`/`:` 时 arm。 */
    fun arm(key: Char, committedText: String, session: Long, nowMs: Long): Snapshot? {
        if (chineseFor(key) == null) return null
        if (committedText != key.toString()) return null
        if (session <= 0L || nowMs <= 0L) return null
        return Snapshot(key, session, nowMs)
    }

    fun replacement(
        snapshot: Snapshot?,
        key: Char,
        session: Long,
        nowMs: Long,
        enabled: Boolean,
        chineseMode: Boolean,
        composing: Boolean,
        candidatesVisible: Boolean,
        beforeCursor: String?,
    ): Char? {
        if (snapshot == null || !enabled || !chineseMode || composing || candidatesVisible) return null
        if (snapshot.ascii != key || snapshot.armedSession != session || session <= 0L) return null
        if (nowMs < snapshot.armedAtMs || nowMs - snapshot.armedAtMs > WINDOW_MS) return null
        if (beforeCursor != snapshot.ascii.toString()) return null
        return chineseFor(snapshot.ascii)
    }
}