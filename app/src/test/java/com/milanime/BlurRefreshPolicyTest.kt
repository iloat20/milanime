package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlurRefreshPolicyTest {
    @Test fun typingBurstTemporarilySuspendsLiveBlurRefresh() {
        assertTrue(BlurRefreshPolicy.shouldSuspendLiveBlur(true, radiusPx = 154, windowShown = true))
        assertEquals(0, BlurRefreshPolicy.effectiveBlurRadius(154, suspended = true))
    }

    @Test fun idleOrUnavailableKeepsLiveBlur() {
        assertFalse(BlurRefreshPolicy.shouldSuspendLiveBlur(false, 154, true))
        assertFalse(BlurRefreshPolicy.shouldSuspendLiveBlur(true, 0, true))
        assertFalse(BlurRefreshPolicy.shouldSuspendLiveBlur(true, 154, false))
        assertEquals(154, BlurRefreshPolicy.effectiveBlurRadius(154, suspended = false))
        assertEquals(0, BlurRefreshPolicy.effectiveBlurRadius(-1, suspended = false))
    }

    @Test fun suspendWindowCoversFastTypingCadence() {
        assertTrue("保持窗口需大于 100ms 常见连打间隔", BlurRefreshPolicy.TYPING_SUSPEND_MS >= 150L)
        assertTrue("停手后需及时恢复实时模糊", BlurRefreshPolicy.TYPING_SUSPEND_MS <= 400L)
    }
}