package com.milaniem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 锁定 CandidateBar.toolbarSlots 同一套几何：点剪贴板中心永远命中 TOOL_CLIPBOARD，绝不落到 TOOL_HIDE。 */
class ToolbarRouteTest {
    @Test fun clipboardCenterHitsClipboardNotHideAtCommonWidths() {
        for (w in listOf(720f, 900f, 1080f, 1200f, 1440f)) {
            for (d in listOf(2f, 2.5f, 3f, 3.5f)) {
                val cy = CandidateSpacing.toolbarCenterYAt(d)
                val cx = w - (32f + 42.6f) * d
                assertEquals("width=$w d=$d", 1, CandidateSpacing.toolbarToolAt(cx, cy, w, d))
                assertEquals(2, CandidateSpacing.toolbarToolAt(CandidateSpacing.toolbarHideCenterX(w, d), cy, w, d))
                assertEquals(0, CandidateSpacing.toolbarToolAt(CandidateSpacing.toolbarSettingsCenterX(w, d), cy, w, d))
            }
        }
    }
    @Test fun clipboardCenterFormulaMatchesSpec() {
        val w = 1080f; val d = 3f
        assertEquals(w - (32f + 42.6f) * d, CandidateSpacing.toolbarClipboardCenterX(w, d), 0.001f)
    }
    @Test fun realDeviceWidth1256Density35MapsThreeCentersDistinctly() {
        val w = 1256f; val d = 3.5f
        val cy = CandidateSpacing.toolbarCenterYAt(d)
        assertEquals(0, CandidateSpacing.toolbarToolNearest(CandidateSpacing.toolbarSettingsCenterX(w, d), cy, w, d))
        assertEquals(1, CandidateSpacing.toolbarToolNearest(CandidateSpacing.toolbarClipboardCenterX(w, d), cy, w, d))
        assertEquals(2, CandidateSpacing.toolbarToolNearest(CandidateSpacing.toolbarHideCenterX(w, d), cy, w, d))
        val centers = listOf(
            CandidateSpacing.toolbarSettingsCenterX(w, d),
            CandidateSpacing.toolbarClipboardCenterX(w, d),
            CandidateSpacing.toolbarHideCenterX(w, d)
        )
        val half = (15.7f + 4f) * d
        for (i in 0 until 3) for (j in i + 1 until 3) {
            assertTrue("rect 不重叠: $i/$j", centers[i] + half < centers[j] - half)
        }
    }
}
