package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Test

/** v0.9.261：文本上下文裁剪/退格/末尾汉语词提取的纯 JVM 边界测试。 */
class TextContextOpsTest {
    @Test fun trimToLastLimitKeeps64AndDoesNotSplitSurrogate() {
        val sb = StringBuilder("0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ")
        sb.append("\uD83D\uDE00") // emoji，位置 62..63
        TextContextOps.trimToLastLimit(sb)
        assertEquals(64, sb.length)
        // 若从低位代理处裁剪会多切一位，导致长度 63
        val plain = StringBuilder("a".repeat(70))
        TextContextOps.trimToLastLimit(plain)
        assertEquals(64, plain.length)
        assertEquals("a".repeat(64), plain.toString())
    }

    @Test fun deleteLastCodePointHandlesBmpAndSurrogatePair() {
        val sb = StringBuilder("中文\uD83D\uDE00")
        assertEquals(2, TextContextOps.deleteLastCodePoint(sb))
        assertEquals("中文", sb.toString())
        assertEquals(1, TextContextOps.deleteLastCodePoint(sb))
        assertEquals("中", sb.toString())
        assertEquals(1, TextContextOps.deleteLastCodePoint(sb))
        assertEquals("", sb.toString())
        assertEquals(0, TextContextOps.deleteLastCodePoint(sb))
    }

    @Test fun trailingHanTokenStopsAtPunctuationAndCapsAtSix() {
        assertEquals("你好", TextContextOps.trailingHanToken(StringBuilder("hello,你好")))
        assertEquals("", TextContextOps.trailingHanToken(StringBuilder("hello,")))
        assertEquals("二三四五六七", TextContextOps.trailingHanToken(StringBuilder("一二三四五六七")))
        assertEquals("", TextContextOps.trailingHanToken(StringBuilder("")))
    }

    @Test fun trimTailDoesNotLeaveLoneHighSurrogate() {
        val sb = StringBuilder("abc\uD83D\uDE00")
        // 请求裁 1 个 char：低位代理被裁掉，但会留下孤立高位，因此多裁 1 个
        assertEquals(2, TextContextOps.trimTail(sb, 1))
        assertEquals("abc", sb.toString())
        assertEquals(0, TextContextOps.trimTail(sb, 0))
        assertEquals(3, TextContextOps.trimTail(sb, 99))
        assertEquals("", sb.toString())
    }
}
