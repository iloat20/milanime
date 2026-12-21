package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StaticBackdropPolicyTest {
    @Test fun typingBurstFreezesLiveBlurToZeroRadius() {
        assertTrue(StaticBackdropPolicy.shouldFreeze(true, radiusPx = 154, windowShown = true))
        assertEquals(0, StaticBackdropPolicy.effectiveBlurRadius(154, frozen = true))
    }

    @Test fun idleOrUnavailableKeepsLiveBlur() {
        assertFalse(StaticBackdropPolicy.shouldFreeze(false, 154, true))
        assertFalse(StaticBackdropPolicy.shouldFreeze(true, 0, true))
        assertFalse(StaticBackdropPolicy.shouldFreeze(true, 154, false))
        assertEquals(154, StaticBackdropPolicy.effectiveBlurRadius(154, frozen = false))
        assertEquals(0, StaticBackdropPolicy.effectiveBlurRadius(-1, frozen = false))
    }

    @Test fun freezeTimeoutCoversFastTypingCadence() {
        assertTrue("保持窗口需大于 100ms 常见连打间隔", StaticBackdropPolicy.TYPING_FREEZE_MS >= 150L)
        assertTrue("停手后需及时恢复实时模糊", StaticBackdropPolicy.TYPING_FREEZE_MS <= 400L)
    }
}