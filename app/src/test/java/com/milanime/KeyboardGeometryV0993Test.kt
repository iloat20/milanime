package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.93 键盘整体降低但键帽比例/行距/命中几何不变。 */
class KeyboardGeometryV0993Test {
    @Test fun keyboardHeightDrops6_6dpOnlyFromBottomPadAndKeepsKeyProportions() {
        for (d in listOf(2f, 3f, 3.5f)) {
            val w = 360f * d
            val (unitW, keyH) = KeyboardView.keyMetricsFor(w, d, 1.10f)
            // 键宽/键高公式保持原比例
            val expectedKeyH = (unitW * 1.4118f * 1.10f).coerceIn(40f * d, 84f * d)
            assertEquals("键高比例不变", expectedKeyH, keyH, 0.001f)
            val rows = 4
            val oldH = 5f * d + keyH * rows + 9f * d * (rows - 1) + 19.6f * d
            val newH = KeyboardView.keyboardHeightPx(w, d, 1.10f, rows)
            assertEquals("整体高度只降低底部留白 19.6→13dp = 6.6dp", 6.6f * d, oldH - newH, 0.01f)
            assertEquals("底部留白 13dp", 13f, KeyboardView.BOTTOM_PAD_DP, 0.001f)
            // 行距/顶部留白/键高不变 → 每一行按键 y 坐标不变、仍完整落在新高度内
            val lastKeyBottom = 5f * d + (rows - 1) * (keyH + 9f * d) + keyH
            assertTrue("末行按键完整可点，底部仍留 13dp 安全空白", lastKeyBottom <= newH - 13f * d + 0.01f)
            assertTrue("键盘底缘仍有正向留白，不压导航栏内容", newH - lastKeyBottom >= 12f * d)
            // 触控矩形与绘制共用 layoutKeys/keyH：键高仍大于最小可点高度
            assertTrue("按键可点高度不下探", keyH >= 40f * d)
        }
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
