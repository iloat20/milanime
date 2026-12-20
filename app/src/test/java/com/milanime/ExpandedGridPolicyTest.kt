package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpandedGridPolicyTest {
    private fun refGeom(d: Float, w: Float, count: Int = 5, singleWidthDp: Float = 19.5f): ExpandedGridPolicy.Geom {
        val top = CandidateSpacing.candidateRowTopPx(d)
        val rowH = CandidateSpacing.CANDIDATE_ROW_DP * d
        val first = CandidateSpacing.foldedFirstRowGeom(
            FloatArray(count) { singleWidthDp * d }, CandidateSpacing.PREEDIT_LEFT_DP * d,
            PreferenceRules.CAND_ROW_GAP_DP * d, count
        )
        val ref = first.map { ExpandedGridPolicy.Cell(it.left, top, it.right, top + rowH) }
        val anchor = CandidateSpacing.foldedBarChevronAnchor(w, d)
        return ExpandedGridPolicy.geom(w, 300f * d, ExpandedGridPolicy.gridTop(anchor, top), CandidateSpacing.SIDE_PAD_DP, d, ref)
    }

    @Test fun longGridCandidateTextIsEllipsizedWithoutChangingShortOnes() {
        assertEquals("表达一下", ExpandedGridPolicy.ellipsizeForGrid("表达一下"))
        assertEquals("百度一下也不等…", ExpandedGridPolicy.ellipsizeForGrid("百度一下也不等于需要不低于需要"))
        assertEquals("abcdefgh", ExpandedGridPolicy.ellipsizeForGrid("abcdefgh"))
        assertEquals("abcdefg…", ExpandedGridPolicy.ellipsizeForGrid("abcdefghi"))
    }

    @Test fun firstRowStaysFoldedAndRestRowsUseUniformGap() {
        val d = 3.5f; val w = 360f * d; val single = 19.5f * d
        val firstRowCount = 4
        val g = refGeom(d, w, count = firstRowCount)
        val fr = g.firstRow
        val widths = FloatArray(30) { single }
        val gl = ExpandedGridPolicy.layoutGrid(widths, g)
        assertEquals(firstRowCount, gl.firstRowCount)
        assertEquals(30, gl.cells.size)
        // 1) 展开首行 = 折叠槽位逐像素不动，且首行槽间距统一为 19dp
        for (c in 0 until firstRowCount) {
            assertEquals(fr[c].left, gl.cells[c].left, 0.001f)
            assertEquals(fr[c].right, gl.cells[c].right, 0.001f)
            assertEquals(fr[c].top, gl.cells[c].top, 0.001f)
            if (c > 0) assertEquals(PreferenceRules.CAND_ROW_GAP_DP * d, gl.cells[c].left - gl.cells[c - 1].right, 0.01f)
        }
        // 2) 第二行起每行从首行文字左缘开始；同行相邻候选的间隔严格相等（19dp）
        val leftBase = fr[0].left
        for (i in firstRowCount until gl.cells.size) {
            val c = gl.cells[i]
            val prev = gl.cells[i - 1]
            if (c.top == prev.top) {
                assertEquals("同行候选间隔必须一致", g.gapPx, c.left - prev.right, 0.02f)
            } else {
                assertEquals("换行后从统一左基准开始", leftBase, c.left, 0.01f)
            }
        }
        // 3) 每行至少两个候选时，词间空白全部 == gapPx，不再跳到远处列锚点
        for (i in firstRowCount until gl.cells.size) {
            val c = gl.cells[i]
            val centerY = CandidateSpacing.candidateRowCenterYPx(d) + ((c.top - g.restTop) / g.cellH + 1f) * ExpandedGridPolicy.GRID_ROW_PITCH_DP * d
            assertEquals(centerY, c.centerY, 0.02f)
        }
        val anchor = CandidateSpacing.foldedBarChevronAnchor(w, d)
        for (c in gl.cells) {
            assertTrue(c.right <= anchor.dividerX + 0.01f)
            assertTrue(c.right <= anchor.chevronCx - 8f * d + 0.01f)
        }
    }

    @Test fun longWordsKeepUniformGapAndWrapInsteadOfJumpingAway() {
        val d = 3.5f; val w = 360f * d
        val g = refGeom(d, w)
        val fr = g.firstRow
        // 模拟截图：不同长度四字词/三字词混排；每个候选都必须完整且间距一致
        val widths = floatArrayOf(
            57f * d, 57f * d, 57f * d, 76f * d, 57f * d,
            76f * d, 57f * d, 57f * d, 76f * d, 57f * d, 76f * d, 57f * d, 57f * d, 76f * d, 57f * d, 57f * d
        )
        val gl = ExpandedGridPolicy.layoutGrid(widths, g)
        val baseline = fr[0].left
        for (i in fr.size until gl.cells.size) {
            val c = gl.cells[i]
            val prev = gl.cells[i - 1]
            assertTrue("词宽完整", c.width >= widths[i] - 0.01f)
            assertTrue("不越右侧安全线", c.right <= g.rightLimit + 0.01f)
            if (c.top == prev.top) {
                assertEquals("所有相邻词间距一致", g.gapPx, c.left - prev.right, 0.02f)
            } else {
                assertEquals("换行左基准一致", baseline, c.left, 0.01f)
                if (i > fr.size) assertTrue("上一行末词确实放不下当前词", prev.right + g.gapPx + widths[i] > g.rightLimit + 0.01f)
            }
            assertTrue("行内候选不重叠", c.left >= prev.right - 0.01f || c.top != prev.top)
        }
        // 横向实际间隔集合只能有首行各槽与后续 19dp 两种，且都等于 gapPx
        for (i in 1 until gl.cells.size) {
            val c = gl.cells[i]; val p = gl.cells[i - 1]
            if (c.top == p.top) assertEquals(g.gapPx, c.left - p.right, 0.02f)
        }
        // 纵向 pitch 恒定
        for (r in 1 until gl.rowCount) {
            val firstInRow = gl.cells.first { it.top == g.restTop + (r - 1) * g.cellH }
            assertEquals(g.restTop + (r - 1) * g.cellH + g.cellH / 2f, firstInRow.centerY, 0.01f)
        }
    }

    @Test fun compactPitchAndAdaptiveHeightStopBlankWhileClampedInsideKeyboard() {
        val d = 3.5f; val w = 360f * d
        val g = refGeom(d, w)
        assertEquals(ExpandedGridPolicy.GRID_ROW_PITCH_DP * d, g.cellH, 0.001f)
        val widths = FloatArray(40) { 19.5f * d }
        val gl = ExpandedGridPolicy.layoutGrid(widths, g)
        assertEquals(40, gl.cells.size)
        val restRows = gl.rowCount - 1
        val preferred = ExpandedGridPolicy.preferredPanelHeightPx(g, restRows, d)
        assertEquals(g.restTop + restRows * g.cellH + ExpandedGridPolicy.GRID_BOTTOM_PAD_DP * d, preferred, 0.01f)
        val available = 300f * d
        assertTrue("紧凑高度应低于键盘可用总高，消除大片纵向空白", preferred < available)
        assertEquals(preferred, preferred.coerceIn(CandidateSpacing.foldedBarHeightDp() * d, available), 0.01f)
        val wide = ExpandedGridPolicy.layoutGrid(FloatArray(40) { 76f * d }, g)
        val contentH = (wide.rowCount - 1) * g.cellH
        assertTrue(contentH > g.restViewportH)
        assertEquals(contentH - g.restViewportH, PanelLayoutPolicy.clampScroll(999999f, contentH, g.restViewportH), 0.01f)
        val anchor = CandidateSpacing.foldedBarChevronAnchor(w, d)
        val arrow = ExpandedGridPolicy.collapseRect(w, d, anchor)
        assertEquals(anchor.chevronRectLeft, arrow.left, 0.001f)
        assertEquals(anchor.chevronRectTop, arrow.top, 0.001f)
        assertEquals(anchor.chevronRectRight, arrow.right, 0.001f)
        assertEquals(anchor.chevronRectBottom, arrow.bottom, 0.001f)
    }

    @Test fun fallbackWithoutFirstRowAlsoUsesUniformGap() {
        val d = 3f; val w = 1080f
        val g = ExpandedGridPolicy.geom(w, 300f * d, 0f, CandidateSpacing.SIDE_PAD_DP, d, emptyList())
        val widths = floatArrayOf(76f * d, 57f * d, 76f * d, 57f * d, 57f * d, 95f * d, 57f * d)
        val gl = ExpandedGridPolicy.layoutGrid(widths, g)
        assertEquals(7, gl.cells.size)
        for (i in 1 until gl.cells.size) {
            val c = gl.cells[i]; val p = gl.cells[i - 1]
            if (c.top == p.top) assertEquals("无首行参考时同样等间隔", g.gapPx, c.left - p.right, 0.02f)
            else assertEquals(g.left, c.left, 0.01f)
            assertTrue(c.right <= g.rightLimit + 0.01f)
        }
    }
}
