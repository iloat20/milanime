package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.85 功能键激活态柔和高亮测试（真机反馈：大写 Shift 激活态纯白块太刺眼）。
 */
class KeyHighlightPolicyTest {

    @Test fun activeFillIsTranslucentTintNotOpaqueWhite() {
        for (glass in listOf(false, true)) {
            val fill = KeyHighlightPolicy.activeFill(glass)
            val alpha = (fill ushr 24) and 0xFF
            val rgb = fill and 0xFFFFFF
            // 半透明：约 20%–45% 不透明度
            assertTrue("alpha=$alpha too low", alpha >= 0x33)
            assertTrue("alpha=$alpha too high", alpha <= 0x73)
            // 绝不是纯白实底（旧 bug：shiftOn → colorText 0xFFECECEC）
            assertTrue("must not be opaque white", !(alpha == 0xFF && rgb == 0xFFFFFF))
            assertTrue("must not be opaque near-white", !(alpha > 0xE0 && (rgb and 0xFF) > 0xD0))
        }
        // 玻璃模式更通透（alpha 更低或相近）
        assertTrue(((KeyHighlightPolicy.activeFill(true) ushr 24) and 0xFF) <=
            ((KeyHighlightPolicy.activeFill(false) ushr 24) and 0xFF) + 0x1A)
    }

    @Test fun activeTextReadableOnTintOverDarkKeyboard() {
        for (glass in listOf(false, true)) {
            val bg = KeyHighlightPolicy.activeComposite(glass)
            val ratio = KeyHighlightPolicy.contrastRatio(KeyHighlightPolicy.activeText(), bg)
            // 亮冷白文字对半透明 tint 合成色对比度应达到 WCAG AA（≥4.5）
            assertTrue("contrast=$ratio glass=$glass", ratio >= 4.5)
        }
        // 激活底叠在深色底上后仍是深色系（不刺眼）：亮度明显低于纯白
        val lum = KeyHighlightPolicy.relativeLuminance(KeyHighlightPolicy.activeComposite(false))
        assertTrue("luminance=$lum", lum < 0.35)
        val whiteLum = KeyHighlightPolicy.relativeLuminance(0xFFFFFFFF.toInt())
        assertTrue(lum < whiteLum * 0.5)
    }

    @Test fun compositeOverAndContrastSanity() {
        // 0x00000000 叠任何底色 = 底色；0xFFFFFFFF 叠任何底色 = 纯白
        assertEquals(0xFF2A2A2A.toInt(), KeyHighlightPolicy.compositeOver(0x00FFFFFF, 0xFF2A2A2A.toInt()))
        assertEquals(0xFFFFFFFF.toInt(), KeyHighlightPolicy.compositeOver(0xFFFFFFFF.toInt(), 0xFF050505.toInt()))
        assertEquals(21.0, KeyHighlightPolicy.contrastRatio(0xFFFFFFFF.toInt(), 0xFF000000.toInt()), 0.01)
    }

    @Test fun activeStateRules() {
        // Shift：上档或 Caps Lock 激活；否则未激活
        assertTrue(KeyHighlightPolicy.isActive(KeyboardUi.KEY_SHIFT, true, false, KeyboardUi.PAGE_LETTERS, true))
        assertTrue(KeyHighlightPolicy.isActive(KeyboardUi.KEY_SHIFT, false, true, KeyboardUi.PAGE_LETTERS, true))
        assertTrue(KeyHighlightPolicy.isActive(KeyboardUi.KEY_SHIFT, true, true, KeyboardUi.PAGE_LETTERS, true))
        assertFalse(KeyHighlightPolicy.isActive(KeyboardUi.KEY_SHIFT, false, false, KeyboardUi.PAGE_LETTERS, true))
        // 数字页切换键：只有当前处于数字页才高亮
        assertTrue(KeyHighlightPolicy.isActive(KeyboardUi.KEY_NUM, false, false, KeyboardUi.PAGE_NUM, true))
        assertFalse(KeyHighlightPolicy.isActive(KeyboardUi.KEY_NUM, false, false, KeyboardUi.PAGE_LETTERS, true))
        assertTrue(KeyHighlightPolicy.isActive(KeyboardUi.KEY_SYM, false, false, KeyboardUi.PAGE_NUM, true))
        assertTrue(KeyHighlightPolicy.isActive(KeyboardUi.KEY_SYMBOL, false, false, KeyboardUi.PAGE_SYMBOL, true))
        assertFalse(KeyHighlightPolicy.isActive(KeyboardUi.KEY_SYMBOL, false, false, KeyboardUi.PAGE_LETTERS, true))
        // 语言键：英文直输态高亮
        assertTrue(KeyHighlightPolicy.isActive(KeyboardUi.KEY_LANG, false, false, KeyboardUi.PAGE_LETTERS, false))
        assertFalse(KeyHighlightPolicy.isActive(KeyboardUi.KEY_LANG, false, false, KeyboardUi.PAGE_LETTERS, true))
        // 普通字母/空格/退格/动作键不参与激活态
        assertFalse(KeyHighlightPolicy.isActive("q", true, true, KeyboardUi.PAGE_LETTERS, false))
        assertFalse(KeyHighlightPolicy.isActive(KeyboardUi.KEY_SPACE, true, true, KeyboardUi.PAGE_LETTERS, false))
        assertFalse(KeyHighlightPolicy.isActive(KeyboardUi.KEY_BACKSPACE, true, true, KeyboardUi.PAGE_LETTERS, false))
        assertFalse(KeyHighlightPolicy.isActive(KeyboardUi.KEY_ACTION, true, true, KeyboardUi.PAGE_LETTERS, false))
    }

    // ---------- v0.9.86 语言切换键主题配色（真机反馈：浅色玻璃下拼/英文字近白不可见） ----------

    @Test fun languageKeyColorsFollowThemeAndAreReadableOnLightGlassAndDarkKeys() {
        val whiteGlassKey = 0xFFF7F7F7.toInt()
        val darkKey = 0xFF2A2A2A.toInt()
        for (chinese in listOf(true, false)) {
            // 浅色玻璃主题：无论中文/英文态，主/副文字都必须是深色
            val light = KeyHighlightPolicy.languageKeyColors(glassMode = true, chineseMode = chinese)
            assertTrue("light primary 必须深色 lum=${KeyHighlightPolicy.relativeLuminance(light.primary)}",
                KeyHighlightPolicy.relativeLuminance(light.primary) < 0.15)
            assertTrue("light secondary 必须深色", KeyHighlightPolicy.relativeLuminance(light.secondary) < 0.25)
            val lightBg = if (!chinese) {
                // 英文态：激活底叠在浅色玻璃键上
                KeyHighlightPolicy.compositeOver(KeyHighlightPolicy.activeFill(true), whiteGlassKey)
            } else whiteGlassKey
            val pLight = KeyHighlightPolicy.contrastRatio(light.primary, lightBg)
            val sLight = KeyHighlightPolicy.contrastRatio(
                KeyHighlightPolicy.compositeOver(light.secondary, lightBg), lightBg)
            assertTrue("浅色玻璃(中文=$chinese) 主字对比度=$pLight 应 ≥4.5", pLight >= 4.5)
            assertTrue("浅色玻璃(中文=$chinese) 副字对比度=$sLight 应 ≥4.5", sLight >= 4.5)
            // 浅色主题弧线为深色半透明（不是旧的浅色/不可见）
            assertTrue(((light.arc ushr 24) and 0xFF) >= 0x40)
            assertTrue(KeyHighlightPolicy.relativeLuminance(light.arc) < 0.2)

            // 深色主题：主/副文字浅色，深色键/深色激活底上对比度达标
            val dark = KeyHighlightPolicy.languageKeyColors(glassMode = false, chineseMode = chinese)
            assertTrue("dark primary 必须浅色", KeyHighlightPolicy.relativeLuminance(dark.primary) > 0.75)
            assertTrue("dark secondary 必须浅色", KeyHighlightPolicy.relativeLuminance(dark.secondary) > 0.45)
            val darkBg = if (!chinese) KeyHighlightPolicy.activeComposite(false) else darkKey
            val pDark = KeyHighlightPolicy.contrastRatio(dark.primary, darkBg)
            val sDark = KeyHighlightPolicy.contrastRatio(
                KeyHighlightPolicy.compositeOver(dark.secondary, darkBg), darkBg)
            assertTrue("深色(中文=$chinese) 主字对比度=$pDark 应 ≥4.5", pDark >= 4.5)
            assertTrue("深色(中文=$chinese) 副字对比度=$sDark 应 ≥4.5", sDark >= 4.5)
            assertTrue("深色主题弧线为浅色半透明", KeyHighlightPolicy.relativeLuminance(dark.arc) > 0.7)
        }
    }

    @Test fun languageKeyColorsAreIndependentOfShiftStateAndLightActiveTextIsDark() {
        // 浅色玻璃激活态前景必须是深色（Shift / 英文态通用），不再用亮白
        for (glass in listOf(false, true)) {
            val fg = KeyHighlightPolicy.activeForeground(glass)
            if (glass) {
                assertTrue("light-glass active foreground 应深色",
                    KeyHighlightPolicy.relativeLuminance(fg) < 0.15)
                val bg = KeyHighlightPolicy.compositeOver(
                    KeyHighlightPolicy.activeFill(true), 0xFFF7F7F7.toInt())
                assertTrue(KeyHighlightPolicy.contrastRatio(fg, bg) >= 4.5)
            } else {
                assertEquals(KeyHighlightPolicy.ACTIVE_TEXT, fg)
                assertTrue(KeyHighlightPolicy.contrastRatio(fg, KeyHighlightPolicy.activeComposite(false)) >= 4.5)
            }
        }
        // languageKeyColors 的入参没有 shift/caps：只要主题+模式相同，Shift 激活与否颜色完全一致；
        // 且浅色下英文态主字不是近白（旧 bug）
        val lightEn = KeyHighlightPolicy.languageKeyColors(true, false)
        assertTrue(lightEn.primary != KeyHighlightPolicy.ACTIVE_TEXT)
        assertTrue(KeyHighlightPolicy.contrastRatio(lightEn.primary, 0xFFF7F7F7.toInt()) >= 4.5)
        // 同一模式下重复调用结果稳定（纯函数，不被 Shift 全局状态污染）
        assertEquals(lightEn, KeyHighlightPolicy.languageKeyColors(true, false))
    }
}
