package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackspacePolicyTest {
    @Test fun repeatScheduleHasThreeStages() {
        assertEquals(420L, BackspacePolicy.HOLD_DELAY_MS)
        for (step in 0 until 8) assertEquals(70L, BackspacePolicy.repeatDelayMs(step))
        for (step in 8 until 20) assertEquals(45L, BackspacePolicy.repeatDelayMs(step))
        for (step in listOf(20, 21, 100)) assertEquals(30L, BackspacePolicy.repeatDelayMs(step))
    }

    @Test fun swipeArmAndCancelThresholds() {
        assertTrue(BackspacePolicy.shouldArmQuickDelete(-8f))
        assertTrue(BackspacePolicy.shouldArmQuickDelete(-20f))
        assertFalse(BackspacePolicy.shouldArmQuickDelete(-7.9f))
        assertFalse(BackspacePolicy.shouldArmQuickDelete(0f))
        assertTrue(BackspacePolicy.shouldCancelQuickDelete(-2.9f))
        assertFalse(BackspacePolicy.shouldCancelQuickDelete(-3f))
        assertFalse(BackspacePolicy.shouldCancelQuickDelete(-12f))
    }
}
