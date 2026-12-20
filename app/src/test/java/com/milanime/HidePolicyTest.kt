package com.milanime

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HidePolicyTest {
    private val realClock = HidePolicy.clockMs
    @After fun tearDown() { HidePolicy.clockMs = realClock; HidePolicy.resetForTest() }

    @Test fun suppressesOnlyInsideWindowThenAutoReleases() {
        HidePolicy.resetForTest()
        var now = 1000L
        HidePolicy.clockMs = { now }
        assertFalse(HidePolicy.shouldSuppressStartView())
        HidePolicy.onUserHide()
        now = 1100L
        assertTrue("隐藏后立即重拉应被抑制", HidePolicy.shouldSuppressStartView())
        now = 1000L + HidePolicy.SUPPRESS_WINDOW_MS + 1
        assertFalse("时间窗过期自动放行，绝不永久锁死", HidePolicy.shouldSuppressStartView())
        assertFalse(HidePolicy.shouldSuppressStartView())
    }
    @Test fun userInteractionImmediatelyReleasesSuppression() {
        HidePolicy.resetForTest()
        var now = 5000L
        HidePolicy.clockMs = { now }
        HidePolicy.onUserHide()
        assertTrue(HidePolicy.shouldSuppressStartView())
        HidePolicy.onUserInteraction()
        now = 5010L
        assertFalse("用户真实交互后允许正常弹出", HidePolicy.shouldSuppressStartView())
    }
    @Test fun candidateFontAndRowGapAreFixedConstants() {
        assertEquals(19f, PreferenceRules.CAND_FONT_DEFAULT, 0.0001f)
        assertEquals(19f, PreferenceRules.CAND_ROW_GAP_DP, 0.0001f)
        assertEquals(19f, PreferenceRules.normalizeCandFontSp(12f), 0.0001f)
        assertEquals(19f, PreferenceRules.normalizeCandFontSp(20f), 0.0001f)
    }
}
