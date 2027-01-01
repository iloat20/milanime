package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.93 键盘纵向几何与 v0.9.281 参考截图键帽比例锁定。 */
class KeyboardGeometryV0993Test {
    @Test fun keyboardHeightMatchesReferenceKeycapGeometry() {
        for (d in listOf(2f, 3f, 3.25f, 3.5f)) {
            val w = 386.5f * d
            val (unitW, keyH) = KeyboardView.keyMetricsFor(w, d, 1.10f)
            // v0.9.281 对齐参考截图：键高/键宽 = 1.346，键间距 5.5dp，行距 10.8dp，左右边距 8.3dp
            val expectedUnit = (w - KeyboardView.SIDE_PAD_DP * 2f * d - KeyboardView.GAP_DP * d * 9f) / 10f
            assertEquals("标准键宽（参考截图 104px @3.25）", expectedUnit, unitW, 0.001f)
            val expectedKeyH = (unitW * 1.346f * 1.10f).coerceIn(40f * d, 84f * d)
            assertEquals("键高比例 1.346", expectedKeyH, keyH, 0.001f)
            val rows = 4
            val newH = KeyboardView.keyboardHeightPx(w, d, 1.10f, rows)
            assertEquals("底部留白 13dp", 13f, KeyboardView.BOTTOM_PAD_DP, 0.001f)
            assertEquals("行距 10.8dp", 10.8f, KeyboardView.ROW_GAP_DP, 0.001f)
            assertEquals("键间距 5.5dp", 5.5f, KeyboardView.GAP_DP, 0.001f)
            assertTrue("底部留白 13dp", newH - (5f * d + (rows - 1) * (keyH + 10.8f * d) + keyH) >= 13f * d - 0.02f)
            // 触控矩形与绘制共用 layoutKeys/keyH：键高仍大于最小可点高度
            assertTrue("按键可点高度不下探", keyH >= 40f * d)
        }
    }

    @Test fun referencePortraitMetricsMatchScreenshot() {
        // OPPO PLJ110 竖屏 1256px @density3.25：参考截图键宽 104px、键高 140px、横向/纵向间隙 18px/35px
        val d = 3.25f
        val (unitW, keyH) = KeyboardView.keyMetricsFor(1256f, d, 1.0f)
        assertEquals(104f, unitW, 0.6f)
        assertEquals(140f, keyH, 0.8f)
        assertEquals(18f, KeyboardView.GAP_DP * d, 0.2f)
        assertEquals(35f, KeyboardView.ROW_GAP_DP * d, 0.2f)
    }

    @Test fun landscapeCapsKeyboardToLessThanScreenHeight() {
        // OPPO PLJ110 横屏：1256x2760 屏，横屏宽 2620px、高 1256px、density 3.25。
        // 旧实现只按宽度算键高，4 行键 × 84dp 上限把键盘撑到 1256px，触发 tooTall 误切安全键盘。
        val d = 3.25f
        val w = 2620f
        val screenH = 1256f
        val uncapped = KeyboardView.keyboardHeightPx(w, d, 1f, 4)
        assertTrue("旧逻辑会撑到接近整屏", uncapped >= screenH * 0.9f)

        val folded = CandidateSpacing.foldedBarHeightDp() * d
        val cap = KeyboardView.landscapeKeyboardMaxHeightPx(screenH, d)
        val capped = KeyboardView.keyboardHeightPx(
            w, d, 1f, 4,
            maxHeightPx = cap,
            topPadDp = KeyboardView.LANDSCAPE_TOP_PAD_DP,
            bottomPadDp = KeyboardView.LANDSCAPE_BOTTOM_PAD_DP,
            rowGapDp = KeyboardView.LANDSCAPE_ROW_GAP_DP,
        )
        assertTrue("候选栏 + 横屏键盘总高不超过屏幕 58%", capped + folded <= screenH * 0.58f + 0.5f)
        assertTrue("远低于 75% 高度守门阈值", capped + folded < screenH * 0.75f)
        assertTrue("横屏触控高度不低于 36dp", capped / 4f >= 36f * d - 0.5f)
    }

    @Test fun landscapeFiveRowEmojiPageStillAvoidsFallbackThreshold() {
        val d = 3.25f
        val screenH = 1256f
        val folded = CandidateSpacing.foldedBarHeightDp() * d
        val cap = KeyboardView.landscapeKeyboardMaxHeightPx(screenH, d)
        val h = KeyboardView.keyboardHeightPx(
            2620f, d, 1f, 5,
            maxHeightPx = cap,
            topPadDp = KeyboardView.LANDSCAPE_TOP_PAD_DP,
            bottomPadDp = KeyboardView.LANDSCAPE_BOTTOM_PAD_DP,
            rowGapDp = KeyboardView.LANDSCAPE_ROW_GAP_DP,
        )
        assertTrue("5 行表情页也不超过 70% 屏高", h + folded <= screenH * 0.70f)
    }

}
