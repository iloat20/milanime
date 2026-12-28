package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpaceConvertPolicyTest {
    @Test fun clauseAndSentenceMarksMapAndTrailSpace() {
        val expected = mapOf(
            '。' to '.',
            '，' to ',',
            '！' to '!',
            '？' to '?',
            '；' to ';',
            '：' to ':',
        )
        for ((mark, ascii) in expected) {
            assertEquals(ascii, SpaceConvertPolicy.asciiFor(mark))
            assertTrue("$ascii 应补空格", SpaceConvertPolicy.trailsSpace(mark, ascii))
            assertEquals("$ascii ", SpaceConvertPolicy.replacementText(mark, ascii))
        }
    }

    @Test fun bracketsQuotesAndEnumerationCommaMapWithoutTrailingSpace() {
        val expected = mapOf(
            '“' to '"', '”' to '"', '‘' to '\'', '’' to '\'',
            '「' to '\'', '」' to '\'', '『' to '"', '』' to '"',
            '（' to '(', '）' to ')', '《' to '<', '》' to '>',
            '〈' to '<', '〉' to '>',
            '【' to '[', '】' to ']', '〖' to '[', '〗' to ']',
            '、' to ',',
        )
        for ((mark, ascii) in expected) {
            assertEquals(ascii, SpaceConvertPolicy.asciiFor(mark))
            assertFalse("$mark→$ascii 不补空格", SpaceConvertPolicy.trailsSpace(mark, ascii))
            assertEquals(ascii.toString(), SpaceConvertPolicy.replacementText(mark, ascii))
        }
        assertEquals(", ", SpaceConvertPolicy.replacementText('，', ','))
        assertEquals(",", SpaceConvertPolicy.replacementText('、', ','))
    }

    @Test fun unmappedMarksAndNonMarksDoNotConvert() {
        for (ch in listOf('～', '…', '—', '。'.code.plus(1).toChar(), 'a', ' ', ',')) {
            assertNull("$ch 不应转换", SpaceConvertPolicy.asciiFor(ch))
        }
    }

    @Test fun replacementRequiresEnabledChineseIdleSessionAndExactMarkBeforeCursor() {
        val base = { mark: Char, ascii: Char ->
            SpaceConvertPolicy.replacement(
                mark = mark, ascii = ascii,
                armedSession = 7L, currentSession = 7L,
                enabled = true, chineseMode = true, composing = false,
                beforeCursor = mark.toString(),
            )
        }
        assertEquals(", ", base('，', ','))
        assertEquals(",", base('、', ','))
        assertEquals(". ", base('。', '.'))
        assertEquals("\"", base('“', '"'))
        assertEquals("(", base('（', '('))
        assertEquals("]", base('】', ']'))
    }

    @Test fun replacementRejectsAllGuardFailures() {
        fun r(
            enabled: Boolean = true,
            chinese: Boolean = true,
            composing: Boolean = false,
            armed: Long = 7L,
            current: Long = 7L,
            before: String? = "，",
            mark: Char = '，',
            ascii: Char = ',',
        ) = SpaceConvertPolicy.replacement(mark, ascii, armed, current, enabled, chinese, composing, before)

        assertNull("开关关闭", r(enabled = false))
        assertNull("英文模式", r(chinese = false))
        assertNull("组字中", r(composing = true))
        assertNull("会话已切换", r(current = 8L))
        assertNull("光标前不是刚上屏标点", r(before = "。"))
        assertNull("光标前为空", r(before = null))
        assertNull("光标前为空串", r(before = ""))
        assertNull("多字符上下文不匹配", r(before = "，,"))
        assertNull("未 arm 的 mark", r(mark = '\u0000'))
        assertNull("未 arm 的 ascii", r(ascii = '\u0000'))
    }

    @Test fun replacementMatchesOnlySingleCharMarkBeforeCursor() {
        // 末尾再多一个字符（例如空格或新标点）都不能误判为刚上屏的标点
        assertNull(
            SpaceConvertPolicy.replacement(
                '。', '.', 1L, 1L, enabled = true, chineseMode = true,
                composing = false, beforeCursor = "。x",
            )
        )
        assertEquals(
            "; ",
            SpaceConvertPolicy.replacement(
                '；', ';', 1L, 1L, enabled = true, chineseMode = true,
                composing = false, beforeCursor = "；",
            )
        )
    }
}