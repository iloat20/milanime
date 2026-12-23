package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v0.9.94/v0.9.101：单字母/短拼音（d/s/n/a）候选从引擎首屏 24 行展开到 40 条后，
 * 折叠横滑与展开网格都能拿到完整候选池；展开首行固定、后续 8 列锚点对齐、紧凑 40dp pitch、
 * 面板高度内可滚动到最后一条单字。
 */
class SingleLetterExpansionV0994Test {

    private fun source(path: String): String =
        listOf(File(path), File("app/$path")).first { it.exists() }.readText()

    private fun refGeom(d: Float, w: Float, count: Int = 40): ExpandedGridPolicy.Geom {
        val leftBase = CandidateSpacing.PREEDIT_LEFT_DP * d
        val gap = PreferenceRules.CAND_ROW_GAP_DP * d
        val singleW = 19.5f * d
        val folded = CandidateSpacing.foldedFirstRowGeom(FloatArray(count) { singleW }, leftBase, gap, 8)
        val top = CandidateSpacing.candidateRowTopPx(d)
        val rowH = CandidateSpacing.CANDIDATE_ROW_DP * d
        val firstRef = folded.map { ExpandedGridPolicy.Cell(it.left, top, it.right, top + rowH) }
        return ExpandedGridPolicy.geom(w, 300f * d, top, CandidateSpacing.SIDE_PAD_DP, d, firstRef)
    }

    @Test fun fortySinglesFillFiveEightColumnRowsAndKeepFirstRowFixedAndAnchored() {
        for (d in listOf(2f, 3f, 3.5f)) {
            val w = 360f * d
            val g = refGeom(d, w, 40)
            assertEquals(8, g.cols)
            assertEquals(8, g.firstRow.size)
            val widths = FloatArray(40) { 19.5f * d }
            val gl = ExpandedGridPolicy.layoutGrid(widths, g)
            assertEquals(40, gl.cells.size)
            assertEquals(8, gl.firstRowCount)
            assertEquals(5, gl.rowCount) // 40 个单字按首行 8 列排：8×5，全部可达
            val firstLefts = FloatArray(8) { g.firstRow[it].left }
            for (c in 0 until 8) {
                val cell = gl.cells[c]
                assertEquals("d/n/s 展开首行第${c + 1}个原位不动(left)", firstLefts[c], cell.left, 0.001f)
                assertEquals("展开首行 top 不变", g.firstRow[c].top, cell.top, 0.001f)
                assertEquals("展开首行 centerY 不变", CandidateSpacing.candidateRowCenterYPx(d), cell.centerY, 0.001f)
            }
            for (r in 1 until gl.rowCount) {
                for (c in 0 until 8) {
                    val idx = r * 8 + c
                    val cell = gl.cells[idx]
                    assertEquals("第${r + 1}行第${c + 1}列文字左缘锚定首行对应列", firstLefts[c], cell.left, 0.001f)
                    assertEquals("紧凑 pitch=40dp", CandidateSpacing.candidateRowCenterYPx(d) + r * ExpandedGridPolicy.GRID_ROW_PITCH_DP * d,
                        cell.centerY, 0.01f)
                }
            }
            // 最后一个单字（第 5 行第 8 列）确实存在，不是被旧 24 上限截掉
            assertEquals(40, gl.cells.size)
            assertTrue(gl.cells[39].centerY > gl.cells[7].centerY + 3 * ExpandedGridPolicy.GRID_ROW_PITCH_DP * d)
        }
    }

    @Test fun fortySinglesScrollInsidePanelToLastCandidateWhileFirstRowStaysFixed() {
        for (d in listOf(3f, 3.5f)) {
            val w = 360f * d
            val foldedH = CandidateSpacing.foldedBarHeightPx(d)
            val keyboardH = KeyboardView.keyboardHeightPx(w, d, 1f, 4)
            val availableH = PanelLayoutPolicy.panelHeightPx(foldedH.toInt(), keyboardH.toInt()).toFloat()
            assertTrue("可用高度应容纳首行+多行", availableH > foldedH + 160f * d)
            val g = refGeom(d, w, 40).copy(
                gridTop = CandidateSpacing.candidateRowTopPx(d),
                firstRowBottom = CandidateSpacing.candidateRowTopPx(d) + CandidateSpacing.CANDIDATE_ROW_DP * d,
                restViewportH = availableH - (CandidateSpacing.candidateRowTopPx(d) + CandidateSpacing.CANDIDATE_ROW_DP * d),
                viewportH = availableH - CandidateSpacing.candidateRowTopPx(d)
            )
            val widths = FloatArray(40) { 19.5f * d }
            val gl = ExpandedGridPolicy.layoutGrid(widths, g)
            assertEquals(5, gl.rowCount)
            val contentH = (gl.rowCount - 1) * g.cellH
            val maxScroll = PanelLayoutPolicy.clampScroll(Float.MAX_VALUE, contentH, g.restViewportH)
            // v0.9.101：40 单字按既有 8 列首行几何为 8×5 行，在面板高度内可能无需滚动；仅超出时要求可滚动。
            if (contentH > g.restViewportH) {
                assertTrue("内容超出可视区时必须可滚动", maxScroll > 0f)
            } else {
                assertEquals("内容未超出可视区时不应出现多余滚动", 0f, maxScroll, 0f)
            }
            // 滚动到最底：最后一行最后一个单字中心仍在面板内、且位于首行固定层下方
            val last = gl.cells[39]
            val lastVisibleCenter = last.centerY - maxScroll
            assertTrue("最后单字滚动后可见：center=$lastVisibleCenter avail=$availableH", lastVisibleCenter in g.firstRowBottom..availableH)
            assertTrue("最后单字在第5行", last.top > gl.cells[8].top)
            // 首行固定层不参与 gridScrollY 平移：滚动前后坐标不变
            for (c in 0 until 8) {
                assertEquals("首行候选 y 不受滚动影响", CandidateSpacing.candidateRowCenterYPx(d), gl.cells[c].centerY, 0.01f)
            }
            // 源约束：绘制时首行单独画、仅 index>=firstCount 随 gridScrollY 平移；gridSlots 使用全部 candidates
            val bar = source("src/main/java/com/milanime/CandidateBar.kt")
            assertTrue(bar.contains("if (slot.kind != KIND_SELECT || slot.index >= firstCount) continue"))
            assertTrue(bar.contains("if (slot.kind != KIND_SELECT || slot.index < firstCount) continue"))
            assertTrue(bar.contains("canvas.translate(0f, -gridScrollY)"))
            val gridSlots = bar.substringAfter("private fun gridSlots()").substringBefore("private fun currentSlots()")
            assertTrue("gridSlots 必须用全部 candidates（无 24 等额外截断）", gridSlots.contains("val n = candidates.size") && gridSlots.contains("for (i in 0 until n)"))
        }
    }

    @Test fun sourceConstraintsLockFortyCapAndSingleLetterExpansion() {
        val ui = source("src/main/java/com/milanime/UiConstants.kt")
        assertTrue(ui.contains("const val MAX_CANDIDATES = 40"))
        val bar = source("src/main/java/com/milanime/CandidateBar.kt")
        assertTrue(bar.contains("const val MAX_CANDIDATES = CandidateUi.MAX_CANDIDATES"))
        val safe = source("src/main/java/com/milanime/SafeInputView.kt")
        assertTrue(safe.contains("candidates.take(CandidateUi.MAX_CANDIDATES)"))
        // Rust host: MAX 40 + 单字母展开调用引擎宿主 expand_initial_candidates
        val rust = source("../rust/src/engine.rs")
        val policy = source("../rust/src/engine_policy.rs")
        assertTrue(policy.contains("max_candidates: 40,"))
        assertTrue(policy.contains("const MAX_CANDIDATES: usize = PRODUCTION_POLICY.max_candidates;"))
        assertTrue(rust.contains("fn expand_single_letter_from_buf"))
        assertTrue(rust.contains("engine.session.expand_initial_candidates_limited(80)"))
        // vendor: 单字母 24 行上限仍存在，但展开不能只认恰好 24（宿主过滤后 d 只剩 22 也必须能展开）
        val dict = source("../rust/vendor/msime-engine/src/quanpin/dictionary.rs")
        assertTrue(dict.contains("INITIAL_CANDIDATE_LIMIT: usize = 24"))
        assertTrue(dict.contains("let limited_count"))
        assertTrue(dict.contains("limited_count == 0 || limited_count > INITIAL_CANDIDATE_LIMIT"))
        // v0.9.95：展开结果按首字母缓存（不随 commit/reset_cache 清空），同一组字状态重复快照不再展开
        assertTrue(dict.contains("expanded_initial_cache: HashMap<String, Vec<WordItem>>"))
        assertTrue(dict.contains("if let Some(cached) = self.expanded_initial_cache.get(code)"))
        assertTrue(dict.contains("self.expanded_initial_cache.insert(code.to_string(), rows.clone())"))
        assertTrue(rust.contains("expanded_initial: Option<String>"))
        assertTrue(rust.contains("if engine.expanded_initial.as_deref() == Some(pre)"))
        assertTrue(rust.contains("engine.expanded_initial = None"))
    }
}
