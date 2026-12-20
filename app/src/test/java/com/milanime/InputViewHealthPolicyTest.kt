package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputViewHealthPolicyTest {
    @Test fun normalSizeWithShownFalseDoesNotFallback() {
        // 13:32:08 真机误判根因：1256x1132 shown=false 被当成异常切 SafeInputView
        assertFalse(InputViewHealthPolicy.shouldFallback(1256, 1132, shown = false, screenHeightPx = 2760, windowVisible = true))
        assertFalse(InputViewHealthPolicy.shouldFallback(1256, 1132, shown = false, screenHeightPx = 2760, windowVisible = false))
        assertFalse(InputViewHealthPolicy.shouldFallback(1256, 1132, shown = true, screenHeightPx = 2760, windowVisible = true))
    }
    @Test fun zeroSizeOrTooTallFallsBack() {
        assertTrue("w=0 兜底", InputViewHealthPolicy.shouldFallback(0, 1132, shown = true, screenHeightPx = 2760, windowVisible = true))
        assertTrue("h=0 兜底", InputViewHealthPolicy.shouldFallback(1256, 0, shown = true, screenHeightPx = 2760, windowVisible = true))
        assertTrue("tooTall 兜底", InputViewHealthPolicy.shouldFallback(1256, 2200, shown = true, screenHeightPx = 2760, windowVisible = true))
    }
    @Test fun recordFailureOnlyWhenSizedAndVisible() {
        assertFalse(InputViewHealthPolicy.canRecordFailure(0, 1132, shown = true, windowVisible = true))
        assertFalse(InputViewHealthPolicy.canRecordFailure(1256, 1132, shown = false, windowVisible = true))
        assertFalse(InputViewHealthPolicy.canRecordFailure(1256, 1132, shown = true, windowVisible = false))
        assertTrue(InputViewHealthPolicy.canRecordFailure(1256, 1132, shown = true, windowVisible = true))
    }
}
