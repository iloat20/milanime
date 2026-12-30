package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassSettingsPolicyTest {

    @Test
    fun darkModeIsAlwaysSolidPlatterRegardlessOfOpacityOrBlur() {
        // v0.9.249：深色固定实色 #2C2E2F，不随不透明度/模糊变暗或透底
        for (opacity in listOf(0, 50, 100, 150, -10)) {
            for (available in listOf(true, false)) {
                val s = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = opacity, blurPx = 60, blurAvailable = available)
                assertEquals(255, s.alpha)
                assertFalse(s.useBlur)
                assertTrue(s.readable)
                assertEquals(0x2C2E2F, s.baseRgb)
            }
        }
    }

    @Test
    fun lightPathKeepsLegacyOpacityMapping() {
        val s0 = GlassSettingsPolicy.panelStyle(isDark = false, opacityPercent = 0, blurPx = 44, blurAvailable = true)
        assertEquals(0, s0.alpha)
        assertTrue(s0.readable)
        val s100 = GlassSettingsPolicy.panelStyle(isDark = false, opacityPercent = 100, blurPx = 44, blurAvailable = true)
        assertEquals(255, s100.alpha)
    }

}