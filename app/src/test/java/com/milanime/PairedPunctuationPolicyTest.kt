package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairedPunctuationPolicyTest {
    @Test fun knownChinesePairsOnly() {
        val expected = mapOf(
            "“" to "”", "‘" to "’", "（" to "）", "《" to "》", "〈" to "〉",
            "【" to "】", "「" to "」", "『" to "』", "〖" to "〗",
        )
        for ((opening, closing) in expected) {
            assertEquals(closing, PairedPunctuationPolicy.closingFor(opening))
            assertTrue(PairedPunctuationPolicy.isClosingSymbol(closing))
            assertEquals(PairedPunctuationPolicy.Completion(opening, closing), PairedPunctuationPolicy.completion(opening, true))
            assertNull("关闭开关不补", PairedPunctuationPolicy.completion(opening, false))
        }
        for (ascii in listOf("(", ")", "[", "]", "<", ">", "\"", "'")) {
            assertFalse("ASCII $ascii 不自动补全", PairedPunctuationPolicy.isClosingSymbol(ascii))
            assertNull(PairedPunctuationPolicy.completion(ascii, true))
        }
        assertNull(PairedPunctuationPolicy.completion("（）", true))
        assertNull(PairedPunctuationPolicy.completion("", true))
    }

    @Test fun stackStepsOverOnlyMatchingInnerClosingAndMatchingFollowingText() {
        val stack = PairedPunctuationPolicy.Stack()
        stack.push("）", 7L)
        assertFalse(stack.isEmpty())
        assertTrue(stack.stepOver("）", 7L, "）后续"))
        assertTrue(stack.isEmpty())
        assertFalse("已空不能再跨", stack.stepOver("）", 7L, "）"))
    }

    @Test fun stackHandlesNestingAndSameNamePairs() {
        val stack = PairedPunctuationPolicy.Stack()
        stack.push("）", 7L)
        stack.push("）", 7L)
        assertEquals(2, stack.size())
        assertTrue(stack.stepOver("）", 7L, "））"))
        assertEquals(1, stack.size())
        assertTrue(stack.stepOver("）", 7L, "）"))
        assertTrue(stack.isEmpty())
    }

    @Test fun stackClearsOnMismatchSessionChangeOrUnreadableFollowing() {
        fun fresh(): PairedPunctuationPolicy.Stack {
            val s = PairedPunctuationPolicy.Stack()
            s.push("）", 7L)
            return s
        }

        val wrongClosing = fresh()
        assertFalse(wrongClosing.stepOver("》", 7L, "）"))
        assertTrue("按错闭合符号清栈", wrongClosing.isEmpty())

        val wrongSession = fresh()
        assertFalse(wrongSession.stepOver("）", 8L, "）"))
        assertTrue("切换输入框清栈", wrongSession.isEmpty())

        val unreadable = fresh()
        assertFalse("读不出后文不跨过", unreadable.stepOver("）", 7L, null))
        assertTrue(unreadable.isEmpty())

        val moved = fresh()
        assertFalse("光标后文不是刚补的符号", moved.stepOver("）", 7L, "x"))
        assertTrue(moved.isEmpty())
    }

    @Test fun stackIsBoundedToSixteenAndIgnoresUnknownSession() {
        val stack = PairedPunctuationPolicy.Stack()
        stack.push("）", 0L)
        assertTrue("未知会话不记录", stack.isEmpty())
        for (i in 1..20) stack.push("）", i.toLong())
        assertEquals(PairedPunctuationPolicy.STACK_LIMIT, stack.size())
        // 最外层（session=1）已被淘汰，最内层是最后 push 的 20
        assertFalse("超过 16 层淘汰最外层", stack.stepOver("）", 1L, "）"))
        val fresh = PairedPunctuationPolicy.Stack()
        for (i in 1..18) fresh.push("）", 1L)
        assertEquals(PairedPunctuationPolicy.STACK_LIMIT, fresh.size())
    }
}