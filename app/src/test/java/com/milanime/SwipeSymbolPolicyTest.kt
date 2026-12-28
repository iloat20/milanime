package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeSymbolPolicyTest {
    @Test fun letterKeysWithLongSubAreCandidates() {
        assertTrue(SwipeSymbolPolicy.isCandidate(true, "1"))
        assertTrue(SwipeSymbolPolicy.isCandidate(true, "@"))
        assertFalse(SwipeSymbolPolicy.isCandidate(false, "。"))
        assertFalse(SwipeSymbolPolicy.isCandidate(true, null))
        assertFalse(SwipeSymbolPolicy.isCandidate(true, ""))
    }

    @Test fun mustSwipeUpStrictlyBeyondThreshold() {
        assertFalse(SwipeSymbolPolicy.swiped(50f, 50f))
        assertFalse(SwipeSymbolPolicy.swiped(50f, 36f)) // 正好 14dp 不算
        assertTrue(SwipeSymbolPolicy.swiped(50f, 35.9f))
        assertFalse(SwipeSymbolPolicy.swiped(50f, 70f))
    }

    @Test fun composingAndDisabledSettingSuppressSwipe() {
        assertTrue(SwipeSymbolPolicy.shouldArm(true, false, true, "!", 50f, 30f))
        assertFalse(SwipeSymbolPolicy.shouldArm(false, false, true, "!", 50f, 30f))
        assertFalse(SwipeSymbolPolicy.shouldArm(true, true, true, "!", 50f, 30f))
        assertFalse(SwipeSymbolPolicy.shouldArm(true, false, false, "!", 50f, 30f))
        assertFalse(SwipeSymbolPolicy.shouldArm(true, false, true, null, 50f, 30f))
        assertFalse(SwipeSymbolPolicy.shouldArm(true, false, true, "!", 50f, 40f))
    }

    @Test fun outputUsesHintOnlyWhenArmed() {
        assertEquals("!", SwipeSymbolPolicy.output("a", "!", true))
        assertEquals("a", SwipeSymbolPolicy.output("a", "!", false))
        assertEquals("a", SwipeSymbolPolicy.output("a", null, true))
    }
}