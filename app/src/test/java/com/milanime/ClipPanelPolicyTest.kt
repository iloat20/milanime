package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.85 剪贴板面板布局策略测试（真机反馈：标题栏被列表压住 / 首屏显示过多 / 无「还有更多」提示）。
 */
class ClipPanelPolicyTest {

    @Test fun headerNeverOverlapsList() {
        val lay = ClipPanelPolicy.layout(
            panelHeightPx = 1400, headerHeightPx = 140, footerHeightPx = 70,
            stridePx = 200, totalItems = 12
        )
        assertEquals(140, lay.headerBottom)
        assertEquals(140, lay.listTop)          // 列表从标题栏下沿开始
        assertFalse(lay.overlaps)
        // 列表 + 页脚不越过面板高度
        assertTrue(lay.footerTop + lay.footerHeight <= 1400)
        assertTrue(lay.listHeight > 0)
    }

    @Test fun headerNeverOverlapsEvenWhenPanelTooShort() {
        val lay = ClipPanelPolicy.layout(
            panelHeightPx = 160, headerHeightPx = 140, footerHeightPx = 60,
            stridePx = 200, totalItems = 9
        )
        assertFalse(lay.overlaps)
        assertEquals(lay.headerBottom, lay.listTop)
        assertEquals(0, lay.listHeight)
    }

    @Test fun firstScreenShowsAtMostFiveRows() {
        // 可用高度充足（10 行）：首屏仍只显示 5 条
        assertEquals(5, ClipPanelPolicy.visibleRows(12))
        val lay = ClipPanelPolicy.layout(
            panelHeightPx = 2000, headerHeightPx = 140, footerHeightPx = 60,
            stridePx = 200, totalItems = 12
        )
        assertEquals(5 * 200, lay.listHeight)
        // 10 行内容只露出 5 行的高度 → 其余 7 条靠 ScrollView 下滑查看
        assertEquals(5, lay.listHeight / 200)
    }

    @Test fun fewerThanFiveItemsShrinkListWithoutBlank() {
        assertEquals(3, ClipPanelPolicy.visibleRows(3))
        val lay = ClipPanelPolicy.layout(
            panelHeightPx = 2000, headerHeightPx = 140, footerHeightPx = 60,
            stridePx = 200, totalItems = 3
        )
        assertEquals(3 * 200, lay.listHeight)   // 不留大片空白
    }

    @Test fun scrollHeightClampsToAvailableHeight() {
        // 可用高度只放得下 2 整行
        assertEquals(2 * 200, ClipPanelPolicy.scrollHeightPx(550, 200, 12))
        // 极端：高度不足一行
        assertEquals(0, ClipPanelPolicy.scrollHeightPx(150, 200, 12))
        // 无条目/非法 stride
        assertEquals(0, ClipPanelPolicy.scrollHeightPx(1000, 200, 0))
        assertEquals(0, ClipPanelPolicy.scrollHeightPx(1000, 0, 12))
    }

    @Test fun moreHintOnlyWhenMoreThanFive() {
        assertFalse(ClipPanelPolicy.hasMore(0))
        assertFalse(ClipPanelPolicy.hasMore(5))
        assertTrue(ClipPanelPolicy.hasMore(6))
        assertTrue(ClipPanelPolicy.hasMore(30))
        assertEquals("", ClipPanelPolicy.moreLabel(5))
        assertEquals("还有 1 条，下滑查看", ClipPanelPolicy.moreLabel(6))
        assertEquals("还有 7 条，下滑查看", ClipPanelPolicy.moreLabel(12))
    }

    // ---------------- v0.9.86 参考图重做：新布局 / 标签 / 常用语策略 ----------------

    @Test fun openingClipboardCoversWholeKeyboardAreaAndHidesToolbar() {
        // 打开时覆盖层顶边归 0（盖住原候选栏折叠区），原键盘表面（工具栏图标 + 键区）必须隐藏
        assertEquals(0, ClipPanelPolicy.overlayTopMarginPx(168, open = true))
        assertEquals(168, ClipPanelPolicy.overlayTopMarginPx(168, open = false))
        // 关闭后恢复折叠栏高度（负值按 0 兜底）
        assertEquals(0, ClipPanelPolicy.overlayTopMarginPx(-5, open = false))
        assertTrue(ClipPanelPolicy.hidesKeyboardSurface(open = true))
        assertFalse(ClipPanelPolicy.hidesKeyboardSurface(open = false))
    }

    @Test fun headerNotOverlappedWhenPanelCoversFullKeyboardArea() {
        // 面板整块高度 = 折叠栏 56 + 键区 210 = 266dp 换算 px，header = 48+22dp；列表从 header 下沿开始
        val panelH = 800
        val headerH = 210
        val footerH = 60
        val available = panelH - headerH - footerH
        val slot = ClipPanelPolicy.cardSlotPx(available)
        val lay = ClipPanelPolicy.layout(panelH, headerH, footerH, slot, totalItems = 12)
        assertFalse(lay.overlaps)
        assertEquals(headerH, lay.listTop)
        // 首屏恰好 5 个槽位高度（不超过可用高度），其余条数靠滚动
        assertEquals(5, lay.listHeight / slot)
        assertTrue(lay.listHeight <= available)
    }

    @Test fun countLabelShowsCurrentCountOverCapacity() {
        assertEquals("3/99999", ClipPanelPolicy.countLabel(3))
        assertEquals("0/99999", ClipPanelPolicy.countLabel(0))
        assertEquals("30/99999", ClipPanelPolicy.countLabel(30))
        assertEquals("0/99999", ClipPanelPolicy.countLabel(-2))
    }

    @Test fun clipboardPanelHasNoPhrasesTabAndReusesKeyboardPanel() {
        // 真机反馈「剪贴板不用常用语」+「面板不是用的键盘面板」：
        // 只保留剪贴板单页，无分tags/常用语入口；面板基重复用键盘 panel 背景，不再自绘独立白底。
        assertFalse(ClipPanelPolicy.HAS_PHRASES_TAB)
        assertFalse("剪贴板右上角不得再显示设置/齿轮图标", ClipPanelPolicy.SHOWS_SETTINGS_ICON)
        assertFalse("剪贴板自绘不透明面板底，不依赖透明透出键盘", ClipPanelPolicy.USES_KEYBOARD_PANEL_BACKGROUND)
        assertEquals("剪贴板", ClipPanelPolicy.TITLE)
        assertFalse(ClipPanelPolicy.USES_KEYBOARD_PANEL_BACKGROUND)
    }

    @Test fun cardPreviewLinesAdaptToHeightAndExpand() {
        assertEquals(2, ClipPanelPolicy.previewMaxLines(40f, expanded = false))
        assertEquals(2, ClipPanelPolicy.previewMaxLines(30f, expanded = false))
        assertEquals(1, ClipPanelPolicy.previewMaxLines(24f, expanded = false))
        assertEquals(24, ClipPanelPolicy.previewMaxLines(24f, expanded = true))
    }

    @Test fun glassOpacityAndBlurMapFullRange() {
        assertEquals(0, GlassSettingsPolicy.glassTopAlpha(0))
        assertEquals(255, GlassSettingsPolicy.glassTopAlpha(100))
        assertEquals(0, GlassSettingsPolicy.glassBottomAlpha(0))
        assertEquals(225, GlassSettingsPolicy.glassBottomAlpha(100))
        assertEquals(0f, GlassSettingsPolicy.blurRadiusPx(0), 0.001f)
        assertEquals(44f, GlassSettingsPolicy.blurRadiusPx(44), 0.001f)
        assertEquals(150f, GlassSettingsPolicy.blurRadiusPx(150), 0.001f)
        assertEquals(150f, GlassSettingsPolicy.blurRadiusPx(300), 0.001f)
        assertEquals(0f, GlassSettingsPolicy.blurRadiusPx(-10), 0.001f)
        assertEquals("模糊半径按像素封顶 150px", 150, GlassSettingsPolicy.MAX_BLUR_PX)
        assertEquals("旧版 44dp@3x 迁移为 132px", 132, GlassSettingsPolicy.legacyDpToBlurPx(44, 3f))
        assertEquals("旧版 60dp@3x 超过 150px 时封顶", 150, GlassSettingsPolicy.legacyDpToBlurPx(60, 3f))
        assertEquals("旧版 0dp 迁移后仍为 0", 0, GlassSettingsPolicy.legacyDpToBlurPx(0, 3f))
    }
}
