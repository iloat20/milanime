package com.milanime

/**
 * 剪贴板面板的纯计算布局 / 交互策略（v0.9.86，纯 JVM 可单测，无 Android 依赖）。
 *
 * 结构：
 * 1) 打开剪贴板时面板从键盘区域顶部开始铺满整块键盘区（含原候选栏折叠区），
 *    原键盘工具栏（CandidateBar）隐藏，[overlayTopMarginPx] 打开时为 0；
 * 2) 面板基底直接复用键盘面板背景（同一 glass tint / opacity / backdrop blur / 圆角与左右边距），
 *    本面板不再绘制独立底色，只保留内容（[USES_KEYBOARD_PANEL_BACKGROUND]）；
 * 3) 顶部第一行：返回箭头 + 居中标题「剪贴板」+ 列表/批量管理图标 + 设置齿轮（无「常用语」分段）；
 * 4) 第二行计数：`N/99999`（当前条目数 / 展示上限）；
 * 5) 列表：首屏最多 5 张独立圆角卡片，超出上下滑动并提示「↓ 还有 N 条，下滑查看」。
 */
object ClipPanelPolicy {
    /** 首屏最多展示的条目数 */
    const val MAX_VISIBLE_ROWS = 5

    /** 旧版固定卡片行高（dp），保留以兼容既有策略调用方 / 单测 */
    const val ROW_STRIDE_DP = 62

    /** 卡片上下间距（dp） */
    const val CARD_GAP_DP = 4

    /** 计数行展示的容量上限（参考图口径：N/99999） */
    const val CAPACITY = 99999

    /** 剪贴板面板不自己画底：基底使用键盘同一块 panel 背景（NativeInputView 容器 panelDrawable） */
    const val USES_KEYBOARD_PANEL_BACKGROUND = false

    /** 顶部标题（不再有「常用语」分段标签） */
    const val TITLE = "剪贴板"

    /** 是否展示「常用语」标签页入口：明确关闭 */
    const val HAS_PHRASES_TAB = false
    /** 剪贴板右上角只保留列表管理图标，不再显示设置（齿轮/太阳）图标及其点击区域。 */
    const val SHOWS_SETTINGS_ICON = false

    /** 实际可展示条目数（不超过上限） */
    fun visibleRows(total: Int, maxVisible: Int = MAX_VISIBLE_ROWS): Int =
        total.coerceAtLeast(0).coerceAtMost(maxVisible.coerceAtLeast(0))

    /** 是否还有需要滚动才能看到的条目 */
    fun hasMore(total: Int, maxVisible: Int = MAX_VISIBLE_ROWS): Boolean =
        total > maxVisible

    /** 底部「还有 N 条」提示文案；没有更多时返回空串 */
    fun moreLabel(total: Int, visible: Int = MAX_VISIBLE_ROWS): String {
        val rest = total - visible
        return if (rest > 0) "还有 $rest 条，下滑查看" else ""
    }

    /** 第二行计数文案：`N/99999` */
    fun countLabel(count: Int): String = "${count.coerceAtLeast(0)}/$CAPACITY"

    /**
     * 覆盖层顶部边距（px）：打开剪贴板时从 0 开始盖住整块面板（含原候选栏折叠区），
     * 关闭后恢复 [foldedPx]，让候选栏回到键盘顶部。
     */
    fun overlayTopMarginPx(foldedPx: Int, open: Boolean): Int =
        if (open) 0 else foldedPx.coerceAtLeast(0)

    /** 打开剪贴板时原键盘表面（候选栏工具栏 + 键区）是否必须隐藏 */
    fun hidesKeyboardSurface(open: Boolean): Boolean = open

    /**
     * 滚动区域高度：最多 [maxVisible] 行；可用高度不足时按整行数收缩；
     * 条目不足 [maxVisible] 时按实际条目数收缩（不留大片空白）。
     */
    fun scrollHeightPx(
        availablePx: Int,
        stridePx: Int,
        total: Int,
        maxVisible: Int = MAX_VISIBLE_ROWS
    ): Int {
        if (stridePx <= 0 || availablePx <= 0 || total <= 0) return 0
        val wanted = visibleRows(total, maxVisible)
        val fits = availablePx / stridePx
        val rows = minOf(wanted, fits)
        return rows * stridePx
    }

    /**
     * 按可用高度均分 5 张卡片得到单张槽位高度（px）：首屏恰好铺满 5 张卡片，
     * 高度较矮的机型也不会只露出 3~4 张。
     */
    fun cardSlotPx(availablePx: Int, maxVisible: Int = MAX_VISIBLE_ROWS): Int {
        if (availablePx <= 0 || maxVisible <= 0) return 0
        return availablePx / maxVisible
    }

    /** 卡片文本预览行数：展开查看全文时放开，否则按卡片高度自适应 1~2 行 */
    fun previewMaxLines(cardHeightDp: Float, expanded: Boolean): Int = when {
        expanded -> 24
        cardHeightDp >= 30f -> 2
        else -> 1
    }

    /**
     * 竖向布局：标题栏 [0, headerBottom)，列表 [listTop, listTop + listHeight)，
     * 底部提示从 footerTop 开始。列表永远从标题栏下沿开始（[VerticalLayout.overlaps] 恒为 false）。
     */
    data class VerticalLayout(
        val headerBottom: Int,
        val listTop: Int,
        val listHeight: Int,
        val footerHeight: Int,
        val footerTop: Int
    ) {
        /** 列表是否与标题栏重叠（按构造恒为 false，保留为可断言的布局不变量） */
        val overlaps: Boolean get() = listTop < headerBottom
        val totalHeight: Int get() = footerTop + footerHeight
    }

    fun layout(
        panelHeightPx: Int,
        headerHeightPx: Int,
        footerHeightPx: Int,
        stridePx: Int,
        totalItems: Int,
        maxVisible: Int = MAX_VISIBLE_ROWS
    ): VerticalLayout {
        val header = headerHeightPx.coerceAtLeast(0)
        val footer = footerHeightPx.coerceAtLeast(0)
        val available = (panelHeightPx - header - footer).coerceAtLeast(0)
        val listH = scrollHeightPx(available, stridePx, totalItems, maxVisible)
        val listTop = header
        val footerTop = listTop + listH
        return VerticalLayout(
            headerBottom = header,
            listTop = listTop,
            listHeight = listH,
            footerHeight = footer,
            footerTop = footerTop
        )
    }
}
