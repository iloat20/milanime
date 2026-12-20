package com.milanime

/**
 * 展开候选网格布局策略（纯 Kotlin，不依赖 Android）：
 * - 首行候选（含 unfolded 平时打字第一行）位置由折叠候选槽位决定：v0.9.92 整体左移 5dp 后（20→15dp）
 *   展开态第 1 行严格复用该折叠槽位几何（top/centerY/x/宽 全部不动，展开瞬间不跳）；
 * - v0.9.92 最终对齐口径：第 2 行起以首行可见槽位的【文字左缘 x】为列锚点（anchors[c]=firstRow[c].left），
 *   后续行候选文字左缘严格等于对应列锚点，与首行各列严格水平对齐；
 *   长词保持左锚点、宽度覆盖完整文字，并自动避开它覆盖的后续列锚点，不重叠、不压右侧箭头；
 * - 纵向行 pitch 固定紧凑 40dp（不再按面板全高把 5 行强行拉开），面板高度按实际行数自适应并在键盘/导航栏内钳制；
 * - 首行固定不随滚动；第二行起纵向滚动；右侧收起箭头仍用折叠态同锚点。
 */
object ExpandedGridPolicy {
    const val COLS = 5
    const val VISIBLE_ROWS = 5
    const val REST_VISIBLE_ROWS = 4
    const val COLLAPSE_RIGHT_DP = 24f
    const val COLLAPSE_HALF_W_DP = 22f
    /** 展开网格行 pitch（dp）：固定紧凑节奏，约为 19sp 字号 + 17dp 呼吸，不再随面板高度拉伸 */
    const val GRID_ROW_PITCH_DP = 40f
    /** 网格内容底部留白（dp）：自适应高度 = 末行底 + 该留白 */
    const val GRID_BOTTOM_PAD_DP = 2f
    /** 展开网格第 2 行起长候选的最大显示字符数（含省略号）：避免整句候选各占一整行，挤满展开面板 */
    const val GRID_MAX_CHARS = 8

    /** 长候选在展开网格内用省略号截断显示；实际候选文本不变，点上屏仍是完整句子。 */
    fun ellipsizeForGrid(text: String, maxChars: Int = GRID_MAX_CHARS): String {
        if (maxChars <= 1) return if (text.isEmpty()) text else "…"
        val codePoints = text.codePointCount(0, text.length)
        if (codePoints <= maxChars) return text
        return text.substring(0, text.offsetByCodePoints(0, maxChars - 1)) + "…"
    }

    data class Geom(
        val cols: Int,
        /** 兜底等宽网格单列宽（px）：仅当首行无参考槽位时使用；正常布局列锚点来自 firstRow */
        val cellW: Float,
        /** 固定紧凑行 pitch（v0.9.92：GRID_ROW_PITCH_DP），不再是按全高均分的可变值 */
        val cellH: Float,
        val gridTop: Float,
        /** 首行底 = 折叠态候选行底；首行垂直 band 与折叠行同高 */
        val firstRowBottom: Float,
        /** 第二行起第一行的 top；其 centerY = 首行 centerY + cellH */
        val restTop: Float,
        val viewportH: Float,
        val restViewportH: Float,
        /** 首行参考槽位 = 折叠候选槽位（v0.9.92 已整体左移 5dp）；展开首行与第 2 行起列锚点都来自它 */
        val firstRow: List<Cell> = emptyList(),
        /** 网格统一兜底左基准（px） */
        val left: Float = 0f,
        /** 候选可绘制右边界（px）= dividerX，固定箭头安全区左缘 */
        val rightLimit: Float = left + cellW * COLS,
        /** 展开网格同一行相邻候选之间的最小间隔（px），与折叠行 19dp 候选间距一致 */
        val gapPx: Float = 0f
    )
    data class Cell(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
    }
    data class GridLayout(
        val cells: List<Cell>,
        /** 总行数（含首行）；0 表示无候选 */
        val rowCount: Int,
        /** 第 1 行（固定层）实际容纳的候选数 */
        val firstRowCount: Int
    )

    /** 第 c 列（0..K-1）的列锚点中心 x（来自首行可见槽位）；无首行参考时回退等宽 5 列。 */
    fun columnCenterX(g: Geom, col: Int): Float {
        if (g.firstRow.isNotEmpty()) {
            return g.firstRow[col.coerceIn(0, g.firstRow.size - 1)].centerX
        }
        val c = col.coerceIn(0, COLS - 1)
        return g.left + c * g.cellW + g.cellW / 2f
    }

    /** 首行/后续行列间距（px）：首行 K 个槽位中心的平均间距；单槽时回退可用宽/5。 */
    fun columnPitchPx(g: Geom): Float {
        val fr = g.firstRow
        return if (fr.size >= 2) {
            ((fr.last().centerX - fr.first().centerX) / (fr.size - 1)).coerceAtLeast(1f)
        } else g.cellW.coerceAtLeast(1f)
    }

    /**
     * 网格顶部与首行垂直位置直接复用折叠态候选行（top/candidateRowCenterY 完全一致，不因箭头或 header 下推）；
     * 水平方向首行也严格复用折叠槽位（v0.9.92 已整体左移 5dp），第 2 行起按这些列锚点对齐（见 [layoutGrid]）。
     * [heightPx] 只影响可视区/滚动范围，不影响固定 pitch。
     */
    fun geom(
        widthPx: Float, heightPx: Float, gridTopPx: Float, sidePadDp: Float, density: Float,
        firstRow: List<Cell> = emptyList()
    ): Geom {
        val left = sidePadDp * density
        val rightLimit = (widthPx - CandidateSpacing.DIVIDER_RIGHT_DP * density).coerceAtLeast(left + 1f)
        val usableW = (rightLimit - left).coerceAtLeast(1f)
        // 展开列数与首行折叠行可见列数一致（首行 8 个就近 8 列），无首行参考时才回退 COLS=5
        val cols = if (firstRow.isNotEmpty()) firstRow.size else COLS
        val band = firstRow.firstOrNull()?.let { (it.bottom - it.top).coerceAtLeast(1f) }
            ?: (CandidateSpacing.CANDIDATE_ROW_DP * density)
        val firstBottom = gridTopPx + band
        val firstCenterY = firstRow.firstOrNull()?.centerY ?: (gridTopPx + band / 2f)
        // 固定紧凑 pitch（40dp），不按 (height-firstCenter)/4.5 把 5 行硬拉开；
        // 首行仍保持折叠行中心不动，第二行起 centerY 依次 +pitch；面板高度由 preferredPanelHeightPx 自适应。
        val pitch = GRID_ROW_PITCH_DP * density
        val restTop = firstCenterY + pitch / 2f
        val restViewportH = (heightPx - firstBottom).coerceAtLeast(1f)
        val viewportH = (heightPx - gridTopPx).coerceAtLeast(1f)
        return Geom(cols, usableW / COLS, pitch, gridTopPx, firstBottom, restTop,
            viewportH, restViewportH, firstRow, left, rightLimit,
            PreferenceRules.CAND_ROW_GAP_DP * density)
    }

    /**
     * 展开态网格排布（v0.9.92 最终对齐口径）：
     * - 第 1 行：原样返回 [Geom.firstRow]（折叠槽位几何：v0.9.92 左移 5dp 后的 x/top/centerY/宽，展开前后不动）；
     * - 第 1 行：保留折叠行全部可见候选（8 个或实际可容纳数量），同一批/同一顺序/同一 x/top/centerY；
 * - 第 2 行起：列数与第 1 行一致（K=firstRow.size），以第 1 行全部 K 个槽位的【文字左缘 x】为列锚点；
 *   anchors[c] = firstRow[c].left；
     *   候选文字左缘严格等于所选列锚点（单元格 left=锚点 x，宽=文字实际宽，绘制时在等宽单元格内居中即左缘=锚点）；
     *   若候选文字会盖住后续列锚点，则顺延到右侧第一个不重叠的列锚点；当前行放不下则换到下一行第 1 列；
     *   列锚点右侧不越 dividerX（固定箭头安全区），长词完整显示、不裁切、不重叠；
     * - 所有第 2 行起行 top = restTop + (row-1)*cellH，固定紧凑 pitch。
     */
    fun layoutGrid(widthsPx: FloatArray, g: Geom): GridLayout {
        val n = widthsPx.size
        if (n == 0) return GridLayout(emptyList(), 0, 0)
        val out = ArrayList<Cell>(n)
        // 首行原样复用折叠槽位（不超过候选总数）
        val K = if (g.firstRow.isNotEmpty()) minOf(g.firstRow.size, n) else minOf(COLS, n)
        val firstCells = if (g.firstRow.isNotEmpty()) g.firstRow.take(K) else {
            val left = g.left
            (0 until K).map { c ->
                val l = left + c * g.cellW
                Cell(l, g.gridTop, l + g.cellW, g.firstRowBottom)
            }
        }
        out.addAll(firstCells)
        if (n <= K) return GridLayout(out, 1, K)

        // 列锚点 x = 第 1 行对应列实际文字左缘（无参考首行时按兜底等宽网格左缘）
        val anchors = FloatArray(K) { c ->
            if (g.firstRow.isNotEmpty()) firstCells[c].left else g.left + c * g.cellW
        }
        val rightLimit = g.rightLimit
        var row = 1
        var searchCol = 0
        var rowFreeX = -Float.MAX_VALUE
        var maxRow = 0
        for (i in K until n) {
            val w = widthsPx[i].coerceAtLeast(1f)
            // 在当前行从 searchCol 起找第一个不压前一候选、且整词放得进右界的列锚点
            var placedCol = -1
            val gap = g.gapPx
            for (c in searchCol until K) {
                val ax = anchors[c]
                if (ax >= rowFreeX + gap - 0.01f && ax + w <= rightLimit + 0.01f) {
                    placedCol = c
                    break
                }
            }
            if (placedCol < 0) {
                row += 1
                searchCol = 0
                rowFreeX = -Float.MAX_VALUE
                // 新行第 1 列（极端超宽词才可能超出右界，仍以锚点左缘对齐并至少覆盖文字宽）
                placedCol = 0
            }
            val left = anchors[placedCol]
            val right = if (left + w <= rightLimit + 0.01f) left + w
                else minOf(left + w, rightLimit).coerceAtLeast(left + w) // 极端情况保证完整，通常不会触发
            val top = g.restTop + (row - 1) * g.cellH
            out += Cell(left, top, right, top + g.cellH)
            if (row > maxRow) maxRow = row
            rowFreeX = left + w
            searchCol = placedCol + 1
        }
        return GridLayout(out, maxRow + 1, K)
    }

    fun firstRowCount(g: Geom): Int = if (g.firstRow.isEmpty()) COLS else g.firstRow.size

    /**
     * 展开网格自适应面板高度（px）：按实际行数紧凑排布，末行底 + 底部留白；
     * 调用方再以 [foldedBarPx, 折叠栏+键盘可用总高] 做上下钳制。首行无下方行时退回首行底 + 留白。
     * [restRowCount] 为第 2 行起的可见行数（= layoutGrid.rowCount - 1，最小 0）。
     */
    fun preferredPanelHeightPx(g: Geom, restRowCount: Int, density: Float): Float {
        val contentBottom = if (restRowCount <= 0) g.firstRowBottom
            else g.restTop + restRowCount * g.cellH
        return contentBottom + GRID_BOTTOM_PAD_DP * density
    }

    /** 第 2 行起的行数（首行固定 K 个后按 K 列换行，K=首行折叠列数） */
    fun restRows(count: Int, firstCount: Int): Int {
        if (firstCount <= 0 || count <= firstCount) return 0
        return (count - firstCount + firstCount - 1) / firstCount
    }

    /** 兼容旧调用：第 2 行起的内容高度（实际排布见 [layoutGrid]） */
    fun contentHeight(count: Int, g: Geom): Float =
        restRows(count, firstRowCount(g)) * g.cellH

    /** 兼容旧调用：统一等宽网格下第 index 个候选的未跨列矩形（实际含长词跨列请用 [layoutGrid]）。 */
    fun cellRect(index: Int, g: Geom, sidePadDp: Float, density: Float): Cell {
        val col = index % COLS
        val row = index / COLS
        val l = sidePadDp * density + col * g.cellW
        val t = if (row == 0) g.gridTop else g.restTop + (row - 1) * g.cellH
        val b = if (row == 0) g.firstRowBottom else t + g.cellH
        return Cell(l, t, l + g.cellW, b)
    }

    /**
     * 展开态向上收起箭头必须与折叠态向下箭头完全同锚点（foldedBarChevronAnchor），
     * 展开/收起切换时中心坐标与 foldedBarChevronAnchor 完全一致、不上下左右跳动，允许压线。
     */
    fun collapseRect(widthPx: Float, density: Float, anchor: CandidateSpacing.AnchorGeom): Cell {
        return Cell(anchor.chevronRectLeft, anchor.chevronRectTop, anchor.chevronRectRight, anchor.chevronRectBottom)
    }

    /** 网格可见区顶部：紧贴预编辑行底开始（与折叠态候选行 top 一致），不再被箭头热区下推。 */
    fun gridTop(anchor: CandidateSpacing.AnchorGeom, preeditBottomPx: Float): Float = preeditBottomPx
}
