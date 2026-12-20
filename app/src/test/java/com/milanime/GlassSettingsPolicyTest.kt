package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassSettingsPolicyTest {

    private val minDarkAlpha = GlassSettingsPolicy.MIN_DARK_OPACITY_PERCENT * 255 / 100

    @Test
    fun darkBlurredOutfallKeepsReadableFloor() {
        // 模糊不可用：opacity 0 也压到可读底线
        val s0 = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 0, blurDp = 44, blurAvailable = false)
        assertEquals(minDarkAlpha, s0.alpha)
        assertFalse(s0.useBlur)
        assertTrue(s0.readable)

        // 模糊不可用：opacity 50 同样被地板抬到 80%
        val s50 = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 50, blurDp = 44, blurAvailable = false)
        assertEquals(minDarkAlpha, s50.alpha)
        assertTrue(s50.readable)

        // 模糊不可用：opacity 100 实色
        val s100 = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 100, blurDp = 44, blurAvailable = false)
        assertEquals(255, s100.alpha)
    }

    @Test
    fun darkBlurAvailableHonorsOpacitySlider() {
        // 模糊可用：允许全透
        val s0 = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 0, blurDp = 44, blurAvailable = true)
        assertEquals(0, s0.alpha)
        assertTrue(s0.useBlur)
        assertFalse(s0.readable)

        val s50 = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 50, blurDp = 44, blurAvailable = true)
        assertEquals(50 * 255 / 100, s50.alpha)
        assertTrue(s50.useBlur)
    }

    @Test
    fun blurDisabledWhenDpZeroRegardlessOfAvailability() {
        val s = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 50, blurDp = 0, blurAvailable = true)
        assertFalse(s.useBlur)
        // 无模糊时回到可读地板
        assertEquals(minDarkAlpha, s.alpha)
    }

    @Test
    fun lightPathKeepsLegacyOpacityMapping() {
        val s0 = GlassSettingsPolicy.panelStyle(isDark = false, opacityPercent = 0, blurDp = 44, blurAvailable = true)
        assertEquals(0, s0.alpha)
        assertTrue(s0.readable)
        val s100 = GlassSettingsPolicy.panelStyle(isDark = false, opacityPercent = 100, blurDp = 44, blurAvailable = true)
        assertEquals(255, s100.alpha)
    }

    @Test
    fun opacityIsClamped() {
        val high = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 150, blurDp = 0, blurAvailable = false)
        assertEquals(255, high.alpha)
        val low = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = -10, blurDp = 0, blurAvailable = false)
        assertEquals(minDarkAlpha, low.alpha)
    }

    @Test
    fun darkThemeIsNotShortCircuitedForBlur() {
        // 深色 + 模糊可用 + blurDp>0：useBlur 必须为 true（不再被 darkTheme 短路）
        val s = GlassSettingsPolicy.panelStyle(isDark = true, opacityPercent = 50, blurDp = 60, blurAvailable = true)
        assertTrue(s.useBlur)
        assertEquals(GlassSettingsPolicy.DARK_BASE_RGB, s.baseRgb)
    }
}
