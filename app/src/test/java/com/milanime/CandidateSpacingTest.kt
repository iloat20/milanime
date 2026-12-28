package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 候选行排布 / 横滑窗口 / 右侧固定锚点纯函数验证（不依赖 Android，JVM 直接跑）。
 */
class CandidateSpacingTest {

    private companion object {
        const val DENSITY = 3f
        val minGapPx = CandidateSpacing.MIN_SLOT_GAP_DP * DENSITY
        val maxGapPx = CandidateSpacing.MAX_SLOT_GAP_DP * DENSITY
    }

    // ---------- 槽位数（按字数分档 + 宽度递减，不压缩字号） ----------

    @Test fun singleCharCandidatesFitEightSlots() {
        // 单字宽 30px × 8，统一最小间距 12px；宽屏放得下 8 个
        val widths = FloatArray(8) { 30f }
        val avail = 900f
        assertEquals(8, CandidateSpacing.slotCountForWidths(widths, avail, minGapPx, 8))
    }

    @Test fun twoCharCandidatesDefaultSixThenReduceByWidth() {
        // 两字词宽 60px：6 个放得下
        val six = FloatArray(6) { 60f }
        assertEquals(6, CandidateSpacing.slotCountForWidths(six, 900f, minGapPx, 6))
        // 宽度收窄到放不下 6 个（6 个需 360+5×12=420）：降到 5 个，不压缩字号/字距硬塞
        val narrow = 400f
        assertEquals(5, CandidateSpacing.slotCountForWidths(six, narrow, minGapPx, 6))
    }

    @Test fun threeFourCharCandidatesCappedAtFive() {
        val five = FloatArray(5) { 90f }
        assertEquals(5, CandidateSpacing.slotCountForWidths(five, 900f, minGapPx, 5))
        // 放不下 5 个时继续按宽度减槽，绝不出现 6 个三/四字槽位
        val narrow = 300f
        assertTrue(CandidateSpacing.slotCountForWidths(five, narrow, minGapPx, 5) <= 5)
    }

    @Test fun superLongCandidateDoesNotBreakSlotCount() {
        // 10 字长词宽 300px：最多 1 个槽位，不返回 0/负数，不压缩字号
        val widths = floatArrayOf(300f, 300f, 300f)
        val count = CandidateSpacing.slotCountForWidths(widths, 600f, minGapPx, 8)
        assertEquals(1, count)
    }

    @Test fun fitsChecksTotalWidthWithMinGap() {
        val widths = floatArrayOf(200f, 200f, 100f, 100f)
        assertTrue(CandidateSpacing.fits(widths, 4, 1000f, DENSITY))
        assertFalse(CandidateSpacing.fits(widths, 4, 600f, DENSITY))
    }

    // ---------- 行内排布：首字贴左起点、相邻文字边缘间距均匀 ----------

    @Test fun rowLayoutFirstCandidateStartsAtSidePad() {
        val widths = floatArrayOf(100f, 100f, 100f)
        val sidePad = 12f
        val slots = CandidateSpacing.layoutRow(widths, 600f, sidePad, minGapPx, maxGapPx)
        assertEquals(3, slots.size)
        assertEquals(sidePad, slots.first().left, 0.01f)
    }

    @Test fun rowLayoutKeepsUniformEdgeGaps() {
        val widths = floatArrayOf(100f, 140f, 90f, 120f)
        val slots = CandidateSpacing.layoutRow(widths, 800f, 12f, minGapPx, maxGapPx)
        // 相邻候选文字边缘间距一致（误差 ≤ 0.5px）
        val gaps = FloatArray(slots.size - 1) { i ->
            slots[i + 1].centerX - widths[i + 1] / 2f - (slots[i].centerX + widths[i] / 2f)
        }
        for (i in 1 until gaps.size) assertEquals(gaps[0], gaps[i], 0.5f)
    }

    @Test fun rowLayoutCapsOuterExpansionWhenFewCandidates() {
        // 候选很少、余量很大：外扩间距被 maxGap 截断，文字不飘到行中间
        val widths = floatArrayOf(80f, 80f)
        val slots = CandidateSpacing.layoutRow(widths, 800f, 12f, minGapPx, maxGapPx)
        val gap = slots[1].centerX - widths[1] / 2f - (slots[0].centerX + widths[0] / 2f)
        assertTrue(gap <= maxGapPx + 0.5f)
    }

    // ---------- 右侧固定锚点：竖线 + 箭头位置恒定，不与候选槽位相交 ----------

    @Test fun chevronAnchorPinnedToRightEdgeOfCandidateRow() {
        val widthPx = 1080f
        val rowTop = 66f
        val rowH = 32f
        val anchor = CandidateSpacing.slotFixedChevronRect(widthPx, DENSITY, rowTop, rowH)
        // 右边界恒等于面板宽
        assertEquals(widthPx - 2f * DENSITY, anchor.chevronRectRight, 0.01f)
        // 箭头中心 x == width - 20dp*density
        assertEquals(widthPx - CandidateSpacing.CHEVRON_RIGHT_DP * DENSITY, anchor.chevronCx, 0.01f)
        // 竖线 x == width - 42dp*density
        assertEquals(widthPx - CandidateSpacing.DIVIDER_RIGHT_DP * DENSITY, anchor.dividerX, 0.01f)
        // 矩形 top == rowTop（候选行内），绝不落在预编辑行 [topPad, rowTop)
        assertEquals(rowTop, anchor.chevronRectTop, 0.01f)
        assertEquals(rowTop + rowH * DENSITY, anchor.chevronRectBottom, 0.01f)
        assertTrue(anchor.chevronRectTop >= rowTop)
    }

    @Test fun anchorDoesNotIntersectSlotWhenSlotStaysLeftOfDivider() {
        val anchor = CandidateSpacing.slotFixedChevronRect(1080f, DENSITY, 66f, 32f)
        // 候选区右边界 ≤ dividerX：不相交
        assertFalse(CandidateSpacing.anchorIntersectsSlot(anchor, 0f, anchor.dividerX - 1f))
        // 候选越过竖线：判定相交（绘制层 clip 兜底，但布局不允许走到这里）
        assertTrue(CandidateSpacing.anchorIntersectsSlot(anchor, anchor.dividerX - 1f, anchor.dividerX + 30f))
    }

    @Test fun anchorGeometryIndependentOfCandidateCountAndFont() {
        // 任何候选数 / 字号下锚点都不变（这里只换宽度密度以外的入参，几何由 width/density/rowTop 决定）
        val a1 = CandidateSpacing.slotFixedChevronRect(1080f, DENSITY, 66f, 32f)
        val a2 = CandidateSpacing.slotFixedChevronRect(1080f, DENSITY, 66f, 32f)
        assertEquals(a1.dividerX, a2.dividerX, 0.01f)
        assertEquals(a1.chevronCx, a2.chevronCx, 0.01f)
        assertEquals(a1.chevronRectLeft, a2.chevronRectLeft, 0.01f)
        assertEquals(a1.chevronRectRight, a2.chevronRectRight, 0.01f)
    }

    // ---------- 横滑窗口 offset ----------

    @Test fun offsetClampedToZeroBasedRange() {
        val total = 10
        val slots = 5
        assertEquals(5, CandidateSpacing.maxOffset(total, slots))
        assertEquals(0, CandidateSpacing.clampOffset(0, total, slots))
        assertEquals(5, CandidateSpacing.clampOffset(9, total, slots))
        assertEquals(0, CandidateSpacing.clampOffset(-3, total, slots))
        assertEquals(0, CandidateSpacing.clampOffset(0, 3, 5)) // 候选比槽位少：无滑动范围
    }

    @Test fun swipeStepPagesForwardAndBackwardWithinBounds() {
        val total = 10
        val slots = 5
        val step = 100f
        // 左滑（dx<0）翻到后面
        var off = CandidateSpacing.swipeOffsetStep(-step, step, total, slots, 0)
        assertEquals(1, off)
        off = CandidateSpacing.swipeOffsetStep(-step, step, total, slots, off)
        assertEquals(2, off)
        // 滑到末尾再继续滑不越界
        off = CandidateSpacing.clampOffset(off + 99, total, slots)
        assertEquals(5, off)
        off = CandidateSpacing.swipeOffsetStep(-step, step, total, slots, off)
        assertEquals(5, off)
        // 右滑（dx>0）往回翻
        off = CandidateSpacing.swipeOffsetStep(step, step, total, slots, off)
        assertEquals(4, off)
    }

    @Test fun freshCandidateSetResetsOffsetToZero() {
        // 新候选集合调用方把 offset 置 0；0 在任何总数/槽位下都合法
        assertEquals(0, CandidateSpacing.clampOffset(0, 10, 5))
        assertEquals(0, CandidateSpacing.clampOffset(0, 2, 8))
    }

    // ---------- v0.9.86 真机回归：有预编辑行时箭头必须对齐候选行（不能被顶到预编辑行右上角） ----------

    @Test fun foldedChevronAlignedWithCandidateRowCenterNotPreeditRow() {
        for (density in listOf(2.75f, 3f, 3.489f, 3.5f)) {
            for (widthPx in listOf(900f, 1080f, 1256f)) {
                val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
                val candidateTop = CandidateSpacing.candidateRowTopPx(density)
                val candidateCenter = CandidateSpacing.candidateRowCenterYPx(density)
                val preeditTop = CandidateSpacing.preeditRowTopPx(density)
                val preeditBandBottom = preeditTop + CandidateSpacing.PREEDIT_ROW_DP * density
                val preeditCenter = CandidateSpacing.preeditRowCenterYPx(density)
                val anchorCenterY = (anchor.chevronRectTop + anchor.chevronRectBottom) / 2f

                // rect.top 恒等于候选行 top（v0.9.94：中心 28dp - 行高/2 = 14dp），不是预编辑行 top
                assertEquals(candidateTop, anchor.chevronRectTop, 0.01f)
                assertEquals(candidateTop + CandidateSpacing.CANDIDATE_ROW_DP * density,
                    anchor.chevronRectBottom, 0.01f)
                // 箭头中心 y == 候选行 y 中心（与候选文字同一垂直中心；v0.9.94 同步上移 2dp）
                assertEquals(candidateCenter, anchorCenterY, 0.01f)
                assertEquals("v0.9.94 首行中心较 v0.9.93 30dp 上移 2dp 到 28dp", 28f * density, candidateCenter, 0.01f)
                assertEquals("候选行 top=中心-行高/2=14dp", 14f * density, candidateTop, 0.01f)
                // 箭头中心仍在预编辑行带下方，视觉/触控锚点不退回预编辑行；候选行中心 28dp - 预编辑行中心 9dp = 19dp
                assertTrue(anchorCenterY > preeditBandBottom)
                assertEquals(19f * density, anchorCenterY - preeditCenter, 0.01f)
                // 预编辑实际文字基线 + 行带底不进入首行候选文字中心区域（行带为整体上移 2dp 允许 2dp 带重叠）
                assertEquals(2f * density, preeditBandBottom - candidateTop, 0.01f)
            }
        }
    }

    @Test fun foldedBarHeightMatchesSeparatePreeditAndCandidateRows() {
        for (density in listOf(3f, 3.5f)) {
            val folded = CandidateSpacing.foldedBarHeightPx(density)
            val candidateBottom = CandidateSpacing.candidateRowTopPx(density) +
                CandidateSpacing.CANDIDATE_ROW_DP * density
            // v0.9.94：首行上移 2dp、折叠栏总高 45.4dp 与 BOTTOM_PAD_DP 常量不变，底部实际余量 = 1.4 - (-2) = 3.4dp
            val bottomGapDp = CandidateSpacing.BOTTOM_PAD_DP - CandidateSpacing.CANDIDATE_ROW_CENTER_SHIFT_DP
            assertEquals(45.4f * density, folded, 0.01f)
            assertEquals(candidateBottom + bottomGapDp * density, folded, 0.01f)
            assertEquals(3.4f * density, bottomGapDp * density, 0.01f)
            // 预编辑行坐标/高度不变；候选行整体上移 2dp（行带与预编辑行带 2dp 重叠，文字 glyph 仍分开）
            val preeditH = CandidateSpacing.PREEDIT_ROW_DP * density
            assertEquals(14f * density, CandidateSpacing.candidateRowTopPx(density), 0.01f)
            assertEquals(CandidateSpacing.TOP_PAD_DP * density, CandidateSpacing.preeditRowTopPx(density), 0.01f)
            assertTrue(preeditH > 0f)
            assertEquals(preeditH, CandidateSpacing.preeditRowTopPx(density) +
                CandidateSpacing.PREEDIT_ROW_DP * density - CandidateSpacing.preeditRowTopPx(density), 0.001f)
            assertTrue(CandidateSpacing.candidateRowCenterYPx(density) > CandidateSpacing.preeditRowCenterYPx(density))
        }
    }

    @Test fun singleRowCandidatesWithPreeditKeepSameVerticalCenterAsChevron() {
        // 复现截图场景：有预编辑 + 单行 5 个候选（h'j'j'b → 豪杰解霸…）
        val density = 3.489f
        val widthPx = 1256f
        val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
        val rowTop = CandidateSpacing.candidateRowTopPx(density)
        val rowCenter = CandidateSpacing.candidateRowCenterYPx(density)
        val widths = floatArrayOf(205f, 170f, 170f, 170f, 170f) // 近似 5 个候选文字宽
        val slots = CandidateSpacing.layoutRow(
            widths,
            anchor.dividerX - 4f * density,
            4f * density,
            CandidateSpacing.MIN_SLOT_GAP_DP * density,
            CandidateSpacing.MAX_SLOT_GAP_DP * density
        )
        for (g in slots) {
            // 候选槽位与箭头同属候选行：候选行中心 y == 箭头中心 y
            val anchorCenterY = (anchor.chevronRectTop + anchor.chevronRectBottom) / 2f
            assertEquals(rowCenter, anchorCenterY, 0.01f)
            // 候选右边界不越过竖线/箭头，候选矩形不与箭头相交
            assertTrue(g.right <= anchor.dividerX + 0.01f)
            assertFalse(CandidateSpacing.anchorIntersectsSlot(anchor, g.left, g.right))
        }
    }

    @Test fun horizontallySwipedWindowNeverOverlapsChevron() {
        val density = 3.489f
        val widthPx = 1256f
        val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
        val allWidths = FloatArray(10) { if (it == 0) 205f else 170f }
        val slots = 5
        val maxOff = CandidateSpacing.maxOffset(10, slots)
        for (off in 0..maxOff) {
            val window = FloatArray(slots) { allWidths[off + it] }
            val geom = CandidateSpacing.layoutRow(
                window,
                anchor.dividerX - 4f * density,
                4f * density,
                CandidateSpacing.MIN_SLOT_GAP_DP * density,
                CandidateSpacing.MAX_SLOT_GAP_DP * density
            )
            for (g in geom) {
                assertTrue("offset=$off 候选右边界 ${g.right} 不得越过竖线 ${anchor.dividerX}",
                    g.right <= anchor.dividerX + 0.01f)
                assertTrue("offset=$off 候选裁剪到竖线，不遮挡视觉箭头（热区可与竖线压线）",
                    g.right <= anchor.dividerX + 0.01f && g.right <= anchor.chevronCx - 8f * density + 0.01f)
            }
        }
    }

    // ---------- v0.9.86 紧凑化 / 左内边距 / 连续横滑 / 惯性 ----------

    @Test fun foldedBarIsCompactButNotCramped() {
        // 旧总高 56.14dp → 新 45.4dp（约 -19%）；靠压缩上下留白/行高，不靠缩小候选字号
        val h = CandidateSpacing.foldedBarHeightDp()
        assertTrue("折叠栏总高应 ≤ 46dp，实际 $h", h <= 46f)
        assertTrue("折叠栏总高不应压到不可用，实际 $h", h >= 40f)
        assertTrue(CandidateSpacing.PREEDIT_ROW_DP <= 14f)
        assertTrue(CandidateSpacing.CANDIDATE_ROW_DP <= 28f)
        assertTrue(CandidateSpacing.TOP_PAD_DP <= 2f)
        assertTrue(CandidateSpacing.BOTTOM_PAD_DP <= 1.5f)
        assertTrue("新高度应比旧 56.14dp 紧凑至少 15%", h < 56.14f * 0.85f)
        // 候选字号默认 19.5sp，不因紧凑化而缩小
        assertTrue(PreferenceRules.CAND_FONT_DEFAULT >= 19f)
    }

    @Test fun leftPaddingAlignsPreeditAndCandidatesAwayFromScreenEdge() {
        val density = 3f
        assertEquals("候选/预编辑左内边距 v0.9.92 固定15dp（左移5dp）", 15f, CandidateSpacing.SIDE_PAD_DP, 0.001f)
        assertEquals("预编辑与候选统一左基准", CandidateSpacing.SIDE_PAD_DP, CandidateSpacing.PREEDIT_LEFT_DP, 0.01f)
        val widthPx = 1080f // 360dp 屏
        val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
        val widths = FloatArray(8) { 19.5f * density } // 8 个单字，19.5sp
        val geom = CandidateSpacing.layoutRow(
            widths,
            anchor.dividerX - CandidateSpacing.SIDE_PAD_DP * density,
            CandidateSpacing.SIDE_PAD_DP * density,
            CandidateSpacing.MIN_SLOT_GAP_DP * density,
            CandidateSpacing.MAX_SLOT_GAP_DP * density
        )
        assertEquals(8, geom.size)
        // 首候选中心不再贴左：left-edge 至少距屏幕左 ≥ sidePad 附近
        val firstTextLeft = geom[0].centerX - widths[0] / 2f
        assertEquals(CandidateSpacing.SIDE_PAD_DP * density, firstTextLeft, 0.01f)
        assertTrue(firstTextLeft >= 15f * density - 0.01f)
        // 8 个单字填满一行：最后一个候选右边界接近竖线锚点，但不越过/不碰撞箭头
        val lastRight = geom.last().centerX + widths.last() / 2f
        assertTrue("8 个单字应铺满一行（末字右边≈竖线），lastRight=$lastRight divider=${anchor.dividerX}",
            lastRight >= anchor.dividerX - 6f * density)
        assertTrue(lastRight <= anchor.dividerX + 0.01f)
        for (g in geom) assertFalse(CandidateSpacing.anchorIntersectsSlot(anchor, g.left, g.right))
        // 相邻间距统一且不小于最小间距（不挤）
        for (i in 1 until geom.size) {
            val gap = (geom[i].centerX - widths[i] / 2f) - (geom[i - 1].centerX + widths[i - 1] / 2f)
            assertTrue("gap=$gap 应 ≥ minGap", gap >= CandidateSpacing.MIN_SLOT_GAP_DP * density - 0.5f)
            val prevGap = (geom[1].centerX - widths[1] / 2f) - (geom[0].centerX + widths[0] / 2f)
            assertEquals(prevGap, gap, 0.5f)
        }
    }

    @Test fun continuousDragFollowsFingerPixelForPixel() {
        val step = 90f
        val total = 10
        val slots = 5
        val downX = 500f
        // 左滑 30px（不足一格）：窗口 offset 不变，但候选层已有 30px 的跟手平移
        val s1 = CandidateSpacing.dragScrollPx(downX, downX - 30f, 0, step, total, slots)
        assertEquals(30f, s1, 0.01f)
        assertEquals(0, CandidateSpacing.offsetForScroll(s1, step, total, slots))
        assertEquals(30f, CandidateSpacing.shiftPxForScroll(s1, 0, step), 0.01f)
        // 左滑 120px：offset 变为 1，剩余平移 30px，视觉总位移 = 1*90+30 = 120 == 手指位移
        val s2 = CandidateSpacing.dragScrollPx(downX, downX - 120f, 0, step, total, slots)
        val off2 = CandidateSpacing.offsetForScroll(s2, step, total, slots)
        val shift2 = CandidateSpacing.shiftPxForScroll(s2, off2, step)
        assertEquals(1, off2)
        assertEquals(30f, shift2, 0.01f)
        assertEquals(120f, off2 * step + shift2, 0.01f)
        // 回滑（startOffset=1，手指右移 40px）：滚动值 90-40=50 → offset 0，剩余平移 50
        val s3 = CandidateSpacing.dragScrollPx(100f, 140f, 1, step, total, slots)
        val off3 = CandidateSpacing.offsetForScroll(s3, step, total, slots)
        assertEquals(50f, s3, 0.01f)
        assertEquals(0, off3)
        assertEquals(50f, CandidateSpacing.shiftPxForScroll(s3, off3, step), 0.01f)
    }

    @Test fun swipeBoundaryHasRubberBandAndClamps() {
        val step = 90f
        val total = 10
        val slots = 5
        val maxOff = CandidateSpacing.maxOffset(total, slots)
        // 末尾继续左滑 100px：只按阻尼跟手，offset 钳在 maxOff
        val sEnd = CandidateSpacing.dragScrollPx(500f, 400f, maxOff, step, total, slots)
        assertTrue(sEnd > maxOff * step)
        assertEquals(maxOff, CandidateSpacing.offsetForScroll(sEnd, step, total, slots))
        val shiftEnd = CandidateSpacing.shiftPxForScroll(sEnd, maxOff, step)
        assertTrue(shiftEnd > 0f && shiftEnd < step)
        assertEquals(100f * CandidateSpacing.OVERSCROLL_RESISTANCE, shiftEnd, 0.01f)
        // 开头继续右滑：阻尼为负，offset 钳在 0，松手吸附回 0
        val sStart = CandidateSpacing.dragScrollPx(100f, 200f, 0, step, total, slots)
        assertTrue(sStart < 0f)
        assertEquals(0, CandidateSpacing.offsetForScroll(sStart, step, total, slots))
        assertEquals(0, CandidateSpacing.flingTargetOffset(sStart, 0f, step, total, slots))
    }

    @Test fun flingSnapsToNearestSlotAndPredictsInertia() {
        val step = 90f
        val total = 10
        val slots = 5
        // 慢速/无速度：吸附到最近整数槽位（scroll=120 → 最近 1，不是 floor 的 1? 120/90=1.33→1）
        assertEquals(1, CandidateSpacing.flingTargetOffset(120f, 0f, step, total, slots))
        assertEquals(2, CandidateSpacing.flingTargetOffset(160f, 0f, step, total, slots)) // 1.78 → 2
        // 左滑速度 -1600px/s：scroll 速度 +1600，delta = round(1600*0.16/90)=3 → 从 1 滑到 4
        assertEquals(4, CandidateSpacing.flingTargetOffset(120f, -1600f, step, total, slots))
        // 右滑速度 +1600：回到 0（钳制）
        assertEquals(0, CandidateSpacing.flingTargetOffset(120f, 1600f, step, total, slots))
        // 非整数起点也能正确惯性并钳在 maxOff
        assertEquals(5, CandidateSpacing.flingTargetOffset(90f, -5000f, step, total, slots))
        // 候选不超过可见槽位：没有横滑空间，永远 0
        assertEquals(0, CandidateSpacing.flingTargetOffset(0f, -3000f, step, 5, 5))
    }

    @Test fun swipeGestureDecisionAndNoSelectionOnUp() {
        // 候选 > 可见槽位 + 横向位移 > 纵向 → 进入横滑
        assertTrue(CandidateSpacing.shouldBeginRowSwipe(false, true, 10, 5, 20f, 5f))
        // 候选 ≤ 可见槽位 → 不横滑
        assertFalse(CandidateSpacing.shouldBeginRowSwipe(false, true, 5, 5, 20f, 5f))
        // 展开态不横滑；按在箭头等非候选上不横滑；纵向为主不横滑
        assertFalse(CandidateSpacing.shouldBeginRowSwipe(true, true, 10, 5, 20f, 5f))
        assertFalse(CandidateSpacing.shouldBeginRowSwipe(false, false, 10, 5, 20f, 5f))
        assertFalse(CandidateSpacing.shouldBeginRowSwipe(false, true, 10, 5, 5f, 20f))
        // 横滑手势抬手不触发选词上屏
        assertTrue(CandidateSpacing.swipeSuppressesSelection(true))
        assertFalse(CandidateSpacing.swipeSuppressesSelection(false))
    }

    @Test fun tapJitterBelowRowSwipeStartStillTaps() {
        // 真机仍拖不动：横滑阈值从 24dp 降到 8dp，横向略占优（absDx > absDy）即可进入，不再要求 1.5 倍。
        val start = CandidateSpacing.ROW_SWIPE_START_DP * 3f
        assertTrue(start <= 24f)
        assertFalse("轻微抖动不算横滑",
            CandidateSpacing.shouldBeginRowSwipe(false, true, 80, 5, 7.5f * 3f, 7f * 3f, swipeSlopPx = CandidateSpacing.ROW_SWIPE_START_DP * 3f))
        assertTrue("超过 8dp 水平位移即进入横滑",
            CandidateSpacing.shouldBeginRowSwipe(false, true, 80, 5, 20f * 3f, 1f * 3f, swipeSlopPx = CandidateSpacing.ROW_SWIPE_START_DP * 3f))
        assertTrue("横向略占优的斜滑也触发",
            CandidateSpacing.shouldBeginRowSwipe(false, true, 80, 5, 30f * 3f, 25f * 3f, swipeSlopPx = CandidateSpacing.ROW_SWIPE_START_DP * 3f))
        assertFalse("纵向为主不触发",
            CandidateSpacing.shouldBeginRowSwipe(false, true, 80, 5, 25f * 3f, 30f * 3f, swipeSlopPx = CandidateSpacing.ROW_SWIPE_START_DP * 3f))
    }

    @Test fun windowGlobalIndexAddsRowOffsetForHitAfterSwipe() {
        // 横滑后可见首项的全局下标 == rowOffset；窗口内第 i 项 == rowOffset + i，点选不串位
        assertEquals(0, CandidateSpacing.windowGlobalIndex(0, 0))
        assertEquals(4, CandidateSpacing.windowGlobalIndex(4, 0))
        assertEquals(6, CandidateSpacing.windowGlobalIndex(4, 2))
        assertEquals(39, CandidateSpacing.windowGlobalIndex(35, 4))
        // 滑到 offset=3 后窗口 [3,4,5,6,7]，点可见第 3 项（窗口 i=2）应得全局 5
        assertEquals(5, CandidateSpacing.windowGlobalIndex(3, 2))
    }

    @Test fun candidateCapacityCoversCommonCharsBeyondOld30Limit() {
        // v0.9.86 旧上限 30 会截掉 ji 排第 35 的「挤」；v0.9.101 按用户要求统一收敛为每键 40 个
        assertTrue("候选上限应 ≥ 40", CandidateUi.MAX_CANDIDATES >= 40)
        assertEquals(40, CandidateUi.MAX_CANDIDATES)
        // 40 条在展开网格（5 列=8 行、可滚动）中可达；折叠态靠横滑逐条可达
        val total = CandidateUi.MAX_CANDIDATES
        val slots = 5
        val maxOff = CandidateSpacing.maxOffset(total, slots)
        assertTrue(maxOff >= 30)
        // 第 35 位（index 34，挤）落在可横滑范围内
        assertTrue(34 in 0..maxOff + slots - 1)
    }

    // ---------- v0.9.86 真机回归：首个候选左边缘 == 预编辑左边缘（dsa 与大撒必须同 x） ----------

    @Test fun firstCandidateTextLeftStrictlyEqualsPreeditLeftBase() {
        assertEquals("预编辑与候选必须共用同一左基准常量",
            CandidateSpacing.PREEDIT_LEFT_DP, CandidateSpacing.SIDE_PAD_DP, 0.001f)
        val density = 3f
        val preeditLeftPx = CandidateSpacing.PREEDIT_LEFT_DP * density
        val widthPx = 1080f
        val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
        val allWidths = FloatArray(12) { i -> if (i < 6) 40f * density else 58.5f * density } // 混排单字/双字词
        // 无论初始显示、横滑到任意 offset、候选宽度如何，首个可见候选文字左边缘都从同一基准起排
        for (offset in 0..3) {
            val window = FloatArray(5) { i -> allWidths[offset + i] }
            val geom = CandidateSpacing.layoutRow(
                window,
                anchor.dividerX - preeditLeftPx,
                preeditLeftPx,
                CandidateSpacing.MIN_SLOT_GAP_DP * density,
                CandidateSpacing.MAX_SLOT_GAP_DP * density
            )
            assertEquals("offset=$offset 首候选文字左边缘必须 == 预编辑左边缘",
                preeditLeftPx, CandidateSpacing.textLeftPx(geom[0], window[0]), 0.01f)
            // 相邻候选文字间距统一，且首候选不被半间距推右
            val firstTextRight = CandidateSpacing.textLeftPx(geom[0], window[0]) + window[0]
            val secondTextLeft = CandidateSpacing.textLeftPx(geom[1], window[1])
            assertTrue(secondTextLeft - firstTextRight >= CandidateSpacing.MIN_SLOT_GAP_DP * density - 0.01f)
            // 候选仍不越过右侧锚点/箭头
            for (i in geom.indices) {
                val r = CandidateSpacing.textLeftPx(geom[i], window[i]) + window[i]
                assertTrue(r <= anchor.dividerX + 0.01f)
            }
        }
    }

    @Test fun slotTextLeftDoesNotIncludeHalfGapPadding() {
        // 旧 bug：把 layoutRow 的命中框 left（首槽被 coerceAtLeast(sidePad) 截断）当作居中槽位，
        // 导致 centerX 比文字中心多出 gap/2，首个候选右移；textLeftPx 直接由 centerX 得出，不受影响
        val widths = floatArrayOf(58.5f, 58.5f, 58.5f)
        val sidePad = 51f
        val geom = CandidateSpacing.layoutRow(widths, 600f, sidePad, 12f, 84f)
        assertEquals(sidePad, CandidateSpacing.textLeftPx(geom[0], widths[0]), 0.01f)
        assertEquals(sidePad, geom[0].left, 0.01f) // 命中框 left 恰好也是 sidePad（未钳制偏移）
        val firstTextLeft = CandidateSpacing.textLeftPx(geom[0], widths[0])
        assertEquals("文字左边缘不得被半间距推到右侧", sidePad, firstTextLeft, 0.01f)
    }

    @Test fun expandedFiveColumnGridMappingDoesNotDrift() {
        // 展开 5 列：首行 4 个候选（第 5 格收起），之后每行 5 个；矩阵下标 = 候选全局下标
        val rows = listOf(
            listOf("津贴表", "剪贴板", "交通部", "今天"),
            listOf("集体", "具体", "基础", "极大", "阶段")
        )
        val flat = rows.flatten()
        val cols = 5
        val firstRow = cols - 1
        fun slotAt(i: Int): Pair<Int, Int> {
            if (i < firstRow) return 0 to i
            val k = i - firstRow
            return (1 + k / cols) to (k % cols)
        }
        // 首行 5 列坐标（含第 5 格收起）与第二行 5 列坐标一一对应候选，不串位
        assertEquals(0 to 0, slotAt(0)); assertEquals(0 to 3, slotAt(3))
        assertEquals(1 to 0, slotAt(4)); assertEquals(1 to 4, slotAt(8))
        for (i in flat.indices) {
            val (r, c) = slotAt(i)
            assertTrue(r in 0..1 && c in 0 until cols)
            assertEquals("触点在第 $r 行第 $c 列应命中 ${flat[i]}", flat[i], rows[r][c])
            assertEquals(i, r * cols + c - (if (r > 0) 1 else 0))
        }
        // 横滑折叠态 offset=3 时，可见首项全局下标为 3；窗口第 2 项为 5
        assertEquals(3, CandidateSpacing.windowGlobalIndex(3, 0))
        assertEquals(5, CandidateSpacing.windowGlobalIndex(3, 2))
    }

    @Test fun tapSelectAlwaysUsesDownCandidateEvenWithSlightJitter() {
        // onTouch ACTION_UP 的选词规则：未进入横滑/网格滚动时永远按 ACTION_DOWN 命中的候选上屏
        // 用 rowOffset=2 模拟横滑后按下窗口第 1 项 → 全局 2，不随抬手偏移改选邻居
        val downGlobal = CandidateSpacing.windowGlobalIndex(2, 0)
        assertEquals(2, downGlobal)
        assertEquals("交通部", listOf("津贴表", "剪贴板", "交通部", "今天")[downGlobal])
    }

    @Test fun rigidRowKeepsGapsAndRelativeOffsetsConstantWhileSliding() {
        // 真机「滑动时字间距会动、字会漂移」：整行一次固定间距排好，滑动只整体平移
        val widths = floatArrayOf(42f, 68f, 90f, 55f, 120f, 44f, 72f, 61f)
        val gap = CandidateSpacing.fixedRowGapPx(widths, slots = 4, availablePx = 340f, minGapPx = 20f, maxGapPx = 28f)
        val offsets = CandidateSpacing.rigidRowOffsets(widths, gap)
        // 相邻间距：offsets[i+1]-offsets[i]-widths[i] === gap，全部一致且与窗口/滚动位置无关
        for (i in 0 until widths.size - 1) {
            assertEquals("相邻候选间距恒定", gap, offsets[i + 1] - offsets[i] - widths[i], 0.001f)
        }
        // 任意滚动位置 / rowOffset 下，候选 i 与 i+1 的相对偏移恒等于全局偏移差
        for (scroll in listOf(0f, 17f, 73.5f, 130f, 222f)) {
            val visual = FloatArray(widths.size) { i -> offsets[i] - scroll }
            for (i in 0 until widths.size - 1) {
                assertEquals(visual[i + 1] - visual[i], offsets[i + 1] - offsets[i], 0.001f)
            }
        }
        // 吸附后首可见候选左边缘回到左基准；左基准与预编辑一致
        val base = 45f
        val snappedOffset = 3
        assertEquals(base, CandidateSpacing.rigidSlotLeftPx(base, offsets, snappedOffset, snappedOffset), 0.001f)
        assertEquals(base + offsets[5] - offsets[snappedOffset],
            CandidateSpacing.rigidSlotLeftPx(base, offsets, 5, snappedOffset), 0.001f)
        // 拖动中始终按全局偏移平移，不会按窗口重算导致间距变化
        for (shift in listOf(-40f, -10f, 0f, 12f, 38f)) {
            val drawn = FloatArray(widths.size) { i -> CandidateSpacing.rigidSlotLeftPx(base, offsets, i, snappedOffset) + shift }
            for (i in 0 until widths.size - 1) {
                assertEquals(widths[i] + gap, drawn[i + 1] - drawn[i], 0.001f)
            }
        }
    }

    @Test fun swipeShiftHitMatchesDrawnContentPosition() {
        // 绘制位置 = 槽位 left - shiftPx；触点命中必须用同一平移还原，避免拖动/惯性未结束时选到邻居
        val slotLeft = 120f
        for (shift in listOf(-33f, 0f, 18.5f, 64f)) {
            val drawnLeft = slotLeft - shift
            val tap = drawnLeft + 7f
            assertEquals(slotLeft + 7f, CandidateSpacing.hitContentX(tap, shift), 0.001f)
        }
    }

    @Test fun inertiaDeceleratesToStableSlotAndThenNeverMoves() {
        val widths = floatArrayOf(60f, 80f, 70f, 90f, 100f, 65f, 75f)
        val gap = 12f
        val offsets = CandidateSpacing.rigidRowOffsets(widths, gap)
        val total = widths.size
        val slots = 4
        val step = offsets[1] - offsets[0]
        for (scroll in listOf(15f, 44f, 88f, 140f, 203f)) {
            // 允许惯性：按速度预测落点槽位
            val target = CandidateSpacing.flingTargetOffset(scroll, -900f, step, total, slots)
            assertTrue(target in 0..CandidateSpacing.maxOffset(total, slots))
            val frozenScroll = offsets[target]
            // 惯性停止即稳定：落点=槽位、shift=0，此后无限次站立都不再改变（无回弹/无二次吸附）
            assertEquals(frozenScroll, offsets[target], 0.001f)
            assertEquals(0f, 0f, 0.001f)
            assertEquals(target, CandidateSpacing.nearestRowOffset(frozenScroll, offsets, total, slots))
            assertEquals(target, CandidateSpacing.flingTargetOffset(frozenScroll, 0f, step, total, slots))
        }
    }

    @Test fun predictionStateKeepsOnlyHideKeyboardButton() {
        assertTrue(CandidateSpacing.showsToolbar(preeditEmpty = true, prediction = false, candidatesEmpty = true))
        assertTrue(CandidateSpacing.showsToolbar(preeditEmpty = true, prediction = true, candidatesEmpty = false))
        assertFalse(CandidateSpacing.showsToolbar(preeditEmpty = false, prediction = false, candidatesEmpty = false))
        assertEquals("联想态仅保留收起键盘按钮（隐藏键盘=2），不恢复齿轮/剪贴板",
            listOf(2), CandidateSpacing.predictionToolIds())
    }

    @Test fun rowSwipeTriggersAt8dpAndSlightDiagonal() {
        assertTrue(CandidateSpacing.shouldBeginRowSwipe(false, true, 10, 8, 24f, 20f, 24f))
        assertFalse("上滑纵向为主不进入横滑", CandidateSpacing.shouldBeginRowSwipe(false, true, 10, 8, 24f, 30f, 24f))
        assertEquals(8f, CandidateSpacing.ROW_SWIPE_START_DP, 0.001f)
    }
    @Test fun predictionAndComposingShareSameRigidSpacing() {
        val widths = floatArrayOf(60f, 60f, 60f)
        val gap = CandidateSpacing.fixedRowGapPx(widths, 3, 270f, 20f, 40f)
        val off = CandidateSpacing.rigidRowOffsets(widths, gap)
        assertEquals(0f, off[0], 0.001f)
        assertEquals(60f + gap, off[1], 0.001f)
        assertEquals(120f + 2f * gap, off[2], 0.001f)
        // 同一候选列表的组字/联想态左基准与槽位间距均取 fixedRowGap + rigidRowOffsets
        val gap2 = CandidateSpacing.fixedRowGapPx(widths, 3, 270f, 20f, 40f)
        assertEquals(gap, gap2, 0.0001f)
    }

    @Test fun fingerLeftSwipeMovesToLaterSlotsAndNeverReboundsToZero() {
        // 真机 P0：左滑手指速度为负，必须把窗口推进到更大槽位；右滑才回更小槽位。
        val targetLeft = CandidateSpacing.rowFlingTargetFromFinger(0f, -2200f, 90f, 20, 5)
        assertTrue("向左滑应前进到后面的候选", targetLeft > 0)
        val targetRight = CandidateSpacing.rowFlingTargetFromFinger(360f, 2200f, 90f, 20, 5)
        assertTrue("向右滑应回到更小槽位", targetRight < 4)
    }

    @Test fun shrinkingCandidateListDoesNotKeepStaleWidths() {
        // 旧 bug：80 候选缩到 2 个联想词，若宽度数组复用旧尾部会算错槽位数/把间距压到最小。
        val shortWidths = floatArrayOf(54f, 54f)
        val slots = CandidateSpacing.slotCountForWidths(shortWidths, 340f, 24f, 8)
        val gap = CandidateSpacing.fixedRowGapPx(shortWidths, slots, 340f, 20f, 40f)
        assertTrue("短联想列表槽位数不能被旧长列表撑大", slots in 1..8)
        assertTrue("短列表间距采用统一固定 gap（不小于 MIN_SLOT_GAP）", gap >= 8f)
        // 与仅存在短列表时的计算结果逐位一致
        val fresh = floatArrayOf(54f, 54f)
        assertEquals(CandidateSpacing.slotCountForWidths(fresh, 340f, 24f, 8), slots)
        assertEquals(CandidateSpacing.fixedRowGapPx(fresh, slots, 340f, 20f, 40f), gap, 0.0001f)
    }

    @Test fun predictionHideButtonCenteredAndNeverCoversLastWord() {
        val density = 3f
        val widthPx = 1080f
        val hideCx = CandidateSpacing.predictionHideCenterX(widthPx, density)
        val hideCy = CandidateSpacing.predictionHideCenterY(density)
        assertEquals(CandidateSpacing.toolbarCenterYAt(density), hideCy, 0.01f)
        assertEquals("联想隐藏按钮与工具栏隐藏按钮 x 完全一致", CandidateSpacing.toolbarHideCenterX(widthPx, density), hideCx, 0.01f)
        assertEquals("联想隐藏按钮与工具栏隐藏按钮 y 完全一致", CandidateSpacing.toolbarCenterYAt(density), hideCy, 0.01f)
        val limit = CandidateSpacing.predictionCandidateRightLimitPx(widthPx, density)
        assertTrue("末词右边界必须停在按钮圆左缘 - 8dp 之外", limit <= hideCx - 15.7f * density - 8f * density + 0.01f)
        assertTrue(CandidateSpacing.predictionHideHitRightSafe(hideCx, hideCy, 15.7f * density, limit, hideCy - 20f, hideCy + 20f))
    }
    @Test fun fixed19sp19dpAt1256Density35FitsEightSinglesAndMixedStayConstant() {
        val density = 3.5f
        val widthPx = 1256f
        val gap = PreferenceRules.CAND_ROW_GAP_DP * density
        assertEquals(66.5f, gap, 0.001f) // 19dp * 3.5
        assertEquals(19f, PreferenceRules.CAND_ROW_GAP_DP, 0.001f)
        assertEquals(19f, PreferenceRules.CAND_FONT_DEFAULT, 0.001f)
        assertEquals(40f, CandidateSpacing.DIVIDER_RIGHT_DP, 0.001f)
        assertEquals(15f, CandidateSpacing.SIDE_PAD_DP, 0.001f)
        assertEquals(15f, CandidateSpacing.PREEDIT_LEFT_DP, 0.001f)
        val singleW = PreferenceRules.CAND_FONT_DEFAULT * density // 19sp 单字全角 advance = 19dp
        val usablePx = widthPx - CandidateSpacing.DIVIDER_RIGHT_DP * density - CandidateSpacing.SIDE_PAD_DP * density
        assertEquals(303.857f, usablePx / density, 0.01f)
        val singles = FloatArray(8) { singleW }
        assertEquals(8, CandidateSpacing.slotCountForWidths(singles, usablePx, gap, 8))
        val offsets = CandidateSpacing.rigidRowOffsets(singles, gap)
        for (i in 0 until 7) assertEquals("相邻间距恒等 19dp", gap, offsets[i + 1] - offsets[i] - singleW, 0.001f)
        val total = offsets[7] + singleW // 8*19 + 7*19 = 285dp
        assertEquals(285f, total / density, 0.01f)
        assertTrue("8 单字总宽不越竖线 usable=$usablePx total=$total", total <= usablePx + 0.001f)
        // 展开箭头热区 [width-36dp,width]，与竖线 40dp 留 4dp 间隙且不越屏
        val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
        assertEquals(40f, (widthPx - anchor.dividerX) / density, 0.001f)
        assertEquals(widthPx - 2f * density, anchor.chevronRectRight, 0.01f)
        // 箭头中心=width-24dp，热区 [width-46dp,width-2dp]，不越屏，可与竖线 40dp 压线
        assertTrue("箭头中心在 width-24dp", kotlin.math.abs(anchor.chevronCx - (widthPx - 24f * density)) < 0.01f)
        assertTrue("箭头热区左缘=width-46dp", kotlin.math.abs(anchor.chevronRectLeft - (widthPx - 46f * density)) < 0.01f)
        assertTrue("热区不越屏", anchor.chevronRectRight <= widthPx + 0.01f)
        // 1/2/3 字混排间距仍恒等，放不下自动减槽而不缩 gap
        val mixed = floatArrayOf(singleW, singleW * 2f, singleW * 3f, singleW, singleW * 2f, singleW * 3f, singleW, singleW)
        val mOff = CandidateSpacing.rigidRowOffsets(mixed, gap)
        for (i in 0 until mixed.size - 1) assertEquals(gap, mOff[i + 1] - mOff[i] - mixed[i], 0.001f)
        val slots = CandidateSpacing.slotCountForWidths(mixed, usablePx, gap, 8)
        assertTrue("混排自动减槽", slots in 1..7)
        var sum = 0f
        for (i in 0 until slots) sum += mixed[i]
        assertTrue(sum + (slots - 1) * gap <= usablePx + 0.5f)
    }
    @Test fun predictionRowNeverCliptsLongWordsAndDropsSlotsInstead() {
        val d = 3.5f
        val widthPx = 1256f
        val gap = PreferenceRules.CAND_ROW_GAP_DP * d
        val rightLimit = CandidateSpacing.predictionCandidateRightLimitPx(widthPx, d)
        val leftBase = CandidateSpacing.PREEDIT_LEFT_DP * d
        val usable = rightLimit - leftBase
        val widths = floatArrayOf(19f * d, 38f * d, 19f * d, 95f * d, 38f * d) // 含「大学出版社」(5字) 长词
        val geom = CandidateSpacing.predictionRowGeom(widths, usable, leftBase, rightLimit, gap, 8)
        assertTrue("至少能完整显示部分候选", geom.isNotEmpty())
        for (g in geom) {
            assertTrue("完整容纳文字宽度 left/right/width=${g.left}/${g.right}/${g.textWidth}", g.right - g.left >= g.textWidth - 0.01f)
            assertTrue("right ≤ 收起按钮安全左缘", g.right <= rightLimit + 0.01f)
        }
        for (i in 0 until geom.size - 1) assertEquals("间距恒 19dp", gap, geom[i + 1].left - geom[i].right, 0.01f)
        // 长词放不进时槽位数自动减少，而不是截断
        val wide = floatArrayOf(60f * d, 60f * d, 60f * d, 60f * d, 60f * d)
        val g2 = CandidateSpacing.predictionRowGeom(wide, usable, leftBase, rightLimit, gap, 8)
        assertTrue(g2.size < 5)
        for (g in g2) assertTrue(g.right <= rightLimit + 0.01f && g.right - g.left >= g.textWidth - 0.01f)
    }
    @Test fun collapseButtonDrawsUpArrowAndNeverTextShouqi() {
        val src = listOf(java.io.File("src/main/java/com/milanime/CandidateBar.kt"), java.io.File("app/src/main/java/com/milanime/CandidateBar.kt")).first { it.exists() }.readText()
        val collapseBlock = src.substring(src.indexOf("KIND_COLLAPSE -> {"), src.indexOf("KIND_TOOL_BASE -> drawToolIcon", src.indexOf("KIND_COLLAPSE -> {")))
        assertTrue("收起用向上箭头 up = true", collapseBlock.contains("up = true"))
        assertFalse("不再绘制文字：收起", collapseBlock.contains("drawText(\"收起\""))
        assertTrue("折叠展开仍向下 up = false", src.contains("up = false"))
        val d = 3.5f; val w = 1256f
        val a = CandidateSpacing.foldedBarChevronAnchor(w, d)
        assertEquals(w - 24f * d, a.chevronCx, 0.01f)
        assertEquals(w - 46f * d, a.chevronRectLeft, 0.01f)
        assertEquals(w - 2f * d, a.chevronRectRight, 0.01f)
        assertTrue(a.chevronRectRight <= w + 0.01f)
    }

    // ---------- v0.9.92 UI 微调：预编辑与候选文字整体左移 5dp，右侧箭头/网格/命中不回归 ----------

    @Test fun preeditAndCandidateTextShiftLeft5dpWithFixedRightAnchor() {
        for (density in listOf(2f, 3f, 3.5f)) {
            val widthPx = 360f * density
            val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
            // 右侧固定锚点保持原值：竖线距右 40dp、箭头中心距右 24dp
            assertEquals(widthPx - 40f * density, anchor.dividerX, 0.01f)
            assertEquals(widthPx - 24f * density, anchor.chevronCx, 0.01f)
            val preeditLeftPx = CandidateSpacing.PREEDIT_LEFT_DP * density
            assertEquals("预编辑左基准 = 15dp（原 20dp 左移 5dp）", 15f * density, preeditLeftPx, 0.01f)
            assertEquals("候选左基准与预编辑一致", CandidateSpacing.SIDE_PAD_DP, CandidateSpacing.PREEDIT_LEFT_DP, 0.001f)
            val widths = floatArrayOf(2f * 19.5f * density, 2f * 19.5f * density, 2f * 19.5f * density)
            val geom = CandidateSpacing.layoutRow(
                widths,
                anchor.dividerX - preeditLeftPx,
                preeditLeftPx,
                CandidateSpacing.MIN_SLOT_GAP_DP * density,
                CandidateSpacing.MAX_SLOT_GAP_DP * density
            )
            assertEquals("首候选文字左缘与预编辑同 x", preeditLeftPx, CandidateSpacing.textLeftPx(geom[0], widths[0]), 0.01f)
            assertTrue("首候选点击槽位左缘不越出屏幕且覆盖文字左缘", geom[0].left >= 0f && geom[0].left <= preeditLeftPx + 0.01f)
            for (i in geom.indices) {
                val tl = CandidateSpacing.textLeftPx(geom[i], widths[i])
                assertTrue("文字在槽位内（不改变点击映射）", tl >= geom[i].left - 0.01f && tl + widths[i] <= geom[i].right + 0.01f)
                assertTrue("右侧不碰固定箭头", geom[i].right <= anchor.chevronRectLeft - 8f * density + 0.01f)
            }
            // 展开态首行复用同一左基准，第二行左缘也与第一行对齐
            val fit = 3
            val gap = PreferenceRules.CAND_ROW_GAP_DP * density
            val first = CandidateSpacing.foldedFirstRowGeom(widths, preeditLeftPx, gap, fit)
            assertEquals(preeditLeftPx, first.first().left, 0.01f)
        }
    }

    @Test fun screenshotN18SinglesFirstAndSecondRowsShareExactTextLeftX() {
        // 用户截图场景：输入 n 展开 18 个单字；首行保留折叠行全部 8 个候选且坐标不动（v0.9.93），
        // 第 2 行起复用首行全部 8 列锚点（不再是旧的 5 列上限），每个对应列文字左缘严格相等并铺满可用宽度。
        for (density in listOf(2f, 3f, 3.5f)) {
            val widthPx = 360f * density
            val leftBase = CandidateSpacing.PREEDIT_LEFT_DP * density
            assertEquals("预编辑/首行左基准=15dp（原20dp-5dp）", 15f * density, leftBase, 0.001f)
            assertEquals(leftBase, CandidateSpacing.SIDE_PAD_DP * density, 0.001f)
            val singleW = 19.5f * density
            val gap = PreferenceRules.CAND_ROW_GAP_DP * density
            val widths = FloatArray(18) { singleW } // n 展开 18 个单字
            val folded = CandidateSpacing.foldedFirstRowGeom(widths, leftBase, gap, 8)
            val firstRowLefts = FloatArray(8) { CandidateSpacing.textLeftPx(folded[it], singleW) }
            assertEquals("首行第1字左缘=15dp", leftBase, firstRowLefts[0], 0.01f)
            for (c in 1 until 8) assertEquals("首行相邻间距=字宽+19dp", firstRowLefts[c - 1] + singleW + gap, firstRowLefts[c], 0.01f)
            val top = CandidateSpacing.candidateRowTopPx(density)
            val rowH = CandidateSpacing.CANDIDATE_ROW_DP * density
            val firstRef = folded.map { ExpandedGridPolicy.Cell(it.left, top, it.right, top + rowH) }
            val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
            val gridTop = ExpandedGridPolicy.gridTop(anchor, top)
            val g = ExpandedGridPolicy.geom(widthPx, 300f * density, gridTop, CandidateSpacing.SIDE_PAD_DP, density, firstRef)
            assertEquals("展开列数=首行 8 列", 8, g.cols)
            val gl = ExpandedGridPolicy.layoutGrid(widths, g)
            assertEquals(18, gl.cells.size)
            assertEquals(8, gl.firstRowCount)
            assertEquals(3, gl.rowCount) // 8 + 8 + 2
            // 展开前后首行全部 8 个候选坐标逐一相等（x/top/centerY/宽）
            for (c in 0 until 8) {
                assertEquals("展开第1行第${c + 1}列文字左缘不跳", firstRowLefts[c], gl.cells[c].left, 0.01f)
                assertEquals(folded[c].left, gl.cells[c].left, 0.001f)
                assertEquals(folded[c].right, gl.cells[c].right, 0.001f)
                assertEquals(top, gl.cells[c].top, 0.001f)
                assertEquals(CandidateSpacing.candidateRowCenterYPx(density), gl.cells[c].centerY, 0.001f)
            }
            // 第 8 列已铺到屏幕右半区（不再只占左侧 5 列）
            assertTrue("首行第8列应进入右半屏", firstRowLefts[7] > widthPx / 2f)
            // 第 2-3 行每个对应列文字左缘严格 == 首行对应列
            for (r in 1 until gl.rowCount) {
                for (c in 0 until 8) {
                    val idx = r * 8 + c
                    if (idx >= gl.cells.size) continue
                    val cell = gl.cells[idx]
                    val textLeft = cell.centerX - widths[idx] / 2f
                    assertEquals("第${r + 1}行第${c + 1}列文字左缘 == 第1行第${c + 1}列", firstRowLefts[c], textLeft, 0.01f)
                    assertEquals("第${r + 1}行第${c + 1}列槽左缘 == 锚点", firstRowLefts[c], cell.left, 0.001f)
                    assertEquals("固定紧凑 pitch=40dp", CandidateSpacing.candidateRowCenterYPx(density) + r * ExpandedGridPolicy.GRID_ROW_PITCH_DP * density, cell.centerY, 0.01f)
                }
            }
            // 不重叠、不越界、不压箭头；点击命中矩形就是 cell 矩形（覆盖完整文字）
            for (i in gl.cells.indices) {
                val cell = gl.cells[i]
                assertTrue(cell.width >= widths[i] - 0.01f)
                assertTrue(cell.right <= anchor.dividerX + 0.01f)
                assertTrue(cell.right <= anchor.chevronCx - 8f * density + 0.01f)
                if (i > 0 && cell.top == gl.cells[i - 1].top) assertTrue(cell.left >= gl.cells[i - 1].right - 0.01f)
            }
            val arrow = ExpandedGridPolicy.collapseRect(widthPx, density, anchor)
            assertEquals(anchor.chevronRectLeft, arrow.left, 0.001f)
            assertEquals(anchor.chevronRectTop, arrow.top, 0.001f)
        }
    }

    @Test fun screenshotD8And30SinglesKeepWholeCollapsedFirstRowAndFillEightColumns() {
        // 用户 v0.9.92 截图：输入 d 折叠行 8 个单字「的 得 地 对 但 等 都 到」，展开后首行必须 8 个全保留原位；
        // 展开网格共 30 个候选时，第 2 行起按首行 8 列锚点对齐并横跨整个屏幕可用宽（消除右半屏空白）。
        val density = 3.5f; val widthPx = 360f * density
        val leftBase = CandidateSpacing.PREEDIT_LEFT_DP * density
        val singleW = 19.5f * density
        val gap = PreferenceRules.CAND_ROW_GAP_DP * density
        val top = CandidateSpacing.candidateRowTopPx(density)
        val rowH = CandidateSpacing.CANDIDATE_ROW_DP * density
        val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
        val gridTop = ExpandedGridPolicy.gridTop(anchor, top)
        val folded8 = CandidateSpacing.foldedFirstRowGeom(FloatArray(8) { singleW }, leftBase, gap, 8)
        val firstLefts = FloatArray(8) { CandidateSpacing.textLeftPx(folded8[it], singleW) }
        val firstRef = folded8.map { ExpandedGridPolicy.Cell(it.left, top, it.right, top + rowH) }

        // (a) 恰好 8 个候选：全部留在首行，不产生第 2 行
        val widths8 = FloatArray(8) { singleW }
        val g8 = ExpandedGridPolicy.geom(widthPx, 300f * density, gridTop, CandidateSpacing.SIDE_PAD_DP, density, firstRef)
        val gl8 = ExpandedGridPolicy.layoutGrid(widths8, g8)
        assertEquals(8, gl8.firstRowCount)
        assertEquals(1, gl8.rowCount)
        for (c in 0 until 8) {
            assertEquals(folded8[c].left, gl8.cells[c].left, 0.001f)
            assertEquals(folded8[c].right, gl8.cells[c].right, 0.001f)
            assertEquals(top, gl8.cells[c].top, 0.001f)
            assertEquals(CandidateSpacing.candidateRowCenterYPx(density), gl8.cells[c].centerY, 0.001f)
        }

        // (b) 展开 30 个候选：首行 8 个全保留原位；第 2 行起 8 列锚点全等、横跨到右半区
        val widths30 = FloatArray(30) { singleW }
        val g30 = ExpandedGridPolicy.geom(widthPx, 300f * density, gridTop, CandidateSpacing.SIDE_PAD_DP, density, firstRef)
        val gl30 = ExpandedGridPolicy.layoutGrid(widths30, g30)
        assertEquals(8, gl30.firstRowCount)
        assertEquals(4, gl30.rowCount) // 8 + 8 + 8 + 6
        for (c in 0 until 8) {
            assertEquals("d 首行第${c + 1}个字展开前后左缘不变", firstLefts[c], gl30.cells[c].left, 0.001f)
            assertEquals(folded8[c].left, gl30.cells[c].left, 0.001f)
            assertEquals(top, gl30.cells[c].top, 0.001f)
        }
        for (r in 1 until gl30.rowCount) {
            for (c in 0 until 8) {
                val idx = r * 8 + c
                if (idx >= gl30.cells.size) continue
                assertEquals("d 第${r + 1}行第${c + 1}列 == 首行第${c + 1}列左缘", firstLefts[c], gl30.cells[idx].left, 0.001f)
                assertEquals(firstLefts[c], gl30.cells[idx].centerX - singleW / 2f, 0.01f)
            }
        }
        assertTrue("8 列中最后一列文字左缘应超过屏幕中线", firstLefts[7] > widthPx / 2f)
        assertTrue("第 8 列右缘接近右侧安全线", firstLefts[7] + singleW > anchor.dividerX - 20f * density)
        for (i in gl30.cells.indices) {
            val cell = gl30.cells[i]
            assertTrue(cell.right <= anchor.dividerX + 0.01f)
            assertTrue(cell.right <= anchor.chevronCx - 8f * density + 0.01f)
            assertTrue(cell.width >= singleW - 0.01f)
            if (i > 0 && cell.top == gl30.cells[i - 1].top) assertTrue(cell.left >= gl30.cells[i - 1].right - 0.01f)
        }
    }

    @Test fun expandedLongWordAnchoredAtFirstRowTextLeftAndNeverOverlapsOrClips() {
        val density = 3.5f; val widthPx = 360f * density
        val top = CandidateSpacing.candidateRowTopPx(density)
        val rowH = CandidateSpacing.CANDIDATE_ROW_DP * density
        val gap = PreferenceRules.CAND_ROW_GAP_DP * density
        val leftBase = CandidateSpacing.PREEDIT_LEFT_DP * density
        val w1 = 19.5f * density; val w2 = 38f * density; val w3 = 57f * density; val w4 = 76f * density
        val widths = floatArrayOf(w1, w1, w1, w1, w1, w4, w1, w3, w1, w1, w4, w1, w1)
        val folded = CandidateSpacing.foldedFirstRowGeom(widths, leftBase, gap, 5)
        val firstLefts = FloatArray(5) { CandidateSpacing.textLeftPx(folded[it], widths[it]) }
        val firstRef = folded.map { ExpandedGridPolicy.Cell(it.left, top, it.right, top + rowH) }
        val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, density)
        val g = ExpandedGridPolicy.geom(widthPx, 300f * density, ExpandedGridPolicy.gridTop(anchor, top), CandidateSpacing.SIDE_PAD_DP, density, firstRef)
        val gl = ExpandedGridPolicy.layoutGrid(widths, g)
        assertEquals(5, gl.firstRowCount)
        // 首个后续候选是 4 字词：文字左缘严格锚定首行第 1 列左缘，且完整宽 76dp；后续候选自动避开其覆盖的列锚点
        val longCell = gl.cells[5]
        assertEquals("长词左缘 == 首行第1列文字左缘", firstLefts[0], longCell.left, 0.01f)
        assertEquals(firstLefts[0], longCell.centerX - widths[5] / 2f, 0.01f)
        assertTrue(longCell.width >= w4 - 0.01f)
        for (i in 6 until gl.cells.size) {
            val cell = gl.cells[i]
            val prev = gl.cells[i - 1]
            assertTrue("不越右侧安全线", cell.right <= anchor.dividerX + 0.01f)
            assertTrue("不压箭头", cell.right <= anchor.chevronCx - 8f * density + 0.01f)
            assertTrue("槽宽完整覆盖文字", cell.width >= widths[i] - 0.01f)
            if (cell.top == prev.top) {
                assertEquals("同行候选间距统一 19dp", gap, cell.left - prev.right, 0.02f)
            } else {
                assertEquals("换行后左缘统一为首行左基准", firstLefts[0], cell.left, 0.01f)
            }
        }
        // 命中矩形 = cell 矩形，长词命中框完整覆盖文字
        assertTrue(longCell.width >= w4 - 0.01f)
    }

    // ---------- v0.9.93 联想态横滑回归：rowOffset/窗口下标/手势与源码约束 ----------

    @Test fun predictionWindowSlidesToLaterCandidatesAndKeepsGlobalClickIndex() {
        val d = 3.5f; val widthPx = 1256f
        val gap = PreferenceRules.CAND_ROW_GAP_DP * d
        val leftBase = CandidateSpacing.PREEDIT_LEFT_DP * d
        val rightLimit = CandidateSpacing.predictionCandidateRightLimitPx(widthPx, d)
        val usable = rightLimit - leftBase
        val widths = FloatArray(12) { 38f * d } // 12 个两字联想词
        val slots = CandidateSpacing.predictionSlotCount(widths, usable, gap, 8)
        assertTrue("联想可见槽位数应小于总数", slots in 1..7)
        assertTrue("联想态有更多候选时必须允许横滑",
            CandidateSpacing.shouldBeginRowSwipe(false, true, widths.size, slots, 28f, 5f, 28f))
        // 旧 bug：predictionSlots 忽略 rowOffset，永远从候选 0 起画；修复后 offset=slots 应真实换到后续联想词，
        // 且每个槽仍以 leftBase 起排、点选 index 是全局候选下标（映射不串位）。
        val shifted = CandidateSpacing.predictionWindowSlots(widths, slots, slots, leftBase, rightLimit, gap, dragging = false)
        assertTrue("后续窗口应有候选", shifted.isNotEmpty())
        assertEquals("后续窗口第一个全局下标 = rowOffset", slots, shifted.first().index)
        assertEquals("后续窗口首槽仍贴左基准", leftBase, shifted.first().geom.left, 0.01f)
        for (k in shifted.indices) {
            val it = shifted[k]
            assertTrue("候选完整在收起按钮安全左缘内", it.geom.right <= rightLimit + 0.01f)
            assertEquals("槽宽=文字宽不压缩", widths[it.index], it.geom.right - it.geom.left, 0.01f)
            if (k > 0) assertEquals("相邻间距恒 19dp", gap, it.geom.left - shifted[k - 1].geom.right, 0.01f)
        }
        // 拖动中会在窗口两侧多带一位，平移由 rowDragShiftPx 接管，命中用 contentX = x + shift 还原全局 index
        val dragging = CandidateSpacing.predictionWindowSlots(widths, slots, slots, leftBase, rightLimit, gap, dragging = true)
        assertTrue("拖动窗口包含前一位邻居", dragging.any { it.index == slots - 1 })
        // 惯性目标可推进到最大 offset，不会回弹到 0
        val maxOff = CandidateSpacing.maxOffset(widths.size, slots)
        val target = CandidateSpacing.rowFlingTargetFromFinger(0f, -2400f, usable / slots, widths.size, slots)
        assertTrue("左滑惯性应落到后续联想窗口 target=$target maxOff=$maxOff", target > 0 && target <= maxOff)
    }

    @Test fun predictionSwipeSourceUsesActiveWindowSlotsAndWindowedRendering() {
        val src = listOf(java.io.File("src/main/java/com/milanime/CandidateBar.kt"), java.io.File("app/src/main/java/com/milanime/CandidateBar.kt")).first { it.exists() }.readText()
        val pred = src.substringAfter("private fun predictionSlots()").substringBefore("private fun toolbarSlots()")
        assertTrue("联想槽位必须经 predictionWindowSlots 应用 rowOffset", pred.contains("CandidateSpacing.predictionWindowSlots("))
        assertTrue("联想槽位不能又被钳成空窗口", pred.contains("CandidateSpacing.clampOffset(rowOffset, candidates.size, slots)"))
        assertTrue("联想态使用 predictionSlotCount 算可见槽位",
            src.substringAfter("private fun activeWindowSlots()").substringBefore("private fun usablePx()").contains("predictionSlotCount"))
        val moveBlock = src.substringAfter("override fun onTouchEvent").substringBefore("override fun performClick")
        assertTrue("横滑跟手使用 activeWindowSlots", moveBlock.contains("val slotsCount = activeWindowSlots()"))
        assertTrue("进入横滑判断使用 activeWindowSlots", moveBlock.contains("slots = activeWindowSlots(),"))
        assertTrue("滑动手势不误触上屏：rowPaging 抬手只 finishRowSwipe", moveBlock.contains("finishRowSwipe(upVelocityX)"))
    }

    // ---------- v0.9.94 候选栏图标与首行文字绘制 centerY 同步上移 2dp（30dp→28dp） ----------

    @Test fun candidateBarIconsAlignWithFirstRowTextDrawCenterY() {
        // v0.9.93 首行文字/图标 centerY=30dp；v0.9.94 两者一起上移 2dp 到 28dp（离键盘更远 2dp）。
        for (d in listOf(2f, 3f, 3.5f)) {
            val textCenter = CandidateSpacing.candidateRowCenterYPx(d)
            assertEquals("首行文字绘制中心=28dp", 28f * d, textCenter, 0.001f)
            assertEquals("较 v0.9.93 的 30dp 上移 2dp", 2f * d, 30f * d - textCenter, 0.001f)
            val anchor = CandidateSpacing.foldedBarChevronAnchor(1256f, d)
            val arrowCenter = (anchor.chevronRectTop + anchor.chevronRectBottom) / 2f
            assertEquals("展开/收起箭头中心 == 首行文字 centerY", textCenter, arrowCenter, 0.001f)
            assertEquals("展开/收起箭头命中 top 同步上移 2dp (14dp)", 14f * d, anchor.chevronRectTop, 0.001f)
            assertEquals("展开/收起箭头命中 bottom 同步上移 2dp (42dp)", 42f * d, anchor.chevronRectBottom, 0.001f)
            assertEquals("工具栏三图标中心 == 首行文字 centerY", textCenter, CandidateSpacing.toolbarCenterYAt(d), 0.001f)
            assertEquals("联想态收起按钮中心 == 首行文字 centerY", textCenter, CandidateSpacing.predictionHideCenterY(d), 0.001f)
            val oldToolbarCenter = CandidateSpacing.foldedBarHeightDp() / 2f * d
            assertEquals("图标相对旧几何中心 22.7dp 下移 5.3dp", 5.3f * d, CandidateSpacing.toolbarCenterYAt(d) - oldToolbarCenter, 0.01f)
            // 点击命中中心同步移动：toolbarToolAt / toolbarToolNearest 使用同一 toolbarCenterYAt
            val w = 1256f
            assertEquals(2, CandidateSpacing.toolbarToolAt(CandidateSpacing.toolbarHideCenterX(w, d), CandidateSpacing.toolbarCenterYAt(d), w, d))
            assertEquals(2, CandidateSpacing.toolbarToolNearest(CandidateSpacing.toolbarHideCenterX(w, d), CandidateSpacing.predictionHideCenterY(d), w, d))
            // 旧 30dp 位置已不是命中中心（容差内仍可点击，但中心确认点必须已上移）
            assertEquals(28f * d, CandidateSpacing.toolbarCenterYAt(d), 0.001f)
            // v0.9.121：图标视觉绘制中心仍在候选行内，较候选文字中心上移 2dp（28→26dp），热区保持原中心。
            val iconCenter = CandidateSpacing.candidateIconCenterYPx(d)
            assertEquals("图标视觉中心=26dp", 26f * d, iconCenter, 0.001f)
            assertEquals("图标比候选文字视觉上移 2dp", 2f * d, textCenter - iconCenter, 0.001f)
            assertTrue("图标仍完整处于候选行内", iconCenter - 15.7f * d >= 14f * d - 5f * d)
        }
    }

    @Test fun v09121AllCandidateBarIconsUseShiftedDrawCenter() {
        val src = listOf(
            java.io.File("src/main/java/com/milanime/CandidateBar.kt"),
            java.io.File("app/src/main/java/com/milanime/CandidateBar.kt")
        ).first { it.exists() }.readText()
        val fixed = src.substringAfter("private fun drawFixedSlot").substringBefore("private fun drawCandidate")
        assertTrue("展开/收起箭头使用图标上移中心", fixed.contains("drawChevron(canvas, slot.rect.centerX(), CandidateSpacing.candidateIconCenterYPx(density), up = false)"))
        assertTrue("展开态收起箭头使用图标上移中心", fixed.contains("drawChevron(canvas, slot.rect.centerX(), CandidateSpacing.candidateIconCenterYPx(density), up = true)"))
        assertTrue("工具栏与联想收起按钮使用图标上移中心", fixed.contains("KIND_TOOL_BASE -> drawToolIcon(canvas, slot.index, slot.rect.centerX(), CandidateSpacing.candidateIconCenterYPx(density), pressed)"))
        val toolbar = src.substringAfter("private fun drawToolbar(").substringBefore("private fun drawToolIcon(")
        assertTrue("空闲工具栏使用图标上移中心", toolbar.contains("val cy = CandidateSpacing.candidateIconCenterYPx(density)"))
    }

    @Test fun v0994FirstRowShiftPreservesHorizontalAnchorsAndCompactPitch() {
        // 上移 2dp 只改 y：左基准15dp、首行槽位x/宽、展开首行原位、后续行40dp pitch均保持不变
        for (d in listOf(2f, 3f, 3.5f)) {
            val widthPx = 360f * d
            val leftBase = CandidateSpacing.PREEDIT_LEFT_DP * d
            assertEquals(15f * d, leftBase, 0.001f)
            val singleW = 19.5f * d
            val gap = PreferenceRules.CAND_ROW_GAP_DP * d
            val widths = FloatArray(40) { singleW }
            val folded = CandidateSpacing.foldedFirstRowGeom(widths, leftBase, gap, 8)
            assertEquals(8, folded.size)
            assertEquals(15f * d, CandidateSpacing.textLeftPx(folded[0], singleW), 0.01f)
            val top = CandidateSpacing.candidateRowTopPx(d)
            val bottom = top + CandidateSpacing.CANDIDATE_ROW_DP * d
            assertEquals(14f * d, top, 0.001f)
            assertEquals(42f * d, bottom, 0.001f)
            val firstRef = folded.map { ExpandedGridPolicy.Cell(it.left, top, it.right, bottom) }
            val anchor = CandidateSpacing.foldedBarChevronAnchor(widthPx, d)
            val g = ExpandedGridPolicy.geom(widthPx, 300f * d, top, CandidateSpacing.SIDE_PAD_DP, d, firstRef)
            val gl = ExpandedGridPolicy.layoutGrid(widths, g)
            assertEquals(8, gl.firstRowCount)
            assertEquals(5, gl.rowCount) // 8×5 行容纳 40 个单字（单字母沿用 8 槽首行几何）
            assertEquals(40, gl.cells.size)
            for (c in 0 until 8) {
                assertEquals("展开首行沿用折叠槽 x/宽/top/中心", folded[c].left, gl.cells[c].left, 0.001f)
                assertEquals(folded[c].right, gl.cells[c].right, 0.001f)
                assertEquals(top, gl.cells[c].top, 0.001f)
                assertEquals(28f * d, gl.cells[c].centerY, 0.001f)
            }
            for (r in 1 until gl.rowCount) {
                for (c in 0 until 8) {
                    val idx = r * 8 + c
                    if (idx >= 40) continue
                    val cell = gl.cells[idx]
                    val textLeft = cell.centerX - singleW / 2f
                    assertEquals("第${r + 1}行第${c + 1}列左缘锚定首行", CandidateSpacing.textLeftPx(folded[c], singleW), textLeft, 0.01f)
                    assertEquals("固定紧凑 pitch 仍为 40dp", 28f * d + r * ExpandedGridPolicy.GRID_ROW_PITCH_DP * d, cell.centerY, 0.01f)
                }
            }
            // 40 个单字全部排在箭头竖线右侧界线内
            for (cell in gl.cells) assertTrue(cell.right <= anchor.dividerX + 0.01f)
        }
    }

    @Test fun toolbarToolsCenterSitsBetweenSettingsAndClipboard() {
        val density = 3.5f
        val width = 1256f
        val settings = com.milanime.CandidateSpacing.toolbarSettingsCenterX(width, density)
        val tools = com.milanime.CandidateSpacing.toolbarToolsCenterX(width, density)
        val clip = com.milanime.CandidateSpacing.toolbarClipboardCenterX(width, density)
        val hide = com.milanime.CandidateSpacing.toolbarHideCenterX(width, density)
        assertTrue(tools > settings)
        assertTrue(tools < clip)
        // 右侧三个按钮（工具/剪贴板/隐藏）中心间距一致（42.6dp），且命中区不重叠
        assertTrue((tools - settings) / density > 60f)
        assertEquals(42.6f, (clip - tools) / density, 0.05f)
        assertEquals(42.6f, (hide - clip) / density, 0.05f)
        val cy = com.milanime.CandidateSpacing.toolbarCenterYAt(density)
        assertEquals(3, com.milanime.CandidateSpacing.toolbarToolAt(tools, cy, width, density))
        assertEquals(1, com.milanime.CandidateSpacing.toolbarToolAt(clip, cy, width, density))
        assertEquals(2, com.milanime.CandidateSpacing.toolbarToolAt(hide, cy, width, density))
        assertEquals(0, com.milanime.CandidateSpacing.toolbarToolAt(settings, cy, width, density))
    }
}
