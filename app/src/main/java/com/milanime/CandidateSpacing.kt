package com.milanime

import kotlin.math.roundToInt

/**
 * 候选行可变宽度排布 / 横滑窗口 / 右侧固定锚点（纯 Kotlin，JVM 单测可覆盖，不依赖 Android）。
 *
 * 布局不变量：
 *  - 第一候选左起点恒等于 sidePad；相邻候选文字边缘间距一致（误差 ≤ 0.5px）；
 *  - 字号全局固定，槽位数放不下时按「实际文字宽度 + 统一最小间距」减槽位，绝不压缩字号/字距；
 *  - 展开箭头与竖直分隔线钉在候选行最右侧固定锚点，候选区域右边界 ≤ dividerX，
 *    箭头/竖线位置与候选数量、窗口 offset、字号全部解耦；
 *  - 横滑窗口 offset 钳制在 [0, max(0, total - slots)]，新候选集合重置为 0。
 */
object CandidateSpacing {

    /** 候选间最小间距（dp）；低于它则减少槽位数，不压缩文字 */
    const val MIN_SLOT_GAP_DP = 4f

    /** 候选间最大外扩间距（dp）：候选少时限制槽位外扩，避免文字飘到行中间；8 个单字时足够铺满一行 */
    const val MAX_SLOT_GAP_DP = 28f

    /** 竖线距屏幕右边距（dp）：固定锚点，不随候选数量/窗口偏移变化 */
    const val DIVIDER_RIGHT_DP = 40f

    /** 箭头中心距屏幕右边距（dp） */
    const val CHEVRON_RIGHT_DP = 24f

    /** 箭头热区半宽（dp） */
    const val CHEVRON_HALF_W_DP = 22f

    // ---------- 左右留白（dp，与候选栏共用：候选与预编辑统一左基准，不再贴屏幕最左边） ----------

    /**
     * 折叠态候选行左侧内边距（dp）：v0.9.92 按用户要求较原布局 20dp 整体左移 5dp 至 15dp。
     * 预编辑拼音与折叠候选文字各自从原左基准左移 5dp；展开首行直接复用折叠槽位，
     * 后续行按首行槽位左缘流式排布。
     */
    const val SIDE_PAD_DP = 15f

    /** 折叠态预编辑行左侧基准（dp）：同样由原 20dp 左移 5dp 至 15dp（与折叠候选文字保持原对齐关系） */
    const val PREEDIT_LEFT_DP = 15f

    // ---------- 候选栏纵向尺寸（dp，与 CandidateBar 共用，杜绝预编辑行/候选行坐标漂移） ----------

    /** 候选栏顶部留白（dp）：v0.9.86 紧凑化（总高 56.14 → 45.4dp） */
    const val TOP_PAD_DP = 2f

    /** 预编辑行（拼音行）高度（dp）：紧凑单行，小字号轻量显示，不再占一整行高度 */
    const val PREEDIT_ROW_DP = 14f

    /** 候选行高度（dp）：候选文字与右侧展开/收起箭头都以此行垂直居中 */
    const val CANDIDATE_ROW_DP = 28f

    /** 底部留白（dp） */
    const val BOTTOM_PAD_DP = 1.4f

    /** 预编辑文字基线距候选栏顶部的偏移（dp） */
    const val PREEDIT_BASELINE_DP = 9.4f

    /** 预编辑行 top（px） */
    fun preeditRowTopPx(density: Float): Float = TOP_PAD_DP * density

    /**
     * v0.9.94：候选栏第一行候选文字与右侧图标（展开/收起箭头、工具栏、联想收起）相对 v0.9.93 上移 2dp。
     * v0.9.93 首行中心在 30dp；新中心为 28dp，槽位 top=28-28/2=14dp、bottom=42dp，命中区域随中心同步上移。
     * 折叠栏总高（45.4dp）、预编辑行坐标、键盘高度与键帽映射均不变，因此只是首行离键盘更远（上移 2dp）。
     */
    const val CANDIDATE_ROW_CENTER_SHIFT_DP = -2f

    /** 候选行 top（px）：由中心 [CANDIDATE_ROW_CENTER_DP] 与固定行高推出（14dp），不再写死等于预编辑行 bottom */
    fun candidateRowTopPx(density: Float): Float =
        (CANDIDATE_ROW_CENTER_DP - CANDIDATE_ROW_DP / 2f) * density

    /** 预编辑文字基线 y（px）：预编辑行独立计算，紧贴候选行上方 */
    fun preeditBaselinePx(density: Float): Float =
        preeditRowTopPx(density) + PREEDIT_BASELINE_DP * density

    /** 折叠态候选栏总高度（dp）：保持 45.4dp 不变（首行上移后底部余量相应多 2dp，键盘不被推动） */
    fun foldedBarHeightDp(): Float =
        TOP_PAD_DP + PREEDIT_ROW_DP + CANDIDATE_ROW_DP + BOTTOM_PAD_DP

    /** 预编辑行垂直中心（px） */
    fun preeditRowCenterYPx(density: Float): Float =
        (TOP_PAD_DP + PREEDIT_ROW_DP / 2f) * density

    /** 候选行垂直中心（dp）：v0.9.93 为 topPad + 预编辑行 + 候选行/2 = 30dp；v0.9.94 上移 2dp 后 = 28dp */
    const val CANDIDATE_ROW_CENTER_DP = TOP_PAD_DP + PREEDIT_ROW_DP + CANDIDATE_ROW_DP / 2f +
        CANDIDATE_ROW_CENTER_SHIFT_DP

    /** 候选行垂直中心（px）：候选文字绘制中心（28dp） */
    fun candidateRowCenterYPx(density: Float): Float = CANDIDATE_ROW_CENTER_DP * density

    /**
     * v0.9.121：候选栏图标（展开/收起箭头、工具栏三图标、联想态收起按钮）仍在候选行内，
     * 视觉绘制中心较候选文字光学校正上移 2dp（28dp→26dp）；槽位/热区矩形保持原 28dp 中心不变，
     * 避免改变点击命中与展开网格布局。
     */
    const val CANDIDATE_ICON_OFFSET_Y_DP = -2f
    const val CANDIDATE_ICON_CENTER_DP = CANDIDATE_ROW_CENTER_DP + CANDIDATE_ICON_OFFSET_Y_DP
    fun candidateIconCenterYPx(density: Float): Float = CANDIDATE_ICON_CENTER_DP * density

    /** 折叠态候选栏总高度（px）：topPad + 预编辑行 + 候选行 + bottomPad */
    fun foldedBarHeightPx(density: Float): Float =
        foldedBarHeightDp() * density

    /**
     * 折叠态候选栏的右侧固定锚点：rect.top 恒 = 候选行 top（[candidateRowTopPx]），
     * 绝不使用 contentTop 的别名或预编辑行 top；箭头中心 y 与候选文字垂直中心 [candidateRowCenterYPx] 完全一致。
     */
    fun foldedBarChevronAnchor(
        widthPx: Float,
        density: Float,
        dividerRightDp: Float = DIVIDER_RIGHT_DP,
        chevronRightDp: Float = CHEVRON_RIGHT_DP,
        chevronHalfWDp: Float = CHEVRON_HALF_W_DP
    ): AnchorGeom = slotFixedChevronRect(
        widthPx = widthPx,
        density = density,
        rowTop = candidateRowTopPx(density),
        rowH = CANDIDATE_ROW_DP,
        dividerRightDp = dividerRightDp,
        chevronRightDp = chevronRightDp,
        chevronHalfWDp = chevronHalfWDp
    )

    // ---------- 槽位数（按文字宽度 + 统一最小间距递减） ----------

    /**
     * 在固定字号、统一最小间距下，前 n 个候选能否放进 availablePx。
     */
    fun fits(textWidthsPx: FloatArray, visible: Int, availablePx: Float, density: Float): Boolean {
        if (visible <= 0) return true
        var total = 0f
        for (i in 0 until minOf(visible, textWidthsPx.size)) total += textWidthsPx[i]
        val gaps = (visible - 1) * MIN_SLOT_GAP_DP * density
        return total + gaps <= availablePx + 0.5f * density
    }

    /**
     * 给定候选文字宽度、可用宽度与槽位上限，返回实际一屏槽位数（1..limit）。
     * 宽度放不下时继续减槽，不压缩字号；返回 0 不可能（至少保留 1 个槽位由调用方兜底）。
     */
    fun slotCountForWidths(
        widthsPx: FloatArray,
        availablePx: Float,
        minGapPx: Float,
        limit: Int
    ): Int = slotCountForWidthsRange(widthsPx, widthsPx.size, availablePx, minGapPx, limit)

    /** v0.9.129：只统计前 `count` 个宽度，供联想槽位计算免去每键复制一份 head FloatArray。 */
    fun slotCountForWidthsRange(
        widthsPx: FloatArray,
        count: Int,
        availablePx: Float,
        minGapPx: Float,
        limit: Int
    ): Int {
        val upper = minOf(limit, count, widthsPx.size).coerceAtLeast(1)
        for (n in upper downTo 1) {
            var sum = 0f
            for (i in 0 until n) sum += widthsPx[i]
            if (sum + (n - 1) * minGapPx <= availablePx + 0.5f) return n
        }
        return 1
    }

    // ---------- 候选行槽位几何（等距、首字贴左起点、间距均匀） ----------

    /** 单个槽位几何（px）：命中/裁剪边界与文字中心、文字宽 */
    data class SlotGeom(
        val left: Float,
        val right: Float,
        val centerX: Float,
        val textWidth: Float
    )

    /**
     * 排布一屏可见候选。
     *
     * @param widthsPx   可见窗口内各候选文字宽度（px）
     * @param availablePx 候选区域可用宽度（px），即 sidePad 到 dividerX（或右边距）
     * @param sidePadPx  第一候选左起点（px）
     * @param minGapPx   候选间最小间距（px）
     * @param maxGapPx   候选间最大间距（px），限制候选少时槽位外扩幅度
     */
    fun layoutRow(
        widthsPx: FloatArray,
        availablePx: Float,
        sidePadPx: Float,
        minGapPx: Float,
        maxGapPx: Float
    ): List<SlotGeom> {
        val n = widthsPx.size
        if (n == 0) return emptyList()
        val textSum = widthsPx.sum()
        val gap = if (n == 1) 0f else
            minOf(maxGapPx, maxOf(minGapPx, (availablePx - textSum) / (n - 1)))
        // availablePx 是「sidePad 到分隔线」的可用宽度：右边界坐标 = sidePadPx + availablePx
        val rightLimit = sidePadPx + availablePx
        val out = ArrayList<SlotGeom>(n)
        var x = sidePadPx
        for (i in 0 until n) {
            val w = widthsPx[i]
            val halfGap = gap / 2f
            val left = (x - halfGap).coerceAtLeast(sidePadPx)
            val right = (x + w + halfGap).coerceAtMost(rightLimit)
            out += SlotGeom(left, right, x + w / 2f, w)
            x += w + gap
        }
        return out
    }

    /**
     * 候选文字的实际左边缘 x（px）：槽位文字以 centerX 居中绘制，左边缘 = centerX - 文字宽/2。
     * 折叠态首个候选必须严格从 PREEDIT_LEFT_DP（与预编辑同一基准，v0.9.92 为 15dp）开始，不能因槽位命中框
     * 的 left 被外层 padding 钳制而把文字中心右移。
     */
    fun textLeftPx(geom: SlotGeom, textWidthPx: Float): Float = geom.centerX - textWidthPx / 2f

    /**
     * 折叠候选行刚性排布：用固定间距 [gapPx] 把全部候选的全局左偏移一次算好。
     * 横滑时整行只做整体平移（不按窗口重排），因此任意两项间相对偏移在滑动/惯性/吸附全程不变。
     */
    fun rigidRowOffsets(widthsPx: FloatArray, gapPx: Float): FloatArray {
        val out = FloatArray(widthsPx.size)
        rigidRowOffsetsInto(widthsPx, gapPx, out)
        return out
    }

    /** v0.9.129：写入已有数组，候选栏逐键复用同一份偏移缓冲，避免每键分配 FloatArray。 */
    fun rigidRowOffsetsInto(widthsPx: FloatArray, gapPx: Float, out: FloatArray) {
        val n = minOf(widthsPx.size, out.size)
        if (n == 0) return
        out[0] = 0f
        for (i in 1 until n) out[i] = out[i - 1] + widthsPx[i - 1] + gapPx
    }

    /** 折叠态候选行前 [limit] 个候选的槽位几何：左基准 + 刚性偏移；展开态首行直接复用同一几何。 */
    fun foldedFirstRowGeom(
        widthsPx: FloatArray,
        leftBasePx: Float,
        gapPx: Float,
        limit: Int
    ): List<SlotGeom> {
        val offsets = rigidRowOffsets(widthsPx, gapPx)
        val n = minOf(limit, widthsPx.size)
        val out = ArrayList<SlotGeom>(n)
        for (i in 0 until n) {
            val l = leftBasePx + offsets[i]
            val r = l + widthsPx[i]
            out += SlotGeom(l, r, (l + r) / 2f, widthsPx[i])
        }
        return out
    }

    /** 折叠行固定间距：按首屏可见槽位在最宽可用区域内均匀铺开（限制 MIN/MAX），之后整行不再变化 */
    fun fixedRowGapPx(widthsPx: FloatArray, slots: Int, availablePx: Float, minGapPx: Float, maxGapPx: Float): Float {
        if (slots <= 1 || widthsPx.isEmpty()) return minGapPx
        // 唯一固定间距常量 CAND_ROW_GAP_DP（19dp）对应的像素值由调用方 density 缩放传入；
        // 不随首候选字数/候选集长度/前 slots 宽度和跳变。
        return minOf(maxGapPx, maxOf(minGapPx, PreferenceRules.CAND_ROW_GAP_DP))
    }

    /** 内容滚到 [scrollPx] 时，左基准应吸附到的候选 offset（全局左偏移最接近 scroll 者） */
    fun nearestRowOffset(scrollPx: Float, offsetsPx: FloatArray, total: Int, slots: Int): Int {
        val maxOff = maxOffset(total, slots)
        if (offsetsPx.isEmpty() || maxOff <= 0) return 0
        var best = 0
        var bestDist = Float.MAX_VALUE
        for (off in 0..minOf(maxOff, offsetsPx.size - 1)) {
            val d = kotlin.math.abs(offsetsPx[off] - scrollPx)
            if (d < bestDist) { bestDist = d; best = off }
        }
        return best
    }

    /** 刚性整行的屏幕槽位左边界：首基准 + 全局偏移[i] - 全局偏移[rowOffset]（未叠加拖动 shift） */
    fun rigidSlotLeftPx(baseLeftPx: Float, offsetsPx: FloatArray, index: Int, rowOffset: Int): Float {
        if (offsetsPx.isEmpty()) return baseLeftPx
        val ci = index.coerceIn(0, offsetsPx.size - 1)
        val co = rowOffset.coerceIn(0, offsetsPx.size - 1)
        return baseLeftPx + offsetsPx[ci] - offsetsPx[co]
    }

    // ---------- 横滑窗口 offset ----------

    /** 最大可见窗口偏移：候选总数减去一屏槽位数，非负 */
    fun maxOffset(total: Int, slots: Int): Int = (total - slots).coerceAtLeast(0)

    /** 把 offset 钳制到 [0, max(0, total - slots)] */
    fun clampOffset(offset: Int, total: Int, slots: Int): Int =
        offset.coerceIn(0, maxOffset(total, slots))

    /**
     * 水平拖拽后的新 offset。
     *
     * @param dxPx    本次拖拽水平位移（px）：手指左滑 dx<0 → 窗口翻到后面（offset+）
     * @param stepPx  单槽步长（px），按位移比例换算翻页数
     */
    fun swipeOffsetStep(
        dxPx: Float,
        stepPx: Float,
        total: Int,
        slots: Int,
        offset: Int
    ): Int {
        if (stepPx <= 0f) return clampOffset(offset, total, slots)
        val delta = (-dxPx / stepPx).roundToInt()
        return clampOffset(offset + delta, total, slots)
    }

    // ---------- 折叠态连续横滑（跟手位移 / 边界阻尼 / 惯性目标） ----------

    /** 越界拖拽阻尼系数：超出首/尾边界后只跟手 35%，松手回弹到边界 */
    const val OVERSCROLL_RESISTANCE = 0.35f

    /** 惯性最小触发速度（px/s）：低于它只做最近槽位吸附 */
    const val FLING_MIN_VELOCITY_PX = 220f

    /** 惯性速度折算为窗口位移的比例（px/s → px） */
    const val FLING_FACTOR = 0.16f

    /**
     * 手指横滑对应的内容滚动像素：手指左移（currentX < downX）→ 滚动值增大（露出后面的候选）。
     * 严格 1:1 跟手（内容位移 = 手指位移），超出 [0, maxOffset*step] 时按 [resistance] 阻尼。
     */
    fun dragScrollPx(
        downX: Float,
        currentX: Float,
        startOffset: Int,
        stepPx: Float,
        total: Int,
        slots: Int,
        resistance: Float = OVERSCROLL_RESISTANCE
    ): Float {
        if (stepPx <= 0f) return 0f
        val maxScroll = maxOffset(total, slots) * stepPx
        val raw = startOffset.coerceAtLeast(0) * stepPx - (currentX - downX)
        return when {
            raw < 0f -> raw * resistance
            raw > maxScroll -> maxScroll + (raw - maxScroll) * resistance
            else -> raw
        }
    }

    /** 由滚动像素（经阻尼）求当前整数窗口 offset（floor 后钳制到 [0, maxOffset]） */
    fun offsetForScroll(scrollPx: Float, stepPx: Float, total: Int, slots: Int): Int {
        if (stepPx <= 0f) return 0
        val raw = kotlin.math.floor((scrollPx / stepPx).toDouble()).toInt()
        return raw.coerceIn(0, maxOffset(total, slots))
    }

    /**
     * 候选层需要平移的剩余像素：视觉位移 = offset*step + shiftPx == scrollPx（边界回弹时 shift 可负），
     * 让候选文字逐像素跟随手指，而不是拖满一整格才跳一次。
     */
    fun shiftPxForScroll(scrollPx: Float, offset: Int, stepPx: Float): Float =
        scrollPx - offset * stepPx

    /** 折叠态是否应进入候选横滑：非展开、按下候选、候选多于可见槽位、且横向位移大于纵向 */
    /** 折叠候选栏开始横滑所需的最小水平位移（dp）：远大于触摸 tap slop，避免点候选时轻微抖动被当成横滑而吞掉点选 */
    const val ROW_SWIPE_START_DP = 8f

    fun shouldBeginRowSwipe(
        expanded: Boolean,
        downIsSelect: Boolean,
        total: Int,
        slots: Int,
        absDx: Float,
        absDy: Float,
        swipeSlopPx: Float = 0f
    ): Boolean = !expanded && downIsSelect && total > slots &&
        absDx >= swipeSlopPx && absDx > absDy

    /** 折叠态窗口内第 slotInWindow 个可见候选对应的全局候选下标（与 rowOffset 相加，命中/绘制共用） */
    fun windowGlobalIndex(rowOffset: Int, slotInWindow: Int): Int = rowOffset + slotInWindow

    /** 处于横滑翻页手势（rowPaging）时抬手一律不上屏候选（避免横滑误触选词） */
    fun swipeSuppressesSelection(rowPaging: Boolean): Boolean = rowPaging

    /**
     * 松手后的目标窗口 offset（惯性 + 吸附）：
     * - 速度低于 [minVelocity]：吸附到 scrollPx 最近的整数槽位；
     * - 速度足够：按 [scrollVelocity] 预测滑过若干槽位再吸附，钳制在 [0, maxOffset]。
     * @param velocityXPxPerSec 手指水平速度（右正左负；左滑 → 窗口 offset 增大）
     */
    fun flingTargetOffset(
        scrollPx: Float,
        velocityXPxPerSec: Float,
        stepPx: Float,
        total: Int,
        slots: Int,
        factor: Float = FLING_FACTOR,
        minVelocity: Float = FLING_MIN_VELOCITY_PX
    ): Int {
        if (stepPx <= 0f) return 0
        val maxOff = maxOffset(total, slots)
        if (maxOff <= 0) return 0
        val base = scrollPx / stepPx
        if (kotlin.math.abs(velocityXPxPerSec) < minVelocity) {
            return base.roundToInt().coerceIn(0, maxOff)
        }
        // 手指左滑 velocity<0 → scrollVelocity>0 → 窗口后移
        val scrollVelocity = -velocityXPxPerSec
        val predicted = base + (scrollVelocity * factor / stepPx).roundToInt()
        return predicted.roundToInt().coerceIn(0, maxOff)
    }

    /** 松手目标槽位（手指速度符号约定：左滑为负/右滑为正），供 CandidateBar 与单测共用，避免调用处再次取反。 */
    fun rowFlingTargetFromFinger(startScrollPx: Float, fingerVelocityXPxPerSec: Float, stepPx: Float, total: Int, slots: Int): Int =
        flingTargetOffset(startScrollPx, fingerVelocityXPxPerSec, stepPx, total, slots)

    // ---------- 右侧固定锚点：竖线 + 展开/收起箭头 ----------

    /** 右侧固定锚点几何（px）：竖线 x、箭头中心 x、箭头热区矩形 [left, top, right, bottom] */
    data class AnchorGeom(
        val dividerX: Float,
        val chevronCx: Float,
        val chevronRectLeft: Float,
        val chevronRectTop: Float,
        val chevronRectRight: Float,
        val chevronRectBottom: Float
    ) {
        /** 箭头热区右边界（恒等于面板宽） */
        val chevronRectWidth: Float get() = chevronRectRight - chevronRectLeft
    }

    /**
     * 计算候选行最右侧的竖线与箭头固定矩形。
     *
     * 不变量：rect.right == widthPx；中心 x == widthPx - chevronRightDp*density；
     * top == rowTop（落在候选行内，绝不进入预编辑行 [topPad, rowTop)）；
     * dividerX == widthPx - dividerRightDp*density。
     */
    fun slotFixedChevronRect(
        widthPx: Float,
        density: Float,
        rowTop: Float,
        rowH: Float,
        dividerRightDp: Float = DIVIDER_RIGHT_DP,
        chevronRightDp: Float = CHEVRON_RIGHT_DP,
        chevronHalfWDp: Float = CHEVRON_HALF_W_DP
    ): AnchorGeom {
        val dividerX = widthPx - dividerRightDp * density
        val cx = widthPx - chevronRightDp * density
        val halfW = chevronHalfWDp * density
        return AnchorGeom(
            dividerX = dividerX,
            chevronCx = cx,
            chevronRectLeft = cx - halfW,
            chevronRectTop = rowTop,
            chevronRectRight = cx + halfW,
            chevronRectBottom = rowTop + rowH * density
        )
    }

    /** 候选槽位是否越过竖线/箭头区域（热区允许与竖线压线相交；候选区右边界必须 ≤ dividerX） */
    fun anchorIntersectsSlot(anchor: AnchorGeom, slotLeft: Float, slotRight: Float): Boolean =
        slotRight > anchor.dividerX + 0.01f && slotLeft < anchor.chevronRectRight

    /** 折叠态横滑绘制偏移为 -shiftPx 时，把触点 x 还原到未平移的槽位坐标系。 */
    fun hitContentX(x: Float, shiftPx: Float): Float = x + shiftPx

    /** 联想态（preedit 为空、有联想候选）只保留收起键盘按钮（TOOL_HIDE=2），不恢复齿轮/剪贴板。 */
    fun predictionToolIds(): List<Int> = listOf(2)
    fun showsToolbar(preeditEmpty: Boolean, prediction: Boolean, candidatesEmpty: Boolean): Boolean =
        preeditEmpty && (candidatesEmpty || prediction)

    /** 联想态右侧「收起键盘」按钮：与候选行垂直居中；候选右边界必须停在其圆左缘外 8dp。 */
    const val PREDICTION_HIDE_TOOL_EDGE_RIGHT_DP = 32f
    const val PREDICTION_HIDE_TOOL_RADIUS_DP = 15.7f
    const val PREDICTION_HIDE_SAFE_GAP_DP = 8f
    fun predictionHideCenterX(widthPx: Float, density: Float): Float = widthPx - PREDICTION_HIDE_TOOL_EDGE_RIGHT_DP * density
    /** v0.9.94：联想态收起按钮与首行候选文字实际绘制 centerY（28dp，v0.9.93 的 30dp 上移 2dp）同一行 */
    fun predictionHideCenterY(density: Float): Float = candidateRowCenterYPx(density)
    fun predictionCandidateRightLimitPx(widthPx: Float, density: Float): Float =
        predictionHideCenterX(widthPx, density) - PREDICTION_HIDE_TOOL_RADIUS_DP * density - PREDICTION_HIDE_SAFE_GAP_DP * density
    fun predictionHideHitRightSafe(hideCx: Float, hideCy: Float, radiusPx: Float, slotRight: Float, slotTop: Float, slotBottom: Float): Boolean =
        slotRight <= hideCx - radiusPx - 0.01f && slotTop < hideCy && slotBottom > hideCy

    /** 折叠态工具栏统一几何（唯一真源）：CandidateBar 槽位与命中测试、单测必须共用。 */
    const val TOOLBAR_EDGE_LEFT_DP = 31.4f
    const val TOOLBAR_EDGE_RIGHT_DP = 32f
    const val TOOLBAR_GAP_CLIPBOARD_TO_HIDE_DP = 42.6f
    const val TOOLBAR_HALF_SIZE_DP = 19.7f
    const val TOOLBAR_HIT_TOLERANCE_DP = 12f
    /** v0.9.94：工具栏/收起等全部候选栏图标与首行文字中心一致（28dp；v0.9.93 为 30dp，上移 2dp），命中区域使用同一 y */
    fun toolbarCenterYAt(density: Float): Float = candidateRowCenterYPx(density)
    fun toolbarSettingsCenterX(widthPx: Float, density: Float): Float = TOOLBAR_EDGE_LEFT_DP * density
    fun toolbarHideCenterX(widthPx: Float, density: Float): Float = widthPx - TOOLBAR_EDGE_RIGHT_DP * density
    fun toolbarClipboardCenterX(widthPx: Float, density: Float): Float =
        widthPx - (TOOLBAR_EDGE_RIGHT_DP + TOOLBAR_GAP_CLIPBOARD_TO_HIDE_DP) * density
    /** v0.9.232：右侧多一个「本地工具/文本编辑」入口（TOOL_TOOLS=3），与剪贴板同距 42.6dp。 */
    fun toolbarToolsCenterX(widthPx: Float, density: Float): Float =
        widthPx - (TOOLBAR_EDGE_RIGHT_DP + TOOLBAR_GAP_CLIPBOARD_TO_HIDE_DP * 2f) * density

    /** 按与 CandidateBar.toolbarSlots 相同的中心/半径判定工具栏命中，供全链路单测锁定（TOOL_SETTINGS=0,CLIPBOARD=1,HIDE=2,TOOLS=3）。 */
    fun toolbarToolAt(x: Float, y: Float, widthPx: Float, density: Float): Int {
        val cy = toolbarCenterYAt(density)
        val half = (15.7f + 4f) * density // toolSize/2 + 4dp，与 CandidateBar.toolbarSlots 一致
        fun inside(cx: Float) = kotlin.math.abs(x - cx) <= half && kotlin.math.abs(y - cy) <= half
        if (inside(toolbarClipboardCenterX(widthPx, density))) return 1
        if (inside(toolbarHideCenterX(widthPx, density))) return 2
        if (inside(toolbarToolsCenterX(widthPx, density))) return 3
        if (inside(toolbarSettingsCenterX(widthPx, density))) return 0
        return -1
    }

    /** 工具栏带中心命中（按 x 距离最近中心，不依赖 rect 包含/重叠/顺序），容错 24dp。 */
    fun toolbarToolNearest(x: Float, y: Float, widthPx: Float, density: Float): Int {
        val cy = toolbarCenterYAt(density)
        if (kotlin.math.abs(y - cy) > 24f * density) return -1
        val centers = intArrayOf(0, 3, 1, 2) to floatArrayOf(
            toolbarSettingsCenterX(widthPx, density),
            toolbarToolsCenterX(widthPx, density),
            toolbarClipboardCenterX(widthPx, density),
            toolbarHideCenterX(widthPx, density)
        )
        var best = -1
        var bestD = Float.MAX_VALUE
        for (i in centers.first.indices) {
            val d = kotlin.math.abs(x - centers.second[i])
            if (d < bestD) { bestD = d; best = centers.first[i] }
        }
        return if (bestD <= 26f * density) best else -1
    }

    /**
     * 联想态候选行几何：按「收起按钮安全右缘」算实际可用宽，用固定 gap 求槽位数（放不下就少显示一个，
     * 绝不事后 clamp/clip 截断文字），再全行刚性排布，保证每个槽位 left/right 完整容纳文字宽且 right ≤ rightLimit。
     */
    fun predictionSlotCount(
        widthsPx: FloatArray,
        usablePx: Float,
        gapPx: Float,
        maxVisible: Int
    ): Int {
        if (widthsPx.isEmpty()) return 0
        val limit = minOf(maxVisible, widthsPx.size)
        return slotCountForWidthsRange(widthsPx, limit, usablePx, gapPx, limit)
    }

    fun predictionRowGeom(
        widthsPx: FloatArray,
        usablePx: Float,
        leftBasePx: Float,
        rightLimitPx: Float,
        gapPx: Float,
        maxVisible: Int
    ): List<SlotGeom> {
        if (widthsPx.isEmpty()) return emptyList()
        val n = predictionSlotCount(widthsPx, usablePx, gapPx, maxVisible)
        val offsets = rigidRowOffsets(widthsPx, gapPx)
        val out = ArrayList<SlotGeom>(n)
        for (i in 0 until n) {
            val l = leftBasePx + offsets[i]
            val r = l + widthsPx[i]
            if (r > rightLimitPx + 0.01f) break
            out += SlotGeom(l, r, (l + r) / 2f, widthsPx[i])
        }
        return out
    }

    data class IndexedSlotGeom(val index: Int, val geom: SlotGeom)

    /**
     * 联想态横向窗口（v0.9.93 修复「联想词滑不动」）：
     * 与组字态一致使用 rowOffset + rigidRowOffsets + 拖动平移；返回当前窗口内每个候选的全局下标与槽位，
     * 松手吸附到新 rowOffset 后窗口真实前进到后续联想词，点选使用全局 index（选词映射不变）。
     * 候选右缘超过收起按钮安全线时跳过该槽（绝不裁字），首屏由 predictionSlotCount 保证完整容纳。
     */
    fun predictionWindowSlots(
        widthsPx: FloatArray,
        rowOffset: Int,
        slots: Int,
        leftBasePx: Float,
        rightLimitPx: Float,
        gapPx: Float,
        dragging: Boolean
    ): List<IndexedSlotGeom> {
        if (widthsPx.isEmpty() || slots <= 0) return emptyList()
        val total = widthsPx.size
        val off = rowOffset.coerceIn(0, (total - slots).coerceAtLeast(0))
        val offsets = rigidRowOffsets(widthsPx, gapPx)
        val from = if (dragging) (off - 1).coerceAtLeast(0) else off
        val to = if (dragging) (off + slots).coerceAtMost(total - 1) else (off + slots - 1).coerceAtMost(total - 1)
        val out = ArrayList<IndexedSlotGeom>(to - from + 1)
        for (i in from..to) {
            val w = widthsPx[i]
            val l = rigidSlotLeftPx(leftBasePx, offsets, i, off)
            val r = l + w
            if (r > rightLimitPx + 0.01f) continue
            out += IndexedSlotGeom(i, SlotGeom(l, r, (l + r) / 2f, w))
        }
        return out
    }
}
