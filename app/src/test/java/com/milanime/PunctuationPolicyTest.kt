package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PunctuationPolicyTest {
    @Test fun precedingCodePointReadsLastScalarAndRejectsEmptyOrLoneSurrogate() {
        assertEquals('3'.code, PunctuationPolicy.precedingCodePoint("3"))
        assertEquals('v'.code, PunctuationPolicy.precedingCodePoint("v"))
        assertEquals('中'.code, PunctuationPolicy.precedingCodePoint("中"))
        assertEquals(0x1F600, PunctuationPolicy.precedingCodePoint("a😀"))
        assertEquals(0, PunctuationPolicy.precedingCodePoint(null))
        assertEquals(0, PunctuationPolicy.precedingCodePoint(""))
        assertEquals(0, PunctuationPolicy.precedingCodePoint("\uD83D"))
    }

    @Test fun smartKeysAfterAsciiDigitOrLetterStayAscii() {
        for (key in listOf(",", ".", ":")) {
            for (prev in listOf("0", "9", "a", "z", "A", "Z")) {
                assertTrue("$prev$key 应保持半角", PunctuationPolicy.shouldUseAscii(
                    chineseMode = true, smartPunctuation = true, composing = false,
                    key = key, beforeCursor = prev,
                ))
            }
        }
    }

    @Test fun chineseContextAndOtherMarksStayChinese() {
        assertFalse(PunctuationPolicy.shouldUseAscii(true, true, false, ".", "中"))
        assertFalse(PunctuationPolicy.shouldUseAscii(true, true, false, ".", null))
        assertFalse(PunctuationPolicy.shouldUseAscii(true, true, false, ".", ""))
        for (key in listOf("!", "?", ";", "，", "。", "（", "..")) {
            assertFalse("$key 不应走智能半角", PunctuationPolicy.shouldUseAscii(true, true, false, key, "3"))
        }
    }

    @Test fun guardsDisableSmartPunctuation() {
        assertFalse("中文模式关闭", PunctuationPolicy.shouldUseAscii(false, true, false, ".", "3"))
        assertFalse("智能标点关闭", PunctuationPolicy.shouldUseAscii(true, false, false, ".", "3"))
        assertFalse("组字中不切换", PunctuationPolicy.shouldUseAscii(true, true, true, ".", "3"))
    }

    @Test fun onlyCommaPeriodColonAreSmartKeys() {
        assertTrue(PunctuationPolicy.isSmartKey(","))
        assertTrue(PunctuationPolicy.isSmartKey("."))
        assertTrue(PunctuationPolicy.isSmartKey(":"))
        assertFalse(PunctuationPolicy.isSmartKey(";"))
        assertFalse(PunctuationPolicy.isSmartKey(".."))
        assertFalse(PunctuationPolicy.isSmartKey(""))
    }
}