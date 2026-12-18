package com.example.miniime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateSpacingTest {
    @Test fun distributeWidthsGivesLongerCandidateMoreRoomAndUniformGap() {
        // 2 个四字宽词 + 3 个三字窄词（单位任意，比例同 17.5sp 实测）
        val text = floatArrayOf(200f, 200f, 100f, 100f, 100f)
        val slots = CandidateSpacing.distributeWidths(text, 5, 1000f)
        assertEquals(5, slots.size)
        // 每个槽 = 自身文字宽 + 相同余量；四字词槽明显宽于三字词
        assertEquals(text[0] + 60f, slots[0], 0.01f)
        assertEquals(text[2] + 60f, slots[2], 0.01f)
        assertTrue(slots[0] > slots[2])
        // 所有候选文字之间的实际间距相等（= 每槽余量），不会再出现前两个四字词贴在一起
        val centers = FloatArray(5)
        var x = 0f
        for (i in 0 until 5) { centers[i] = x + slots[i] / 2f; x += slots[i] }
        val gaps = FloatArray(4) { i -> (centers[i + 1] - text[i + 1] / 2f) - (centers[i] + text[i] / 2f) }
        for (g in gaps) assertEquals(60f, g, 0.01f)
    }

    @Test fun distributeWidthsCentersWhenNotEnoughSpace() {
        val slots = CandidateSpacing.distributeWidths(floatArrayOf(100f, 100f), 2, 150f)
        assertEquals(75f, slots[0], 0.01f)
        assertEquals(75f, slots[1], 0.01f)
    }

    @Test fun topChevronNeededWhenGapBelowComfort() {
        val widths = floatArrayOf(200f, 200f, 100f, 100f, 100f)
        assertFalse(CandidateSpacing.needsTopChevron(widths, 800f, 1f)) // gap=(800-700)/5=20
        assertTrue(CandidateSpacing.needsTopChevron(widths, 720f, 1f))  // gap=4 < 8
        assertFalse(CandidateSpacing.needsTopChevron(floatArrayOf(100f, 100f, 100f, 100f), 1000f, 1f))
    }

    @Test fun fitsChecksTotalWidthWithMinGap() {
        val widths = floatArrayOf(200f, 200f, 100f, 100f)
        assertTrue(CandidateSpacing.fits(widths, 4, 1000f, 1f))
        assertFalse(CandidateSpacing.fits(widths, 4, 600f, 1f))
    }
}
