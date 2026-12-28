package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyPressAnimationPolicyTest {
    @Test fun animationsFollowSystemDurationScale() {
        assertTrue(KeyPressAnimationPolicy.animationsAllowed(1f))
        assertTrue(KeyPressAnimationPolicy.animationsAllowed(0.5f))
        assertFalse(KeyPressAnimationPolicy.animationsAllowed(0f))
        assertFalse(KeyPressAnimationPolicy.animationsAllowed(-1f))
    }

    @Test fun progressIsClampedToZeroOne() {
        assertEquals(0f, KeyPressAnimationPolicy.progress(1000L, 900L), 0.0001f)
        assertEquals(0f, KeyPressAnimationPolicy.progress(1000L, 1000L), 0.0001f)
        assertEquals(0.5f, KeyPressAnimationPolicy.progress(1000L, 1070L, 140L), 0.0001f)
        assertEquals(1f, KeyPressAnimationPolicy.progress(1000L, 2000L, 140L), 0.0001f)
        assertEquals(1f, KeyPressAnimationPolicy.progress(1000L, 1100L, 0L), 0.0001f)
    }

    @Test fun easedProgressAndRadiusGrowThenStopAtDiagonal() {
        assertEquals(0f, KeyPressAnimationPolicy.easedProgress(0f), 0.0001f)
        assertEquals(1f, KeyPressAnimationPolicy.easedProgress(1f), 0.0001f)
        assertTrue(KeyPressAnimationPolicy.easedProgress(0.5f) > 0.5f)
        val max = KeyPressAnimationPolicy.maxRippleRadius(40f, 60f)
        assertEquals(36.0555f, max, 0.01f)
        assertEquals(0f, KeyPressAnimationPolicy.rippleRadius(40f, 60f, 0f), 0.0001f)
        assertEquals(max, KeyPressAnimationPolicy.rippleRadius(40f, 60f, 1f), 0.0001f)
        assertEquals(0f, KeyPressAnimationPolicy.maxRippleRadius(0f, 60f), 0.0001f)
    }

    @Test fun pressedFillAndRippleColorsDifferByThemeAndFadeOut() {
        assertTrue(KeyPressAnimationPolicy.pressedFillColor(true) != KeyPressAnimationPolicy.pressedFillColor(false))
        val glassStart = KeyPressAnimationPolicy.rippleColor(0f, true)
        val flatStart = KeyPressAnimationPolicy.rippleColor(0f, false)
        val end = KeyPressAnimationPolicy.rippleColor(1f, true)
        assertTrue(((glassStart ushr 24) and 0xFF) > 0)
        assertTrue(((flatStart ushr 24) and 0xFF) > 0)
        assertEquals(0, (end ushr 24) and 0xFF)
        assertTrue(((glassStart ushr 24) and 0xFF) > ((KeyPressAnimationPolicy.rippleColor(0.5f, true) ushr 24) and 0xFF))
    }
}