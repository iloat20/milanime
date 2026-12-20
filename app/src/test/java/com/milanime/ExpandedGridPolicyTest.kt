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

    @Test fun firstRowStaysFoldedAndRestRowsMatchItsTextLeftAnchors() {
        val d = 3.5f; val w = 1256f; val single = 19.5f * d
        val g = refGeom(d, w)
        val fr = g.firstRow
        val widths = FloatArray(23) { single }
        val gl = ExpandedGridPolicy.layoutGrid(widths, g)
        assertEquals(5, gl.firstRowCount)
        assertEquals(5, gl.rowCount) // 23 -> 5+5+5+5+3
        // 1) 展开首行 = 折叠槽位（15dp 左移后）逐像素不动
        for (c in 0 until 5) {
            assertEquals(15f * d + c * (single + PreferenceRules.CAND_ROW_GAP_DP * d), gl.cells[c].left, 0.01f)
            assertEquals(fr[c].left, gl.cells[c].left, 0.001f)
            assertEquals(fr[c].right, gl.cells[c].right, 0.001f)
            assertEquals(fr[c].top, gl.cells[c].top, 0.001f)
            assertEquals(CandidateSpacing.candidateRowCenterYPx(d), gl.cells[c].centerY, 0.001f)
        }
        // 2) 第 2 行起每列文字左缘严格 == 首行对应列文字左缘
        for (r in 1 until gl.rowCount) {
            for (c in 0 until 5) {
                val idx = r * 5 + c
                if (idx >= gl.cells.size) continue
                val cell = gl.cells[idx]
                assertEquals("row${r + 1} col${c + 1} left", fr[c].left, cell.left, 0.001f)
                assertEquals("row${r + 1} col${c + 1} drawLeft", fr[c].left, cell.centerX - widths[idx] / 2f, 0.01f)
                // 3) 纵向紧凑 pitch=40dp
                assertEquals(CandidateSpacing.candidateRowCenterYPx(d) + r * ExpandedGridPolicy.GRID_ROW_PITCH_DP * d, cell.centerY, 0.01f)
            }
        }
        val anchor = CandidateSpacing.foldedBarChevronAnchor(w, d)
        for (c in gl.cells) {
            assertTrue(c.right <= anchor.dividerX + 0.01f)
            assertTrue(c.right <= anchor.chevronCx - 8f * d + 0.01f)
        }
        for (r in 1 until gl.rowCount) for (c in 1 until 5) {
            val idx = r * 5 + c
            if (idx < gl.cells.size) assertTrue(gl.cells[idx].left >= gl.cells[idx - 1].right - 0.01f)
        }
    }

    @Test fun longWordsAnchorAtFirstRowLeftAndSkipCoveredColumns() {
        val d = 3.5f; val w = 1256f
        val g = refGeom(d, w)
        val fr = g.firstRow
        val widths = floatArrayOf(
            19.5f * d, 19.5f * d, 19.5f * d, 19.5f * d, 19.5f * d,
            76f * d, 19.5f * d, 57f * d, 19.5f * d, 19.5f * d, 76f * d, 19.5f * d, 19.5f * d, 19.5f * d
        )
        val gl = ExpandedGridPolicy.layoutGrid(widths, g)
        val longCell = gl.cells[5]
        // 4字词左缘锚定首行第1列左缘（严格相等），宽 76dp 完整；它覆盖首行第1、2列锚点，下一候选跳到第3列锚点
        assertEquals(fr[0].left, longCell.left, 0.01f)
        assertEquals(fr[0].left, longCell.centerX - widths[5] / 2f, 0.01f)
        assertTrue(longCell.width >= widths[5] - 0.01f)
        val next = gl.cells[6]
        assertEquals("长词后候选保留 19dp 间隔并跳到首行第4列文字左缘", fr[3].left, next.left, 0.01f)
        assertTrue(next.left >= longCell.right - 0.01f)
        val three = gl.cells[7]
        assertTrue("3字词完整显示", three.width >= widths[7] - 0.01f)
        assertTrue(fr.any { kotlin.math.abs(it.left - three.left) < 0.02f })
        val anchor = CandidateSpacing.foldedBarChevronAnchor(w, d)
        for (i in gl.cells.indices) {
            val c = gl.cells[i]
            assertTrue("不越右侧安全线", c.right <= anchor.dividerX + 0.01f)
            assertTrue("不压箭头", c.right <= anchor.chevronCx - 8f * d + 0.01f)
            assertTrue("槽宽完整覆盖文字宽", c.width >= widths[i] - 0.01f)
            if (i > 5) assertTrue("后续行候选文字左缘都落在首行列锚点", fr.any { kotlin.math.abs(it.left - (c.centerX - widths[i] / 2f)) < 0.02f })
            if (i > 0 && c.top == gl.cells[i - 1].top) {
                assertTrue("同行不重叠", c.left >= gl.cells[i - 1].right - 0.01f)
                if (i > 5) assertTrue("同行候选保持 19dp 间隔", c.left >= gl.cells[i - 1].right + g.gapPx - 0.02f)
            }
        }
        // 长词命中矩形 = cell 矩形，覆盖完整文字宽
        assertTrue(longCell.width >= widths[5])
    }

    @Test fun compactPitchAndAdaptiveHeightStopBlankWhileClampedInsideKeyboard() {
        val d = 3.5f; val w = 1256f
        val g = refGeom(d, w)
        assertEquals(ExpandedGridPolicy.GRID_ROW_PITCH_DP * d, g.cellH, 0.001f)
        val widths = FloatArray(20) { 19.5f * d }
        val gl = ExpandedGridPolicy.layoutGrid(widths, g)
        assertEquals(4, gl.rowCount)
        val restRows = gl.rowCount - 1
        val preferred = ExpandedGridPolicy.preferredPanelHeightPx(g, restRows, d)
        assertEquals(g.restTop + restRows * g.cellH + ExpandedGridPolicy.GRID_BOTTOM_PAD_DP * d, preferred, 0.01f)
        val available = 300f * d
        assertTrue("4 行紧凑高度应远低于键盘可用总高，消除大片纵向空白", preferred < available * 0.75f)
        assertEquals(preferred, preferred.coerceIn(CandidateSpacing.foldedBarHeightDp() * d, available), 0.01f)
        // v0.9.101：默认 5 列网格下 40 个候选 = 8 行（首行 5 槽 + 后续 35 个按 5 列排 7 行）
        val many = ExpandedGridPolicy.layoutGrid(FloatArray(40) { 19.5f * d }, g)
        assertEquals(5, ExpandedGridPolicy.COLS)
        assertEquals(40, many.cells.size)
        assertEquals(8, many.rowCount)
        val contentH = (many.rowCount - 1) * g.cellH
        assertTrue(contentH > g.restViewportH)
        assertEquals(contentH - g.restViewportH, PanelLayoutPolicy.clampScroll(999999f, contentH, g.restViewportH), 0.01f)
        val anchor = CandidateSpacing.foldedBarChevronAnchor(w, d)
        val arrow = ExpandedGridPolicy.collapseRect(w, d, anchor)
        assertEquals(anchor.chevronRectLeft, arrow.left, 0.001f)
        assertEquals(anchor.chevronRectTop, arrow.top, 0.001f)
        assertEquals(anchor.chevronRectRight, arrow.right, 0.001f)
        assertEquals(anchor.chevronRectBottom, arrow.bottom, 0.001f)
    }

    @Test fun fourVisibleFirstRowColumnsDefineFourAnchorsForRestAndHitRectsMatch() {
        val d = 3f; val w = 1080f
        val g = refGeom(d, w, count = 4)
        val widths = floatArrayOf(
            19.5f * d, 19.5f * d, 19.5f * d, 19.5f * d,
            76f * d, 19.5f * d, 19.5f * d, 19.5f * d, 19.5f * d, 57f * d, 19.5f * d
        )
        val gl = ExpandedGridPolicy.layoutGrid(widths, g)
        assertEquals(4, gl.firstRowCount)
        val anchors = g.firstRow.map { it.left }
        for (i in 0 until 4) {
            assertEquals(g.firstRow[i].left, gl.cells[i].left, 0.001f)
            assertEquals(g.gridTop, gl.cells[i].top, 0.001f)
        }
        for (i in 4 until gl.cells.size) {
            val c = gl.cells[i]
            assertTrue(c.width >= widths[i] - 0.01f)
            assertTrue("后续候选文字左缘命中首行列锚点", anchors.any { kotlin.math.abs(it - c.left) < 0.02f })
            if (i > 4 && c.top == gl.cells[i - 1].top) assertTrue(c.left >= gl.cells[i - 1].right - 0.01f)
            assertTrue(c.left < c.centerX && c.centerX < c.right)
            assertTrue(c.top < c.centerY && c.centerY < c.bottom)
        }
    }

    @Test fun eightColumnFirstRowIsPreservedAndRestRowsUseAllEightAnchors() {
        // v0.9.93 截图场景：d 折叠行 8 个单字全部留在展开首行，第 2 行起按首行 8 个全部列锚点排布，铺满可用宽。
        val d = 3.5f; val w = 360f * d; val single = 19.5f * d
        val g = refGeom(d, w, count = 8)
        assertEquals(8, g.cols)
        val widths = FloatArray(30) { single }
        val gl = ExpandedGridPolicy.layoutGrid(widths, g)
        assertEquals(8, gl.firstRowCount)
        assertEquals(4, gl.rowCount) // 8 + 8 + 8 + 6
        val anchors = FloatArray(8) { g.firstRow[it].left }
        for (c in 0 until 8) {
            assertEquals(g.firstRow[c].left, gl.cells[c].left, 0.001f)
            assertEquals(g.firstRow[c].right, gl.cells[c].right, 0.001f)
            assertEquals(g.gridTop, gl.cells[c].top, 0.001f)
        }
        for (r in 1 until gl.rowCount) {
            for (c in 0 until 8) {
                val i = r * 8 + c
                if (i >= gl.cells.size) continue
                assertEquals("row${r + 1} col${c + 1} left", anchors[c], gl.cells[i].left, 0.001f)
                assertEquals(anchors[c], gl.cells[i].centerX - single / 2f, 0.01f)
            }
        }
        val anchor = CandidateSpacing.foldedBarChevronAnchor(w, d)
        assertTrue("首行第 8 列落在右半屏", anchors[7] > w / 2f)
        assertTrue("第 8 列右缘不越安全线", anchors[7] + single <= anchor.dividerX + 0.01f)
        for (i in gl.cells.indices) {
            val c = gl.cells[i]
            assertTrue(c.right <= anchor.dividerX + 0.01f)
            assertTrue(c.right <= anchor.chevronCx - 8f * d + 0.01f)
            assertTrue(c.width >= widths[i] - 0.01f)
            if (i > 0 && c.top == gl.cells[i - 1].top) assertTrue(c.left >= gl.cells[i - 1].right - 0.01f)
        }
    }
}
