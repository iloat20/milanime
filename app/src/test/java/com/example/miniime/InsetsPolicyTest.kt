package com.example.miniime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InsetsPolicyTest {

    @Test
    fun gate_defers_updates_during_animation_and_refreshes_once_at_end() {
        val gate = InsetsRefreshGate()
        assertTrue(gate.onInsetsApply())
        gate.onAnimationStart()
        assertFalse(gate.onInsetsApply())
        assertFalse(gate.onInsetsApply())
        assertTrue(gate.onAnimationEnd())
        assertFalse(gate.onAnimationEnd())
        assertTrue(gate.onInsetsApply())
    }

    @Test
    fun gate_waits_for_all_concurrent_animations() {
        val gate = InsetsRefreshGate()
        gate.onAnimationStart()
        gate.onAnimationStart()
        assertFalse(gate.onInsetsApply())
        assertFalse(gate.onAnimationEnd())
        assertTrue(gate.onAnimationEnd())
    }

    @Test
    fun bottom_padding_does_not_double_count_window_raise() {
        assertEquals(18 + 10, bottomPaddingPx(overlap = 30, navInset = 48, sysNav = 48, navRes = 48, liftPx = 10))
        assertEquals(10, bottomPaddingPx(overlap = 60, navInset = 48, sysNav = 48, navRes = 48, liftPx = 10))
        assertEquals(48 + 10, bottomPaddingPx(overlap = 0, navInset = 48, sysNav = 48, navRes = 48, liftPx = 10))
    }
}
