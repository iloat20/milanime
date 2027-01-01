package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Test

/** v0.9.280 P0 回归：空闲候选栏宽度数组为空时，槽位计算绝不能越界崩溃。 */
class CandidateSpacingEmptyGuardTest {
    @Test fun emptyWidthsReturnOneSlotInsteadOfThrowing() {
        assertEquals(1, CandidateSpacing.slotCountForWidths(floatArrayOf(), 1080f, 31.5f, 8))
        assertEquals(1, CandidateSpacing.slotCountForWidthsRange(floatArrayOf(), 0, 1080f, 31.5f, 8))
    }

    @Test fun zeroOrNegativeCountOrLimitReturnOneSlot() {
        assertEquals(1, CandidateSpacing.slotCountForWidthsRange(floatArrayOf(100f), 0, 1080f, 31.5f, 8))
        assertEquals(1, CandidateSpacing.slotCountForWidthsRange(floatArrayOf(100f), -3, 1080f, 31.5f, 8))
        assertEquals(1, CandidateSpacing.slotCountForWidthsRange(floatArrayOf(100f), 1, 1080f, 31.5f, 0))
    }

    @Test fun normalWidthsStillReturnExpectedSlots() {
        assertEquals(8, CandidateSpacing.slotCountForWidths(FloatArray(8) { 30f }, 1080f, 31.5f, 8))
        assertEquals(1, CandidateSpacing.slotCountForWidths(FloatArray(3) { 300f }, 600f, 31.5f, 8))
    }
}
