package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RepeatPunctuationPolicyTest {
    private val snap = RepeatPunctuationPolicy.arm('.', ".", 7L, 1_000L)!!

    @Test fun armOnlyForSingleSmartMarkCommit() {
        assertEquals(RepeatPunctuationPolicy.Snapshot('.', 7L, 1_000L), snap)
        assertNull("非智能键", RepeatPunctuationPolicy.arm(';', ";", 7L, 1_000L))
        assertNull("提交内容不是该键", RepeatPunctuationPolicy.arm('.', ". ", 7L, 1_000L))
        assertNull("多字符提交", RepeatPunctuationPolicy.arm('.', "3.", 7L, 1_000L))
        assertNull("无效会话", RepeatPunctuationPolicy.arm('.', ".", 0L, 1_000L))
        assertNull("无效时间", RepeatPunctuationPolicy.arm('.', ".", 7L, 0L))
    }

    @Test fun secondSameKeyWithinWindowReplacesWithChinese() {
        fun r(
            snapshot: RepeatPunctuationPolicy.Snapshot? = snap,
            key: Char = '.',
            session: Long = 7L,
            now: Long = 2_500L,
            enabled: Boolean = true,
            chinese: Boolean = true,
            composing: Boolean = false,
            candidates: Boolean = false,
            before: String? = ".",
        ) = RepeatPunctuationPolicy.replacement(snapshot, key, session, now, enabled, chinese, composing, candidates, before)

        assertEquals('。', r())
        assertEquals('，', r(snapshot = RepeatPunctuationPolicy.arm(',', ",", 7L, 1_000L)!!, key = ',', before = ","))
        assertEquals('：', r(snapshot = RepeatPunctuationPolicy.arm(':', ":", 7L, 1_000L)!!, key = ':', before = ":"))
        assertEquals("恰好 2000ms 仍有效", '。', r(now = 3_000L))
        assertNull("超过 2000ms", r(now = 3_001L))
        assertNull("时间倒退", r(now = 999L))
    }

    @Test fun allGuardsReject() {
        fun r(
            snapshot: RepeatPunctuationPolicy.Snapshot? = snap,
            key: Char = '.',
            session: Long = 7L,
            enabled: Boolean = true,
            chinese: Boolean = true,
            composing: Boolean = false,
            candidates: Boolean = false,
            before: String? = ".",
        ) = RepeatPunctuationPolicy.replacement(snapshot, key, session, 2_000L, enabled, chinese, composing, candidates, before)

        assertNull("无快照", r(snapshot = null))
        assertNull("开关关闭", r(enabled = false))
        assertNull("英文模式", r(chinese = false))
        assertNull("组字中", r(composing = true))
        assertNull("候选可见", r(candidates = true))
        assertNull("不同按键", r(key = ','))
        assertNull("会话切换", r(session = 8L))
        assertNull("光标前不是刚输出的半角", r(before = "中"))
        assertNull("光标前为空", r(before = null))
        assertNull("已经是中文", r(before = "。"))
    }
}