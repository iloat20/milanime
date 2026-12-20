package com.milanime

/**
 * 九宫格数字页（1-9 / 0 / ABC / 符号 / 删除）的纯几何布局策略（v0.9.86）。
 *
 * 真机反馈（数字键盘页）：底行 ABC / 符号 / 0 / 删除 四键挤一行，0 比 8 窄且矮、不在 8 正下方，
 * 删除比 9 小。这里统一按 3 列网格布局：
 * - 1-9：三列等宽等高；
 * - 0：第 2 列正下方 = 与 8 完全同宽同高、x 对齐；
 * - 删除：第 3 列正下方 = 与 9 完全同宽同高、x 对齐；
 * - ABC：保持旧版底行原有尺寸（整行键高 + 旧权重宽度）不变；
 * - 符号：仅它做成紧凑小键，与 ABC 同处第 1 列、底行内垂直居中，宽度更窄、高度更小。
 *
 * 纯 Kotlin（不依赖 Android），供 KeyboardView 应用并可在 JVM 单测断言。
 */
object NumericKeypadPolicy {

    const val SIDE_PAD_DP = 7.8f
    const val TOP_PAD_DP = 5f
    const val ROW_GAP_DP = 9f
    const val COL_GAP_DP = 6f
    /** 仅「符号」小键的高度相对常规键高的比例（ABC 保持原尺寸不变） */
    const val COMPACT_HEIGHT_RATIO = 0.44f
    /** 旧版底行 4 键（ABC/符号/0/删除）的权重与间距（保留供测试/兼容计算） */
    const val LEGACY_ABC_WEIGHT = 1.25f
    /** 底行第 1 列内 ABC 占比：收窄 ABC 给「符号」两字留出键内空间，符号与 ABC 同高 */
    const val ABC_COLUMN_RATIO = 0.62f
    const val LEGACY_BOTTOM_WEIGHT_SUM = 4.75f
    const val LEGACY_BOTTOM_GAP_DP = 5f
    const val LEGACY_BOTTOM_GAP_COUNT = 3
    const val SMALL_KEY_INNER_GAP_DP = 3f

    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        fun sameSizeX(other: Box): Boolean =
            kotlin.math.abs(left - other.left) < 0.01f &&
                kotlin.math.abs(width - other.width) < 0.01f &&
                kotlin.math.abs(height - other.height) < 0.01f
    }

    data class Layout(
        /** 1..9 九个数字键的矩形，下标 0 对应 "1" */
        val digits: List<Box>,
        val zero: Box,
        val backspace: Box,
        val abc: Box,
        val symbol: Box,
        /** 第 4 行（底行）的 top/bottom 与列 x/宽，便于测试与宿主复用 */
        val bottomRowTop: Float,
        val bottomRowBottom: Float,
        val columnWidth: Float,
        val columnLefts: List<Float>,
    )

    fun layout(
        widthPx: Float,
        density: Float,
        keyH: Float,
        sidePadDp: Float = SIDE_PAD_DP,
        topPadDp: Float = TOP_PAD_DP,
        rowGapDp: Float = ROW_GAP_DP,
        colGapDp: Float = COL_GAP_DP,
        smallKeyInnerGapDp: Float = SMALL_KEY_INNER_GAP_DP,
    ): Layout {
        val side = sidePadDp * density
        val usableW = (widthPx - side * 2f).coerceAtLeast(0f)
        val colGap = colGapDp * density
        val colW = ((usableW - colGap * 2f) / 3f).coerceAtLeast(0f)
        val colLefts = (0..2).map { side + it * (colW + colGap) }
        val top = topPadDp * density
        val rowStride = keyH + rowGapDp * density
        fun y(row: Int) = top + row * rowStride

        val digits = ArrayList<Box>(9)
        for (row in 0..2) {
            for (col in 0..2) {
                val l = colLefts[col]
                digits += Box(l, y(row), l + colW, y(row) + keyH)
            }
        }

        val bottomTop = y(3)
        val bottomBottom = bottomTop + keyH
        // 0 与删除直接复用 1-9 网格单元：与 8/9 同宽同高同 x，行高也与上方行一致
        val zero = Box(colLefts[1], bottomTop, colLefts[1] + colW, bottomBottom)
        val backspace = Box(colLefts[2], bottomTop, colLefts[2] + colW, bottomBottom)

        // 第 1 列：ABC 收窄到列宽 62%，把剩余宽度让给「符号」键，使「符号」两个字完整放进键帽；
        // ABC/符号/0/删除 保持同一底行高度与上下边；0 同 8 同列、删除同 9 同列。
        val col1Left = colLefts[0]
        val abcW = (colW * ABC_COLUMN_RATIO).coerceAtMost(colW)
        val abc = Box(col1Left, bottomTop, col1Left + abcW, bottomBottom)
        val innerGap = smallKeyInnerGapDp * density
        val symLeft = (abc.right + innerGap).coerceAtMost(col1Left + colW)
        val symW = (col1Left + colW - symLeft).coerceAtLeast(0f)
        val symbol = Box(symLeft, bottomTop, symLeft + symW, bottomBottom)

        return Layout(digits, zero, backspace, abc, symbol, bottomTop, bottomBottom, colW, colLefts)
    }

    /** 「符号」标签字号：同时受整行键高与键帽宽度约束，两字总宽（约 2×字号）必须小于键宽减去左右内边距。 */
    fun symbolLabelSizePx(symbolWidthPx: Float, keyH: Float, density: Float): Float {
        val byHeight = keyH * 0.30f
        val byWidth = (symbolWidthPx - 6f * density) / 2.15f
        return minOf(byHeight, byWidth).coerceAtLeast(9f * density)
    }
}