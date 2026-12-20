package com.milaniem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.86 剪贴板内容配色主题测试：面板基重复用键盘 panel 背景，内容卡片/文字在浅深主题均清晰有层次。
 */
class ClipPanelThemeTest {

    private fun alpha(c: Int): Int = (c ushr 24) and 0xFF

    /** 相对亮度（0..1），只看 RGB，忽略 alpha */
    private fun luminance(c: Int): Float {
        val r = ((c ushr 16) and 0xFF) / 255f
        val g = ((c ushr 8) and 0xFF) / 255f
        val b = (c and 0xFF) / 255f
        return 0.2126f * r + 0.7152f * g + 0.0722f * b
    }

    @Test
    fun lightThemeHasWhiteCardsAndDarkTextOnKeyboardGlassPanel() {
        val c = ClipPanelTheme.forDark(false)
        assertEquals(false, c.dark)
        assertTrue("light cardTop 应为白色", luminance(c.cardTop) > 0.95f)
        assertTrue("light cardBottom 应为近白", luminance(c.cardBottom) > 0.90f)
        assertEquals(0xFF, alpha(c.cardTop))
        assertTrue("卡片描边应很淡", alpha(c.cardStroke) <= 0x30)
        assertTrue("light 主文字应为深色", luminance(c.textPrimary) < 0.20f)
        assertTrue("light 次要文字应比主文字浅但可读", luminance(c.textSecondary) > luminance(c.textPrimary))
        assertTrue(luminance(c.textSecondary) < 0.65f)
        assertTrue(luminance(c.sheetBg) > 0.95f)
    }

    @Test
    fun darkThemeHasTranslucentGlassCardsAndLightText() {
        val c = ClipPanelTheme.forDark(true)
        assertTrue(c.dark)
        assertTrue("dark 卡片必须是半透明玻璃（alpha < 0x60）", alpha(c.cardTop) < 0x60)
        assertTrue("cardBottom 更通透明亮", alpha(c.cardBottom) <= alpha(c.cardTop))
        assertTrue("卡片上仍带可见 tint", alpha(c.cardTop) >= 0x18)
        assertTrue("深色卡片描边应为低透明浅线", alpha(c.cardStroke) in 0x20..0x60)
        assertTrue("卡片底不应是纯实心灰", luminance(c.cardBottom) > 0.60f)
        assertTrue("dark 主文字应为浅色", luminance(c.textPrimary) > 0.85f)
        assertTrue("dark 次要文字为半透明浅色", alpha(c.textSecondary) in 0x80..0xE0)
        assertTrue(luminance(c.sheetBg) < 0.15f)
    }

    @Test
    fun lightAndDarkThemesAreDistinctButInternallyConsistent() {
        val l = ClipPanelTheme.forDark(false)
        val d = ClipPanelTheme.forDark(true)
        assertTrue(luminance(l.textPrimary) < luminance(d.textPrimary))
        assertTrue(luminance(l.cardTop) > 0.95f && alpha(d.cardTop) < 0x60)
        assertEquals(0xFF, alpha(l.accent))
        assertEquals(0xFF, alpha(d.accent))
        assertEquals(0xFF, alpha(l.danger))
        assertEquals(0xFF, alpha(d.danger))
        assertNotEquals(l.cardTop, d.cardTop)
    }
}
