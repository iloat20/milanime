package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassSettingsPolicyTest {

    @Test
    fun darkModeUsesTranslucentFrostedPlatterWithBlur() {
        // v0.9.268：深色改为透明磨砂背板；模糊可用时透明度随滑杆映射，默认 50 档约半透
        for (available in listOf(true, false)) {
            val s0 = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 0, blurPx = 60, blurAvailable = available)
            val s50 = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 50, blurPx = 60, blurAvailable = available)
            val s100 = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 100, blurPx = 60, blurAvailable = available)
            assertEquals(0x0E0F11, s0.baseRgb)
            assertEquals(0x0E0F11, s50.baseRgb)
            assertEquals(0x0E0F11, s100.baseRgb)
            if (available) {
                assertTrue(s50.useBlur)
                assertEquals(0, s0.alpha)
                assertEquals(127, s50.alpha)
                assertEquals(255, s100.alpha)
                assertTrue(s50.readable)
            } else {
                assertFalse(s50.useBlur)
                // 模糊不可用时抬高到可读暗底兜底，不再完全透明
                assertEquals(GlassSettingsPolicy.MIN_DARK_FALLBACK_ALPHA, s0.alpha)
                assertEquals(GlassSettingsPolicy.MIN_DARK_FALLBACK_ALPHA, s50.alpha)
                assertEquals(255, s100.alpha)
                assertTrue(s0.readable)
            }
        }
    }

    @Test
    fun darkModeWithBlurDisabledFallsBackToReadableDarkPlatter() {
        val s = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 50, blurPx = 0, blurAvailable = true)
        assertFalse(s.useBlur)
        assertEquals(GlassSettingsPolicy.MIN_DARK_FALLBACK_ALPHA, s.alpha)
        assertTrue(s.readable)
    }

    @Test
    fun darkGlassGradientAlphaMapsFullRange() {
        assertEquals(0, GlassSettingsPolicy.darkGlassTopAlpha(0))
        assertEquals(127, GlassSettingsPolicy.darkGlassTopAlpha(50))
        assertEquals(255, GlassSettingsPolicy.darkGlassTopAlpha(100))
        assertEquals(0, GlassSettingsPolicy.darkGlassBottomAlpha(0))
        assertEquals(140, GlassSettingsPolicy.darkGlassBottomAlpha(50))
        assertEquals(255, GlassSettingsPolicy.darkGlassBottomAlpha(100))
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
