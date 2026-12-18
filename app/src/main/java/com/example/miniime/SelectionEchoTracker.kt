package com.example.miniime

/**
 * 选区回声跟踪器：输入法自己提交文本后会预期一次光标/组字范围回报（echo）。
 * 迟到的回声若与预期一致就忽略，避免把新开始的组字误判成用户移动光标而取消；
 * 只有真正不匹配用户预期、且光标明确离开组字范围的回报才被认定为用户移动。
 *
 * 纯 Kotlin、无 Android 依赖，便于 JVM 单测。
 */
internal class SelectionEchoTracker {
    private var expectedSelStart: Int = UNSET
    private var expectedSelEnd: Int = UNSET
    private var expectedCandStart: Int = UNSET
    private var expectedCandEnd: Int = UNSET
    private var lastApplied: Snapshot? = null

    private data class Snapshot(
        val selStart: Int,
        val selEnd: Int,
        val candStart: Int,
        val candEnd: Int
    )

    /** 提交文本后预期的新光标位置（组字态下先扣除旧 preedit 长度）。 */
    fun expectCursorAfterCommit(previousCursor: Int, preeditLength: Int, committedLength: Int) {
        if (previousCursor < 0) return
        val start = (previousCursor - preeditLength.coerceAtLeast(0)).coerceAtLeast(0)
        expectSelection(start + committedLength.coerceAtLeast(0), start + committedLength.coerceAtLeast(0))
    }

    /** 预期组字范围与光标落在组字末尾。 */
    fun expectComposing(start: Int, end: Int) {
        expectSelection(end, end, start, end)
    }

    fun expectSelection(selStart: Int, selEnd: Int = selStart, candStart: Int = UNSET, candEnd: Int = UNSET) {
        expectedSelStart = selStart
        expectedSelEnd = selEnd
        expectedCandStart = candStart
        expectedCandEnd = candEnd
    }

    /**
     * 处理一次 onUpdateSelection 回报。
     * @return true 表示这是输入法自己编辑产生的回声（或同一选区重复回报），调用方应忽略；
     *         false 表示可能是用户真实移动光标，调用方按正常选区变化处理。
     */
    fun isEcho(selStart: Int, selEnd: Int, candStart: Int, candEnd: Int): Boolean {
        val current = Snapshot(selStart, selEnd, candStart, candEnd)
        val hasExpectation = expectedSelStart != UNSET || expectedCandStart != UNSET
        if (hasExpectation) {
            val selMatch = expectedSelStart != UNSET &&
                selStart == expectedSelStart && selEnd == expectedSelEnd
            val candMatch = expectedCandStart != UNSET &&
                candStart == expectedCandStart && candEnd == expectedCandEnd
            clearExpectation()
            if (selMatch || candMatch) {
                lastApplied = current
                return true
            }
        }
        if (lastApplied == current) return true
        lastApplied = current
        return false
    }

    /** 光标是否明确移出组字范围（只有系统给出了有效 candidates 范围且当前光标在范围外才成立）。 */
    fun isCursorOutsideRange(selStart: Int, candStart: Int, candEnd: Int): Boolean {
        if (candStart < 0 || candEnd < candStart) return false
        return selStart < candStart || selStart > candEnd
    }

    fun reset() {
        clearExpectation()
        lastApplied = null
    }

    private fun clearExpectation() {
        expectedSelStart = UNSET
        expectedSelEnd = UNSET
        expectedCandStart = UNSET
        expectedCandEnd = UNSET
    }

    companion object {
        internal const val UNSET = Int.MIN_VALUE
    }
}
