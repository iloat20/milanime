package com.example.miniime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateDiffPlannerTest {
    private val r1 = CandidateDiffPlanner.Rect(10f, 20f, 100f, 50f)
    private val r2 = CandidateDiffPlanner.Rect(110f, 20f, 200f, 50f)
    private val r3 = CandidateDiffPlanner.Rect(210f, 20f, 300f, 50f)

    private fun base(slots: List<CandidateDiffPlanner.Slot>, preedit: String = "ni") =
        CandidateDiffPlanner.Inputs(
            slots = slots, width = 400f, height = 120f, preedit = preedit,
            idle = false, divider = true, glassMode = true, chineseMode = true
        )

    @Test
    fun onlyChangedCandidateSlotIsDirty() {
        val old = base(listOf(
            CandidateDiffPlanner.Slot("s0", r1, "你"),
            CandidateDiffPlanner.Slot("s1", r2, "拟"),
            CandidateDiffPlanner.Slot("s2", r3, "尼")
        ))
        val new = base(listOf(
            CandidateDiffPlanner.Slot("s0", r1, "你"),
            CandidateDiffPlanner.Slot("s1", r2, "泥"),
            CandidateDiffPlanner.Slot("s2", r3, "尼")
        ))
        val plan = CandidateDiffPlanner.plan(old, new, forceFull = false)
        assertFalse(plan.full)
        assertEquals(1, plan.rects.size)
        assertTrue(plan.rects[0].intersects(r2))
        assertFalse(plan.rects[0].intersects(r1))
        assertFalse(plan.rects[0].intersects(r3))
    }

    @Test
    fun caretBlinkDoesNotCreateDirtyRects() {
        val slots = listOf(CandidateDiffPlanner.Slot("s0", r1, "你"))
        val old = base(slots, preedit = "ni")
        val plan = CandidateDiffPlanner.plan(old, base(slots, preedit = "ni"), forceFull = false)
        assertFalse(plan.full)
        assertTrue(plan.rects.isEmpty())
        assertEquals(0f, plan.dirtyArea)
    }

    @Test
    fun preeditChangeDirtySmallTopArea() {
        val slots = listOf(CandidateDiffPlanner.Slot("s0", r1, "你"))
        val plan = CandidateDiffPlanner.plan(base(slots, "ni"), base(slots, "nih"), forceFull = false)
        assertFalse(plan.full)
        assertEquals(1, plan.rects.size)
        assertTrue(plan.rects[0].bottom < 120f)
        assertTrue(plan.rects[0].area < 400f * 120f * 0.2f)
    }

    @Test
    fun sizeOrForceChangeRequestsFullRedraw() {
        val slots = listOf(CandidateDiffPlanner.Slot("s0", r1, "你"))
        val old = base(slots)
        assertTrue(CandidateDiffPlanner.plan(old, base(slots), forceFull = true).full)
        val taller = old.copy(height = 200f)
        assertTrue(CandidateDiffPlanner.plan(old, taller, forceFull = false).full)
    }

    @Test
    fun overlappingDirtyRectsAreMerged() {
        val a = CandidateDiffPlanner.Rect(0f, 0f, 50f, 50f)
        val b = CandidateDiffPlanner.Rect(40f, 40f, 90f, 90f)
        val c = CandidateDiffPlanner.Rect(200f, 0f, 240f, 40f)
        val old = base(listOf(
            CandidateDiffPlanner.Slot("s0", a, "a"),
            CandidateDiffPlanner.Slot("s1", c, "c")
        ))
        val new = base(listOf(
            CandidateDiffPlanner.Slot("s0", b, "b"),
            CandidateDiffPlanner.Slot("s1", CandidateDiffPlanner.Rect(210f, 0f, 250f, 40f), "d")
        ))
        val plan = CandidateDiffPlanner.plan(old, new, forceFull = false)
        assertFalse(plan.full)
        // 两个旧/新重叠槽位合并为一个矩形
        assertTrue(plan.rects.any { it.left <= 0f && it.right >= 90f })
        // 另一槽位独立
        assertTrue(plan.rects.any { it.left >= 190f })
    }
}
