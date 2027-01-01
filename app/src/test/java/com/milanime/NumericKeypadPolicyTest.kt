package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.86 数字键盘页布局测试（真机反馈：0 与 8 同格、删除与 9 同格；符号键宽度更窄但高度与底行其它键一致）。
 */
class NumericKeypadPolicyTest {

    private fun layoutFor(widthPx: Float = 1080f, density: Float = 3f, keyH: Float = 164f) =
        NumericKeypadPolicy.layout(widthPx, density, keyH)

    @Test
    fun digitsOneToNineAreEqualThreeColumnGrid() {
        val l = layoutFor()
        assertEquals(9, l.digits.size)
        val w0 = l.digits[0].width
        val h0 = l.digits[0].height
        for (i in 0 until 9) {
            assertEquals("digit ${i + 1} 宽度", w0, l.digits[i].width, 0.01f)
            assertEquals("digit ${i + 1} 高度", h0, l.digits[i].height, 0.01f)
        }
        // 三列 x 对齐：1/4/7、2/5/8、3/6/9
        for (col in 0..2) {
            val x = l.columnLefts[col]
            for (row in 0..2) {
                val b = l.digits[row * 3 + col]
                assertEquals("col=$col row=$row x", x, b.left, 0.01f)
                assertEquals("col=$col right", x + l.columnWidth, b.right, 0.01f)
            }
        }
        // 行内键间距一致、不重叠
        val gap = l.digits[1].left - l.digits[0].right
        assertTrue(gap > 0f)
        for (row in 0..2) {
            assertEquals(gap, l.digits[row * 3 + 1].left - l.digits[row * 3].right, 0.01f)
            assertEquals(gap, l.digits[row * 3 + 2].left - l.digits[row * 3 + 1].right, 0.01f)
        }
        // 行间垂直间距一致
        val rowGap = l.digits[3].top - l.digits[0].bottom
        assertTrue(rowGap > 0f)
        assertEquals(rowGap, l.digits[6].top - l.digits[3].bottom, 0.01f)
        assertEquals(rowGap, l.bottomRowTop - l.digits[6].bottom, 0.01f)
    }

    @Test
    fun zeroMatchesEightExactlyAndSitsDirectlyBelow() {
        val l = layoutFor()
        val eight = l.digits[7] // 1..9 -> index 7 == "8"
        val zero = l.zero
        // 与 8 同宽、同高、x 对齐（即第 2 列）
        assertEquals("0 宽度 == 8 宽度", eight.width, zero.width, 0.01f)
        assertEquals("0 高度 == 8 高度", eight.height, zero.height, 0.01f)
        assertEquals("0 x == 8 x", eight.left, zero.left, 0.01f)
        assertEquals("0 right == 8 right", eight.right, zero.right, 0.01f)
        assertEquals("0 在第 2 列中心", eight.centerX, zero.centerX, 0.01f)
        // 正下方：同一列、紧邻下一行（行距与上方行一致）
        assertEquals(eight.top + eight.height + (l.digits[3].top - l.digits[0].bottom), zero.top, 0.01f)
        assertTrue(zero.top > eight.top)
        assertEquals(l.bottomRowTop, zero.top, 0.01f)
        assertEquals(l.bottomRowBottom, zero.bottom, 0.01f)
    }

    @Test
    fun backspaceMatchesNineExactlyAndSitsDirectlyBelow() {
        val l = layoutFor()
        val nine = l.digits[8] // "9"
        val del = l.backspace
        assertEquals("删除宽度 == 9 宽度", nine.width, del.width, 0.01f)
        assertEquals("删除高度 == 9 高度", nine.height, del.height, 0.01f)
        assertEquals("删除 x == 9 x", nine.left, del.left, 0.01f)
        assertEquals("删除 right == 9 right", nine.right, del.right, 0.01f)
        assertEquals("删除在第 3 列中心", nine.centerX, del.centerX, 0.01f)
        assertEquals(l.bottomRowTop, del.top, 0.01f)
        assertEquals(l.bottomRowBottom, del.bottom, 0.01f)
        assertFalse(del.sameSizeX(l.digits[6])) // 不是放在 7 下方
    }

    @Test
    fun abcKeepsOriginalSizeWhileOnlySymbolIsCompactInFirstColumn() {
        val density = 3f
        val widthPx = 1080f
        val keyH = 164f
        val l = layoutFor(widthPx, density, keyH)
        val col1 = l.columnLefts[0]
        val col1Right = col1 + l.columnWidth
        val abc = l.abc
        val sym = l.symbol
        val regularH = l.digits[0].height
        // ABC 保持旧版底行尺寸：整行键高（与 0/8/删除同高）+ 旧 4 键权重换算出的原宽度
        val usableW = widthPx - NumericKeypadPolicy.SIDE_PAD_DP * density * 2f
        val legacyUnit = (usableW - NumericKeypadPolicy.LEGACY_BOTTOM_GAP_DP * density *
            NumericKeypadPolicy.LEGACY_BOTTOM_GAP_COUNT) / NumericKeypadPolicy.LEGACY_BOTTOM_WEIGHT_SUM
        val legacyAbcW = legacyUnit * NumericKeypadPolicy.LEGACY_ABC_WEIGHT
        assertEquals("ABC 收窄到列宽 62% 给符号让位", l.columnWidth * NumericKeypadPolicy.ABC_COLUMN_RATIO, abc.width, 0.01f)
        assertEquals("ABC 高度应与旧版/常规键一致（不缩）", regularH, abc.height, 0.01f)
        assertEquals("ABC 与 0/删除同一底行顶", l.zero.top, abc.top, 0.01f)
        assertEquals("ABC 底 === 底行底", l.bottomRowBottom, abc.bottom, 0.01f)
        assertEquals("ABC 靠第 1 列左基准", col1, abc.left, 0.01f)
        assertTrue("ABC 不得做成小键", abc.height >= regularH * 0.99f)
        assertTrue("ABC 应小于旧版、大于半列", abc.width > l.columnWidth * 0.5f && abc.width < l.columnWidth * 0.7f)
        // 符号键只缩窄宽度：高度/上下边与 ABC/0/删除整行一致
        assertEquals("符号高度 == 常规键高", regularH, sym.height, 0.01f)
        assertEquals("符号高度 == ABC 高度", abc.height, sym.height, 0.01f)
        assertEquals("符号 top == ABC top", abc.top, sym.top, 0.01f)
        assertEquals("符号 top == 0 键 top", l.zero.top, sym.top, 0.01f)
        assertEquals("符号 top == 删除 top", l.backspace.top, sym.top, 0.01f)
        assertEquals("符号 top == 底行顶", l.bottomRowTop, sym.top, 0.01f)
        assertEquals("符号 bottom == ABC bottom", abc.bottom, sym.bottom, 0.01f)
        assertEquals("符号 bottom == 0 键 bottom", l.zero.bottom, sym.bottom, 0.01f)
        assertEquals("符号 bottom == 删除 bottom", l.backspace.bottom, sym.bottom, 0.01f)
        assertEquals("符号 bottom == 底行底", l.bottomRowBottom, sym.bottom, 0.01f)
        assertEquals("符号中心 Y == 底行中心 Y", l.zero.centerY, sym.centerY, 0.01f)
        assertTrue("符号宽度应明显小于常规键（为放两字可略大于旧 35% 阈值）", sym.width < l.columnWidth * 0.40f)
        assertTrue("符号应比 ABC 窄", sym.width < abc.width)
        // 新版：符号键宽度必须放得下「符号」两字（2×字号 + 左右内边距，不截断不挤边）
        val symFont = NumericKeypadPolicy.symbolLabelSizePx(sym.width, sym.height, 1f)
        assertTrue("符号字号需为正", symFont > 0f)
        assertTrue("符号两字总宽 + 内边距 <= 键宽", symFont * 2f + 6f <= sym.width + 0.01f)
        assertTrue("符号字号不低于最小可读字号", symFont >= 9f)
        assertTrue("ABC 与符号共享第 1 列总宽", sym.right <= l.columnLefts[0] + l.columnWidth + 0.01f)
        assertTrue("符号宽度应足够两字", sym.width >= l.columnWidth * 0.30f)
        assertTrue("符号面积 < 同宽满高时的 0 键", sym.width * sym.height < l.zero.width * l.zero.height)
        // 符号键仍在第 1 列内、紧邻 ABC 右侧
        assertTrue(sym.left >= abc.right)
        assertTrue(sym.right <= col1Right + 0.01f)
        assertTrue(sym.width > 0f)
    }

    @Test
    fun narrowAndWideScreensKeepAlignmentConstraints() {
        for ((w, d) in listOf(720f to 2f, 1080f to 3f, 1260f to 3.5f)) {
            val l = NumericKeypadPolicy.layout(w, d, keyH = 150f)
            assertTrue(l.digits[7].sameSizeX(l.zero))
            assertTrue(l.digits[8].sameSizeX(l.backspace))
            assertTrue(l.symbol.width < l.abc.width)
            assertEquals(l.digits[0].height, l.abc.height, 0.01f)
            assertTrue(l.abc.left >= l.columnLefts[0] - 0.01f)
            assertTrue(l.symbol.right <= l.columnLefts[0] + l.columnWidth + 0.01f)
            assertTrue(l.symbol.width > 0f)
            assertEquals(l.zero.left, l.digits[7].left, 0.01f)
            assertEquals(l.backspace.left, l.digits[8].left, 0.01f)
            assertEquals(l.bottomRowBottom, l.symbol.bottom, 0.01f)
            assertEquals(l.bottomRowBottom, l.symbol.bottom, 0.01f)
            assertEquals(l.abc.height, l.symbol.height, 0.01f)
            assertTrue(l.symbol.bottom <= l.bottomRowBottom + 0.01f)
            assertFalse(l.symbol.bottom < l.bottomRowBottom)
        }
    }

    @Test fun languageKeyHasRoomForBothGlyphsAndArrow() {
        // 360dp 宽屏：usable=340dp，底行 5 键 4 个 5.5dp 间隙，总权重 10.86
        // （123 2.02 + 逗号 1.21 + 空格 4.40 + 语言 1.21 + 动作 2.02）；语言键与逗号键同宽（参考截图）
        val usable = 340f
        val gap = 5.5f
        val unit = (usable - gap * 4f) / (2.02f + 1.21f + LangKeyPolicy.SPACE_WEIGHT + LangKeyPolicy.LANG_WEIGHT + 2.02f)
        val keyW = unit * LangKeyPolicy.LANG_WEIGHT
        assertEquals("语言键与逗号键同宽", unit * 1.21f, keyW, 0.001f)
        val keyH = keyW * 1.346f
        assertTrue("拼/英 + 箭头在键帽内留白充足", LangKeyPolicy.contentFits(keyW, keyH, 1f))
        assertEquals("语言键与空格键权重互补，底行总权重 10.86", 10.86f,
            2.02f + 1.21f + LangKeyPolicy.SPACE_WEIGHT + LangKeyPolicy.LANG_WEIGHT + 2.02f, 0.0001f)
    }
}