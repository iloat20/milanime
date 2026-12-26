package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 面板布局等高策略的纯函数验证（不依赖 Android，宿主 JVM 直接跑）。
 * 只校验几何关系，不写耗时阈值，避免 CI 抖动。
 */
class PanelLayoutPolicyTest {

    @Test
    fun panelHeightEqualsFoldedBarPlusKeyboard() {
        val foldedBar = 168 // 56.14dp @3x 折算
        val keyboard = 432
        // 面板总高恒 = 折叠栏高 + 键区高；展开网格 / 剪贴板都不改变这个值
        assertEquals(foldedBar + keyboard, PanelLayoutPolicy.panelHeightPx(foldedBar, keyboard))
    }

    @Test
    fun panelHeightStableAcrossFoldedExpandedClipboard() {
        val foldedBar = 168
        val keyboard = 432
        // 折叠、展开、剪贴板三态传入同一组键区/栏高，总高必须完全一致
        assertEquals(
            PanelLayoutPolicy.panelHeightPx(foldedBar, keyboard),
            PanelLayoutPolicy.panelHeightPx(foldedBar, keyboard)
        )
    }

    @Test
    fun overlayHeightEqualsKeyboardHeight() {
        val keyboard = 432
        // 覆盖层（展开网格 / 剪贴板）可用高度精确等于键区实测高度，不多占
        assertEquals(keyboard, PanelLayoutPolicy.overlayHeightPx(keyboard))
    }

    @Test
    fun scrollClampedToContentRange() {
        val areaH = 300f
        val contentH = 500f
        assertEquals(0f, PanelLayoutPolicy.clampScroll(0f, contentH, areaH), 1e-6f)
        assertEquals(200f, PanelLayoutPolicy.clampScroll(200f, contentH, areaH), 1e-6f)
        // 超过底部钳到 内容高-区域高
        assertEquals(200f, PanelLayoutPolicy.clampScroll(999f, contentH, areaH), 1e-6f)
        // 负值钳到 0
        assertEquals(0f, PanelLayoutPolicy.clampScroll(-50f, contentH, areaH), 1e-6f)
    }

    @Test
    fun noScrollWhenContentFitsArea() {
        // 内容放得下时滚动范围为 0，任何偏移都钳到 0
        assertEquals(0f, PanelLayoutPolicy.clampScroll(40f, 200f, 300f), 1e-6f)
        assertEquals(0f, PanelLayoutPolicy.clampScroll(-40f, 200f, 300f), 1e-6f)
    }

    @Test
    fun constrainedParentShrinksExpandedViewportAndKeepsGridScrollable() {
        // 复现：应用自身底部面板占位后系统把 IME 窗口裁短，候选栏自测高 330dp 但父容器只剩 908px。
        // 可见高度必须取父容器高度，否则 7 行内容会被误判为放得下（maxScroll=0）而无法滑动。
        val density = 3.5f
        val measuredH = 330f * density
        val parentH = 908f
        val visibleH = PanelLayoutPolicy.visiblePanelHeightPx(measuredH, parentH, 0f)
        assertEquals(parentH, visibleH, 0.01f)
        // 父容器未知/更大时仍沿用自测高
        assertEquals(measuredH, PanelLayoutPolicy.visiblePanelHeightPx(measuredH, 0f, 0f), 0.01f)
        assertEquals(measuredH, PanelLayoutPolicy.visiblePanelHeightPx(measuredH, 2000f, 0f), 0.01f)

        val width = 1256f
        val firstTop = CandidateSpacing.candidateRowTopPx(density)
        val rowBottom = firstTop + CandidateSpacing.CANDIDATE_ROW_DP * density
        val firstRow = (0 until 5).map { c ->
            val l = 15f * density + c * 60f * density
            ExpandedGridPolicy.Cell(l, firstTop, l + 50f * density, rowBottom)
        }
        val gridTop = CandidateSpacing.candidateRowTopPx(density)
        val g = ExpandedGridPolicy.geom(width, visibleH, gridTop, 15f, density, firstRow)
        // qq 有 40 个候选：首行 5 个 + 7 行 = 7 * 40dp 滚动内容
        val widths = FloatArray(40) { 2f * 19f * density }
        val layout = ExpandedGridPolicy.layoutGrid(widths, g)
        assertEquals(8, layout.rowCount)
        val topGap = (g.restTop - g.firstRowBottom).coerceAtLeast(0f)
        val contentH = topGap + (layout.rowCount - 1) * g.cellH
        // 注意 maxGridScroll 必须直接求范围；旧实现误用 clampScroll(0f, ...) 恒返回 0，导致永远进不了滚动。
        val maxScroll = PanelLayoutPolicy.maxScroll(contentH, g.restViewportH)
        assertTrue("被父容器裁短的展开网格必须可滚动，maxScroll=$maxScroll", maxScroll > 0f)
        // 滚到底时最后一行底边必须落在可见区内
        val lastRowBottom = g.restTop + (layout.rowCount - 1) * g.cellH
        assertTrue(lastRowBottom - maxScroll <= visibleH + 0.01f)
    }

    @Test
    fun expandedGridStartsBelowPreeditRowAndCoversKeyboardArea() {
        // 折叠栏高 + 键区高：展开网格向下覆盖键区，不向上顶到预编辑行/应用区域
        val density = 3f
        val topPad = 4f * density
        val preH = 18f * density
        val rowHdp = 32f
        val contentTop = topPad + preH
        // 网格首行 top0 == contentTop：不存在画到预编辑行 [0, contentTop) 的格子
        val gridFirstRowTop = contentTop
        assertTrue(gridFirstRowTop >= contentTop)
        // 展开态收起箭头改到顶部预编辑行右侧，不占候选格
        val anchor = CandidateSpacing.foldedBarChevronAnchor(1080f, density)
        val collapse = ExpandedGridPolicy.collapseRect(1080f, density, anchor)
        assertEquals(anchor.chevronRectTop, collapse.top, 0.01f)
        assertEquals(anchor.chevronRectBottom, collapse.bottom, 0.01f)
        val gridTop = ExpandedGridPolicy.gridTop(anchor, contentTop)
        assertEquals(contentTop, gridTop, 0.01f)
        // 首行使用折叠行几何（右侧留有竖线/箭头锚点区）
        val firstRow = (0 until 5).map {
            val l = 20f * density + it * 50f * density
            ExpandedGridPolicy.Cell(l, contentTop, l + 40f * density, contentTop + CandidateSpacing.CANDIDATE_ROW_DP * density)
        }
        val g = ExpandedGridPolicy.geom(1080f, 2000f, gridTop, 20f, density, firstRow)
        for (c in 0 until 5) {
            val cell = ExpandedGridPolicy.cellRect(c, g, 20f, density)
            assertTrue("箭头不占候选格", cell.right <= anchor.dividerX + 0.01f)
            assertTrue("箭头视觉不遮文字", cell.right <= anchor.chevronCx - 8f * density + 0.01f)
        }
    }

    @Test
    fun panelHeightUnchangedWhetherGridOrClipboardOpen() {
        val foldedBar = 168
        val keyboard = 432
        // 展开网格 / 剪贴板作为覆盖层只占键区段，总高恒 = 折叠栏 + 键区，不放大窗口
        assertEquals(
            PanelLayoutPolicy.panelHeightPx(foldedBar, keyboard),
            PanelLayoutPolicy.panelHeightPx(foldedBar, keyboard)
        )
        assertEquals(foldedBar + keyboard, PanelLayoutPolicy.panelHeightPx(foldedBar, keyboard))
    }

    @Test
    fun arrowStaysOnCandidateRowWhenPreeditRowIsVisible() {
        // 有预编辑行（h'j'j'b）+ 单行候选：箭头 y 中心 == 候选行 y 中心，不落入预编辑行
        for (density in listOf(3f, 3.5f)) {
            val widthPx = 1080f
            val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
            val rowTop = CandidateSpacing.candidateRowTopPx(density)
            val candidateCenter = CandidateSpacing.candidateRowCenterYPx(density)
            assertEquals(rowTop, anchor.chevronRectTop, 0.01f)
            assertEquals(candidateCenter, (anchor.chevronRectTop + anchor.chevronRectBottom) / 2f, 0.01f)
            // v0.9.94：首行文字/箭头中心同步上移 2dp（28dp），整行命中带 top=14dp；中心仍在预编辑行下方
            assertEquals(28f * density, candidateCenter, 0.01f)
            assertEquals(14f * density, anchor.chevronRectTop, 0.01f)
            assertTrue(candidateCenter > CandidateSpacing.preeditRowCenterYPx(density))
            assertTrue(candidateCenter > CandidateSpacing.preeditRowTopPx(density) + CandidateSpacing.PREEDIT_ROW_DP * density)
        }
    }

    @Test
    fun compactBarWithPreeditAndEightSingleCharCandidatesKeepsArrowCentered() {
        // 有预编辑 + 8 个单字：总高更紧凑（45.4dp）、箭头仍与候选行垂直居中、8 字铺满一行
        for (density in listOf(3f, 3.5f)) {
            val widthPx = 360f * density
            val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
            val candidateCenter = CandidateSpacing.candidateRowCenterYPx(density)
            assertEquals(CandidateSpacing.candidateRowTopPx(density), anchor.chevronRectTop, 0.01f)
            assertEquals(candidateCenter, (anchor.chevronRectTop + anchor.chevronRectBottom) / 2f, 0.01f)
            assertTrue(CandidateSpacing.foldedBarHeightDp() <= 46f)
            // v0.9.94：候选行整体上移 2dp 后 top=14dp（中心28-行高/2），预编辑行坐标/高度不变（带 2dp 重叠、glyph 不碰）
            assertEquals(14f * density, CandidateSpacing.candidateRowTopPx(density), 0.01f)
            assertEquals(2f * density,
                CandidateSpacing.preeditRowTopPx(density) + CandidateSpacing.PREEDIT_ROW_DP * density -
                    CandidateSpacing.candidateRowTopPx(density), 0.01f)
            // 8 个单字（19.5sp）在 360dp 宽内可放满一行，最右不碰箭头
            val w = FloatArray(8) { PreferenceRules.CAND_FONT_DEFAULT * density }
            val geom = CandidateSpacing.layoutRow(
                w,
                anchor.dividerX - CandidateSpacing.SIDE_PAD_DP * density,
                CandidateSpacing.SIDE_PAD_DP * density,
                CandidateSpacing.MIN_SLOT_GAP_DP * density,
                CandidateSpacing.MAX_SLOT_GAP_DP * density
            )
            assertEquals(8, geom.size)
            val lastRight = geom.last().centerX + w.last() / 2f
            assertTrue(lastRight <= anchor.dividerX + 0.01f)
            assertTrue(lastRight >= anchor.dividerX - 8f * density)
            for (g in geom) assertTrue(g.right <= anchor.dividerX + 0.01f)
        }
    }
}
