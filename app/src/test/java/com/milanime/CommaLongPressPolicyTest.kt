package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommaLongPressPolicyTest {
    @Test fun recognizesOnlyAsciiCommaKey() {
        assertTrue(CommaLongPressPolicy.isCommaKey(","))
        assertFalse(CommaLongPressPolicy.isCommaKey("，"))
        assertFalse(CommaLongPressPolicy.isCommaKey("."))
        assertFalse(CommaLongPressPolicy.isCommaKey(null))
    }

    @Test fun defaultIsPeriodAndRightSwipeStepsThroughOptions() {
        assertEquals("。", CommaLongPressPolicy.optionAt(0))
        assertEquals(listOf("。", "！", "？", "、", "；", "："), CommaLongPressPolicy.OPTIONS)
        assertEquals(0, CommaLongPressPolicy.indexForDx(-20f))
        assertEquals(0, CommaLongPressPolicy.indexForDx(0f))
        assertEquals(0, CommaLongPressPolicy.indexForDx(17.9f))
        assertEquals(1, CommaLongPressPolicy.indexForDx(18f))
        assertEquals(2, CommaLongPressPolicy.indexForDx(50f))
        assertEquals(5, CommaLongPressPolicy.indexForDx(999f))
    }

    @Test fun densityConvertsPixelsToDpThreshold() {
        assertEquals(1, CommaLongPressPolicy.indexForDxPx(18f * 3f, 3f))
        assertEquals(2, CommaLongPressPolicy.indexForDxPx(36f * 2f, 2f))
        assertEquals(0, CommaLongPressPolicy.indexForDxPx(100f, 0f))
        assertEquals("！", CommaLongPressPolicy.selectedForDxPx(54f, 3f))
        assertEquals("：", CommaLongPressPolicy.selectedForDxPx(270f, 3f))
    }
}