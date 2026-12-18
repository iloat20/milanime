package com.example.miniime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionEchoTrackerTest {
    @Test
    fun matchingCommitEchoIsIgnoredOnce() {
        val t = SelectionEchoTracker()
        t.expectCursorAfterCommit(previousCursor = 3, preeditLength = 2, committedLength = 2)
        assertTrue(t.isEcho(3, 3, -1, -1))
        // 同一次回报不会无限吞掉后续真实移动
        assertFalse(t.isEcho(0, 0, -1, -1))
    }

    @Test
    fun duplicateSelectionReportIsTreatedAsEcho() {
        val t = SelectionEchoTracker()
        assertFalse(t.isEcho(5, 5, -1, -1))
        assertTrue(t.isEcho(5, 5, -1, -1))
        assertFalse(t.isEcho(1, 1, -1, -1))
    }

    @Test
    fun mismatchedLateEchoBecomesUserMove() {
        val t = SelectionEchoTracker()
        t.expectComposing(4, 7)
        assertFalse(t.isEcho(1, 1, -1, -1))
        assertTrue(t.isCursorOutsideRange(1, 4, 7))
    }

    @Test
    fun composingRangeMatchDetectsEchoEvenIfCursorLags() {
        val t = SelectionEchoTracker()
        t.expectComposing(4, 7)
        assertTrue(t.isEcho(6, 6, 4, 7))
        assertFalse(t.isCursorOutsideRange(6, 4, 7))
    }

    @Test
    fun invalidCandidatesRangeNeverCountsAsUserMove() {
        val t = SelectionEchoTracker()
        assertFalse(t.isCursorOutsideRange(0, -1, -1))
        assertFalse(t.isCursorOutsideRange(0, 5, 3))
    }
}
