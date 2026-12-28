package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoubleSpacePolicyTest {
    @Test fun replaceableContextRequiresSingleHalfWidthSpaceAfterText() {
        assertTrue(DoubleSpacePolicy.isReplaceableSpaceContext("好 "))
        assertTrue(DoubleSpacePolicy.isReplaceableSpaceContext("a "))
        assertTrue(DoubleSpacePolicy.isReplaceableSpaceContext("。 "))
        assertFalse("单个空格没有前文", DoubleSpacePolicy.isReplaceableSpaceContext(" "))
        assertFalse("行首空格", DoubleSpacePolicy.isReplaceableSpaceContext("  "))
        assertFalse("制表符前应为空白", DoubleSpacePolicy.isReplaceableSpaceContext("\t "))
        assertFalse("换行", DoubleSpacePolicy.isReplaceableSpaceContext("\n "))
        assertFalse("不是空格结尾", DoubleSpacePolicy.isReplaceableSpaceContext("好"))
        assertFalse(DoubleSpacePolicy.isReplaceableSpaceContext(null))
        assertFalse(DoubleSpacePolicy.isReplaceableSpaceContext(""))
    }

    @Test fun timeoutIsFiveHundredMillisecondsAndDirectional() {
        assertEquals("。", DoubleSpacePolicy.replacement(true, 1000L, 500L, true, english = false))
        assertEquals(". ", DoubleSpacePolicy.replacement(true, 1000L, 500L, true, english = true))
        assertEquals("。", DoubleSpacePolicy.replacement(true, 1000L, 1000L, true, english = false))
        assertNull("超过 500ms", DoubleSpacePolicy.replacement(true, 1001L, 500L, true, english = false))
        assertNull("时间倒退", DoubleSpacePolicy.replacement(true, 499L, 500L, true, english = false))
        assertNull("未 arm", DoubleSpacePolicy.replacement(true, 1000L, 0L, true, english = false))
    }

    @Test fun guardsRequireEnabledAndReplaceableContext() {
        assertNull(DoubleSpacePolicy.replacement(false, 1000L, 500L, true, english = false))
        assertNull(DoubleSpacePolicy.replacement(true, 1000L, 500L, false, english = false))
        assertTrue(DoubleSpacePolicy.canArm(" "))
        assertFalse(DoubleSpacePolicy.canArm(""))
        assertFalse(DoubleSpacePolicy.canArm("　"))
        assertFalse(DoubleSpacePolicy.canArm(". "))
    }
}