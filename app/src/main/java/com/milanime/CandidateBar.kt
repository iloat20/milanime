package com.milanime
import android.util.Log

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider

/**
 * 微信输入法「深色」一比一复刻候选栏：
 *  - 上一行：正在输入的拼音（如 ni'hao），左对齐，15dp 浅色字，末尾一根细光标；
 *  - 下一行：候选词。首次色板取 iOS 27 实测值（深/浅色候选文字、分隔线、动作蓝见 [KeyboardPalette]）；
 *    右侧一根 1dp 竖线分隔，再右侧一个「∨」，点它把全部候选（最多 40 个）展开为动态列数网格
 *    （首行沿用折叠态槽位，后续行同列排布，最多 8 列）；「收起」固定在展开箭头同一位置。
 *
 * 尺寸与配色全部取自参考图像素（1256px 宽截图，按 411dp 屏宽折算）。
 * 没有拼音也没有候选时展示空闲态工具栏，候选栏高度恒定，键盘不随之跳动。
 * 点击候选通过 OnSelectListener.onSelect(index) 回调，index 为当前展示列表下标。
 */
class CandidateBar(context: Context) : View(context) {

    /** 候选点击回调：index 为候选项在当前显示列表中的下标 */
    fun interface OnSelectListener {
        fun onSelect(index: Int)
    }

    var onSelectListener: OnSelectListener? = null

    /** 三个工具栏按钮各自独立回调（不共享索引/switch，彻底消除常量撞车）。 */
    var onSettingsClick: (() -> Unit)? = null
    var onClipboardClick: (() -> Unit)? = null
    var onHideClick: (() -> Unit)? = null
    private fun dispatchTool(tool: Int) {
        when (tool) {
            TOOL_SETTINGS -> onSettingsClick?.invoke()
            TOOL_CLIPBOARD -> onClipboardClick?.invoke()
            TOOL_HIDE -> onHideClick?.invoke()
            else -> Log.w("MilanimeBar", "未知工具按钮 tool=$tool，忽略")
        }
    }

    /** 折叠态固定显示几个候选（4~8，固定槽位宽度，不随候选长度伸缩） */
    private var maxVisible = 8
    fun setMaxVisible(n: Int) {
        val v = n.coerceIn(4, 8)
        if (maxVisible == v) return
        maxVisible = v
        invalidateSlots()
        requestLayout()
        invalidate()
    }

    /** 折叠态候选字号固定 19.0sp（产品决策）：全行统一字号，变化时重测宽度并重排槽位 */
    fun setCandTextSize(sp: Float) {
        val v = PreferenceRules.normalizeCandFontSp(sp)
        if (candTextSize == v) return
        candTextSize = v
        cachedWidthsTextSize = -1f
        invalidateSlots()
        requestLayout()
        invalidate()
    }

    /**
     * 设置展开网格的原生 Backdrop 模糊半径（px）。仅在 Android 17 QPR2+ 且液态玻璃开启时生效，
     * 覆盖在键盘上时实时模糊下方键帽；不支持的设备自动回退为不透明玻璃底色。
     */
    fun setBackdropBlur(radiusPx: Float) {
        val r = radiusPx.coerceAtLeast(0f)
        if (backdropRadiusPx == r) return
        backdropRadiusPx = r
        updateNativeBackdrop()
        invalidate()
    }

    private fun updateNativeBackdrop() {
        val action = BackdropPolicy.action(
            supported = NativeBackdrop.isSupported(),
            glassMode = glassMode,
            expanded = expanded,
            hasCandidates = candidates.isNotEmpty(),
            radiusPx = backdropRadiusPx,
            backdropApplied = backdropApplied
        )
        when (action) {
            BackdropAction.APPLY -> {
                val ok = NativeBackdrop.applyLiquidGlass(this, backdropRadiusPx, 1.18f)
                backdropApplied = ok
                if (!ok) NativeBackdrop.clear(this)
                shaderTouchX = -1e6f
                shaderTouchY = -1e6f
            }
            BackdropAction.CLEAR -> {
                NativeBackdrop.clear(this)
                backdropApplied = false
                shaderTouchX = -1e6f
                shaderTouchY = -1e6f
            }
            BackdropAction.NONE -> backdropApplied = false
        }
    }

    /**
     * v0.9.278：把触点写进展开态 Backdrop 的 RuntimeShader（只更新 uniform，不重建链）。
     * 触点移动超过 [SHADER_TOUCH_STEP_DP] 才更新并 invalidate，抬手 strength=0 清光斑；
     * 仅展开 + 玻璃 + Backdrop 已生效时有效，否则由 Canvas 格子高光兜底。
     */
    private fun updateShaderTouch(x: Float, y: Float, strength: Float, force: Boolean = false) {
        if (!expanded || !backdropApplied || !glassMode) return
        if (!force && strength > 0f) {
            val dx = x - shaderTouchX
            val dy = y - shaderTouchY
            val step = SHADER_TOUCH_STEP_DP * density
            if (dx * dx + dy * dy < step * step) return
        }
        shaderTouchX = x
        shaderTouchY = y
        if (NativeBackdrop.setTouch(this, x, y, strength)) invalidate()
    }


    // ---------- 状态 ----------

    private var preedit: String = ""
    /** v0.9.154：候选栏右侧正音/正字提示（如台州→tāi zhōu），空串不显示。 */
    private var cuoyinHint: String = ""
    private var candidates: List<String> = emptyList()
    private var expanded = false
    /**
     * 宿主（NativeInputView）注入：键盘实测高度 px。
     * 展开态自身高度 = 折叠栏高 + 键区高，由宿主布局决定，绝不吃父级 AT_MOST 的最大值
     * （IME 窗口是 WRAP_CONTENT，AT_MOST 可能是整屏高，直接照抄会把窗口撑成整屏）。
     */
    var expandedKeyboardHeight: (() -> Int)? = null

    /** 折叠态候选栏总高（px），宿主用它给底层键盘留出顶部偏移 */
    fun foldedHeightPx(): Int = ((topPad + preH + bottomPad + rowH) * density).toInt()
    /** 是否处于上屏后联想态（与组字候选区分，仅影响状态判断，不改变字号和样式） */
    private var prediction = false

    private var pressedKind = KIND_NONE
    private var pressedIndex = -1
    /** 本次按下的原始目标与落点：抬手容错、滑动选词与长按防误触都用这一组状态 */
    private var downKind = KIND_NONE
    /** 工具栏直通命中：ACTION_DOWN 记录 tool，ACTION_UP 按最近中心确认，不经过 rect/packHit/downIndex 链路 */
    private var toolbarDownTool = -1
    private var downIndex = -1
    private var downX = 0f
    private var downY = 0f
    private var movedBeyondSlop = false

    /** 展开网格滚动偏移（px）：网格高于键区覆盖段时上下滚动，钳制在 0..maxScroll */
    private var gridScrollY = 0f
    /** 本次触摸是否正在拖拽网格滚动（滚动手势抬手后不再触发选词） */
    private var gridScrolling = false
    /** 上一次 MOVE 的 y，供滚动拖拽计算增量 */
    private var lastTouchY = 0f
    /** 折叠态横滑窗口：当前可见窗口第一个候选的全局下标 */
    private var rowOffset = 0
    /** 折叠态水平翻页拖拽累计位移（px）与「本次手势已在翻页」标记 */
    private var rowDragAccum = 0f
    private var rowPaging = false
    /** 上一次 MOVE 的 x，供折叠态水平翻页累计增量 */
    private var lastTouchX = 0f
    /** 折叠态连续横滑：当前内容滚动像素（手指位移 1:1 跟手，越界阻尼） */
    private var rowDragScrollPx = 0f
    /** 候选层剩余平移像素：视觉位移 = rowOffset*step + rowDragShiftPx == rowDragScrollPx */
    private var rowDragShiftPx = 0f
    /** 每槽位步长（px），拖动开始时按可用宽/槽位数计算 */
    private var rowDragStepPx = 0f
    /** 起拖时的内容滚动像素（= rowOffset * step） */
    private var rowDragStartScrollPx = 0f
    /** 松手惯性/回弹动画 */
    private var rowFlingRunning = false
    private var rowFlingTarget = -1
    private var rowFlingStartScroll = 0f
    private var rowFlingTargetScroll = 0f
    private var rowFlingStartNs = 0L
    private var rowFlingDurationMs = 0
    private var rowFlingFramePosted = false
    private var velocityTracker: VelocityTracker? = null

    private val rowFlingRunnable = object : Runnable {
        override fun run() {
            rowFlingFramePosted = false
            if (!rowFlingRunning) return
            val slotsCount = activeWindowSlots()
            val elapsed = System.nanoTime() - rowFlingStartNs
            val s = RowFlingPolicy.offset(rowFlingStartScroll, rowFlingTargetScroll, elapsed, rowFlingDurationMs)
            applyRowScroll(s, slotsCount, applyResistance = false)
            if (elapsed < rowFlingDurationMs * 1_000_000L) {
                scheduleRowFlingFrame()
            } else {
                // 惯性自然衰减结束：精确停在目标槽位，此后不再二次吸附/回弹/移动。
                rowFlingRunning = false
                val offsets = rowOffsets(slotsCount)
                val target = rowFlingTarget.coerceIn(0, CandidateSpacing.maxOffset(candidates.size, slotsCount))
                rowOffset = target
                rowDragScrollPx = offsets.getOrElse(target) { 0f }
                rowDragShiftPx = 0f
                rowFlingTarget = -1
                invalidateSlots()
                invalidate(0, candidateRowTop.toInt().coerceAtLeast(0), width, height)
            }
        }
    }

    /** 每帧只登记一次 Choreographer 回调，避免 MOVE/重复调用造成同帧多次调度与重绘。 */
    private fun scheduleRowFlingFrame() {
        if (rowFlingFramePosted) return
        rowFlingFramePosted = true
        postOnAnimation(rowFlingRunnable)
    }

    private class Slot(val kind: Int, val index: Int, val rect: RectF)

    /** 槽位矩形缓存：只在候选/宽度/展开态变化时重建，onDraw 与触摸命中不再每帧分配 ArrayList/RectF */
    private var cachedSlots: List<Slot>? = null
    private var cachedSlotsWidth = -1
    private var cachedSlotMode = -1          // 0 折叠 1 展开
    private var cachedSlotCount = -1         // 折叠态槽位数
    private var cachedSlotVisible = -1       // 折叠态可见候选数
    private var cachedSlotChevron = false    // 折叠态是否显示展开箭头
    private var cachedSlotOffset = -1        // 折叠态横滑窗口偏移
    private var cachedSlotDragging = false   // 折叠态是否处于刚性平移中（需多带左右相邻槽位）
    private var cachedSlotTotal = -1         // 展开态候选总数
    private var cachedSlotsSource: List<String>? = null // 候选文字变化时槽位几何必须失效（可变槽宽）
    private var cachedPreeditWidth = -1f

    /** 候选文字宽度缓存：每批候选只 measureText 一次，供槽位数/箭头判定/网格列数复用 */
    private var cachedCandidateWidths = FloatArray(0)
    private var cachedWidthsSource: List<String>? = null
    private var cachedWidthsTextSize = -1f
    /** 横滑刚性整行全局偏移缓存：候选/字号/宽度/槽位数不变时复用，滑动过程零重排 */
    private var cachedRowOffsets = FloatArray(0)
    private var cachedRowOffsetsSource: List<String>? = null
    private var cachedRowOffsetsWidth = -1
    private var cachedRowOffsetsSlots = -1
    private var cachedRowOffsetsGap = 0f
    // 字号度量缓存：同一字号的 ascent/descent 只从 Paint 取一次，重绘候选时不再逐字调用
    private var metricSize = -1f
    private var metricBaselineOffset = 0f
    private fun baselineOffset(sizePx: Float): Float {
        if (metricSize != sizePx) {
            candPaint.textSize = sizePx
            metricBaselineOffset = -(candPaint.descent() + candPaint.ascent()) / 2f
            metricSize = sizePx
        }
        return metricBaselineOffset
    }

    private fun ensureCandidateWidths(): FloatArray {
        val sizePx = candTextSize * density
        if (cachedWidthsSource === candidates && cachedWidthsTextSize == sizePx) return cachedCandidateWidths
        val n = candidates.size
        // 必须与当前候选数精确同长：联想词/少候选若沿用旧的大数组，slotCountForWidths 和
        // fixedRowGapPx 会把尾部旧宽度计入，导致槽位数虚高、间距被压到最小而挤在一起。
        if (cachedCandidateWidths.size != n) cachedCandidateWidths = FloatArray(n)
        // 横滑窗口可能取到任意下标候选，整批全部测量一次；展开网格另有最长宽度缓存
        if (n > 0) {
            candPaint.textSize = sizePx
            for (i in 0 until n) cachedCandidateWidths[i] = candPaint.measureText(candidates[i])
        }
        cachedWidthsSource = candidates
        cachedWidthsTextSize = sizePx
        return cachedCandidateWidths
    }

    /** 折叠态刚性整行：全部候选宽度 + 一个固定间距 → 全局左偏移；滑动中绝不按窗口重算 */
    private fun rowOffsets(slotsCount: Int): FloatArray {
        val widths = ensureCandidateWidths()
        if (cachedRowOffsetsSource === candidates && cachedRowOffsetsWidth == width &&
            cachedRowOffsetsSlots == slotsCount && cachedRowOffsets.size == candidates.size) {
            return cachedRowOffsets
        }
        val gap = PreferenceRules.CAND_ROW_GAP_DP * density
        if (cachedRowOffsets.size != candidates.size) cachedRowOffsets = FloatArray(candidates.size)
        CandidateSpacing.rigidRowOffsetsInto(widths, gap, cachedRowOffsets)
        cachedRowOffsetsSource = candidates
        cachedRowOffsetsWidth = width
        cachedRowOffsetsSlots = slotsCount
        cachedRowOffsetsGap = gap
        return cachedRowOffsets
    }

    private fun rowPos(index: Int): Float {
        val slots = activeWindowSlots()
        val pos = rowOffsets(slots)
        if (pos.isEmpty()) return 0f
        return pos[index.coerceIn(0, pos.size - 1)]
    }

    private fun invalidateSlots() {
        cachedSlots = null
    }

    // ---------- 尺寸（dp，取自参考图） ----------

    private val density = resources.displayMetrics.density

    /** 候选栏触摸容错与滑选阈值：8dp */
    private val touchSlop = 8f * density

    /** 顶部留白 / 预编辑行高 / 候选行高 / 底部留白：统一定义在 CandidateSpacing，候选栏与单测共用同一套坐标 */
    private val topPad = CandidateSpacing.TOP_PAD_DP

    /** 拼音行高度 */
    private val preH = CandidateSpacing.PREEDIT_ROW_DP

    /** 候选行高度 */
    private val rowH = CandidateSpacing.CANDIDATE_ROW_DP

    /** 底部留白（与键盘顶部留白组合后，面板顶到首排键 216px @density3.5） */
    private val bottomPad = CandidateSpacing.BOTTOM_PAD_DP


    /** 左右留白（v0.9.92 折叠态较原 20dp 左移 5dp 至 15dp；展开网格列坐标独立计算） */
    private val sidePad = CandidateSpacing.SIDE_PAD_DP

    /** 拼音文字左边距：与候选行统一左基准 */
    private val preeditLeft = CandidateSpacing.PREEDIT_LEFT_DP

    // 右侧竖线/箭头锚点常量统一在 CandidateSpacing（DIVIDER_RIGHT_DP / CHEVRON_RIGHT_DP）

    private val gridRadius = 6f

    // ---------- 配色（取自参考图像素） ----------

    private val colorBg = KeyboardPalette.DARK_PLATTER
    private val colorText = KeyboardPalette.DARK_CANDIDATE_TEXT
    private val colorPreedit = KeyboardPalette.DARK_CANDIDATE_TEXT
    private val colorAccent = KeyboardPalette.DARK_ACTION_BLUE
    private val colorDivider = KeyboardPalette.DARK_DIVIDER
    private val colorChevron = ToolbarIconTone.DARK_CHEVRON_ARGB
    private val colorChip = KeyboardPalette.DARK_PREDICTION_CAPSULE

    // 液态玻璃：首选胶囊与展开网格也是透明玻璃体 + 1dp 亮边，面板底色由 ImeService 的容器画
    // 浅色液态玻璃配色：深色文字直接画在半透明面板上，强调色用更深的蓝保证对比度
    private val colorTextGlass = KeyboardPalette.LIGHT_CANDIDATE_TEXT
    private val colorSubGlass = KeyboardPalette.LIGHT_CANDIDATE_TEXT
    private val colorAccentGlass = KeyboardPalette.SYSTEM_ACTION_BLUE
    private val colorChevronGlass = ToolbarIconTone.GLASS_CHEVRON_ARGB
    private var glassMode = false
    /** 深色主题下的透明磨砂配色（与浅色玻璃区分：白字/白图标/半透明键帽） */
    private var darkTheme = false
    /** 原生 Backdrop 模糊半径（px）与当前是否已生效 */
    private var backdropRadiusPx = 0f
    private var backdropApplied = false
    /** v0.9.277：交互式玻璃高光（跟随触点，仅按下期间绘制）与最近触点坐标 */
    private val touchGlow = GlassTouchGlow()
    private var glowActive = false
    private var glowX = 0f
    private var glowY = 0f
    /** v0.9.278：shader 级交互高光——上次写入 uniform 的触点坐标（px），用于移动阈值节流 */
    private var shaderTouchX = -1e6f
    private var shaderTouchY = -1e6f

    // ---------- 画笔 ----------

    private val bgPaint = Paint().apply { color = colorBg }
    private val expandedBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chevronPath = Path()
    private val pressRect = RectF()
    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colorChip }
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1FFFFFFF }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorDivider
        strokeWidth = 1f * resources.displayMetrics.density
    }
    private val caretPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colorAccent }

    private val typefaceRegular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val typefaceMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val preeditPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorPreedit
        textAlign = Paint.Align.LEFT
        typeface = typefaceRegular
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorAccent
        textAlign = Paint.Align.RIGHT
        typeface = typefaceRegular
    }
    private val candPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorText
        textAlign = Paint.Align.CENTER
        typeface = typefaceMedium
    }
    private val firstPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorAccent
        textAlign = Paint.Align.CENTER
        typeface = typefaceMedium
    }
    private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = colorChevron
    }

    // 空闲态工具栏图标：与键盘同一套线稿风格，画在候选栏里，打字时自动隐藏
    private val toolShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val toolBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = KeyboardPalette.DARK_KEY_FUNCTION }
    private val toolBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val toolBgPressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3E3E3E.toInt() }
    private val toolStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = ToolbarIconTone.DARK_STROKE_ARGB
    }
    private val toolFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ToolbarIconTone.DARK_STROKE_ARGB }
    private val toolRect = RectF()
    private val toolPath = Path()
    /** 工具栏圆钮半径：参考图 110px 直径 @density3.5 = 31.4dp */
    private val toolRadius = 15.7f
    private val toolSize = 31.4f
    /** 圆钮圆心相对面板顶（候选栏坐标）高度：参考图 105px = 30dp */
    /** 工具栏图标视觉绘制中心：同处候选行，较候选文字中心上移 2dp（v0.9.121：26dp） */
    /** 圆钮圆心到左右屏幕边缘：参考图 110px / 112px */
    private val toolEdgeLeft = CandidateSpacing.TOOLBAR_EDGE_LEFT_DP
    private val toolEdgeRight = CandidateSpacing.TOOLBAR_EDGE_RIGHT_DP
    /** 剪贴板圆钮与右侧下拉圆钮的圆心距：参考图 149px = 42.6dp */
    private val toolGapClipboardToHide = CandidateSpacing.TOOLBAR_GAP_CLIPBOARD_TO_HIDE_DP

    /** 候选字号固定 19.0sp（产品决策，全行统一字号） */
    private var candTextSize = PreferenceRules.CAND_FONT_DEFAULT
    private val preTextSize = 11.5f
    private val gridTextSize = PreferenceRules.CAND_FONT_DEFAULT

    // 光标闪烁
    private val mainHandler = Handler(Looper.getMainLooper())
    private var caretOn = true
    /** 窗口是否可见：隐藏键盘期间彻底停掉光标定时器，避免后台空转耗电 */
    private var windowVisible = true
    private val caretRunnable = object : Runnable {
        override fun run() {
            if (preedit.isEmpty() || !windowVisible || !isAttachedToWindow) return
            caretOn = !caretOn
            // 只刷新光标小矩形，不再整栏重绘（避免空闲组字时周期性唤醒整栏绘制与模糊合成）
            invalidateCaret()
            mainHandler.postDelayed(this, CARET_BLINK_MS)
        }
    }
    /** onDraw 与 getClipBounds 求交，局部脏区时跳过无关拼音/候选槽位绘制 */
    private val drawClip = Rect()

    init {
        isClickable = true
        setBackgroundColor(colorBg)
        // 常驻显示：候选栏固定占住这块高度，打字时候选出现/消失不会让键盘整体跳动
        visibility = VISIBLE
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        restartCaretBlink()
    }

    /**
     * v0.9.276：展开态 Backdrop 要在布局成最终尺寸后再建链。此前只在 setExpanded() 里 apply，
     * 当时视图还是折叠高度，shader 的 viewSize/圆角/边缘带都按旧尺寸算，展开后背景模糊的
     * 圆角与折射带比例错位；尺寸变化后按新宽高重建（仅玻璃+展开+支持 QPR2 时才会真正重建）。
     */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if ((w != oldw || h != oldh) && w > 0 && h > 0 && glassMode && expanded) {
            updateNativeBackdrop()
        }
    }

    override fun onDetachedFromWindow() {
        if (backdropApplied) NativeBackdrop.clear(this)
        backdropApplied = false
        super.onDetachedFromWindow()
        // 停止全部视图/Handler 延迟任务：光标闪烁、状态收拢动效、行惯性/回弹 fling
        mainHandler.removeCallbacks(caretRunnable)
        removeCallbacks(rowFlingRunnable)
        rowFlingRunning = false
        rowFlingFramePosted = false
        pressedKind = KIND_NONE
        pressedIndex = -1
        windowVisible = false
    }

    private fun restartCaretBlink() {
        mainHandler.removeCallbacks(caretRunnable)
        caretOn = true
        if (windowVisible && preedit.isNotEmpty()) mainHandler.postDelayed(caretRunnable, CARET_BLINK_MS)
    }

    /** 由输入法服务在窗口显示/隐藏时调用：隐藏时停止闪烁定时器 */
    fun setWindowVisible(visible: Boolean) {
        if (windowVisible == visible) return
        windowVisible = visible
        if (visible) {
            restartCaretBlink()
        } else {
            mainHandler.removeCallbacks(caretRunnable)
            stopRowFling(true)
            val hadPress = pressedKind != KIND_NONE
            pressedKind = KIND_NONE
            pressedIndex = -1
            if (!caretOn || hadPress) {
                caretOn = true
                invalidate()
            }
        }
    }

    /** 切换液态玻璃：候选栏不自己画底，胶囊/格子换半透明色 */
    /** 面板背景色（透明度/圆角由外层容器绘制时传透明，让容器背景透出） */
    fun setPanelBg(color: Int) {
        if (glassMode) return
        if (bgPaint.color == color) return
        bgPaint.color = color
        setBackgroundColor(color)
        invalidate()
    }

    fun setGlassMode(on: Boolean) {
        if (glassMode == on) return
        glassMode = on
        applySurfaceTheme()
        updateNativeBackdrop()
        invalidate()
    }

    /** 切换深/浅色主题（透明磨砂模式下由 ImeAppearanceController 同步） */
    fun setDarkTheme(dark: Boolean) {
        if (darkTheme == dark) return
        darkTheme = dark
        applySurfaceTheme()
        updateNativeBackdrop()
        invalidate()
    }

    /** 统一应用面板透明/候选/工具栏配色：浅色玻璃、深色透明玻璃、实色回退三套。 */
    private fun applySurfaceTheme() {
        val glass = glassMode
        // 浅色玻璃沿用既有白玻璃深字；深色透明玻璃走白字/白图标 + 半透明圆钮
        val on = glass && !darkTheme
        val darkGlass = glass && darkTheme
        val bg = if (glass) 0x00000000 else colorBg
        bgPaint.color = bg
        setBackgroundColor(bg)
        firstPaint.color = when {
            darkGlass -> colorAccent
            on -> colorAccentGlass
            else -> colorAccent
        }
        candPaint.color = when {
            darkGlass -> colorText
            on -> colorTextGlass
            else -> colorText
        }
        preeditPaint.color = when {
            darkGlass -> colorText
            on -> colorSubGlass
            else -> colorPreedit
        }
        hintPaint.color = if (on) colorAccentGlass else colorAccent
        caretPaint.color = if (on) colorAccentGlass else colorAccent
        candPaint.setShadowLayer(0f, 0f, 0f, 0)
        firstPaint.setShadowLayer(0f, 0f, 0f, 0)
        preeditPaint.setShadowLayer(0f, 0f, 0f, 0)
        hintPaint.setShadowLayer(0f, 0f, 0f, 0)
        chevronPaint.color = if (on) colorChevronGlass else colorChevron
        dividerPaint.color = when {
            darkGlass -> KeyboardPalette.DARK_GLASS_DIVIDER
            on -> KeyboardPalette.LIGHT_GLASS_DIVIDER
            else -> colorDivider
        }
        pressPaint.color = if (on) 0x18000000 else 0x1FFFFFFF
        toolBgPaint.color = if (on) KeyboardPalette.LIGHT_GLASS_TOOL_FILL else KeyboardPalette.DARK_KEY_FUNCTION
        toolBgPressPaint.color = if (on) KeyboardPalette.LIGHT_GLASS_TOOL_PRESSED else KeyboardPalette.DARK_KEY_PRESSED
        // v0.9.100：工具栏图标改用柔和半透明炭灰/柔白，降低对比与“实”感（背景/毛玻璃/几何不变）
        toolStrokePaint.color = if (on) ToolbarIconTone.GLASS_STROKE_ARGB else ToolbarIconTone.DARK_STROKE_ARGB
        toolFillPaint.color = if (on) ToolbarIconTone.GLASS_STROKE_ARGB else ToolbarIconTone.DARK_STROKE_ARGB
        if (darkGlass) {
            // 深色透明磨砂：圆钮与键帽同为 15% 白半透明，图标近白
            toolBgPaint.color = KeyboardPalette.DARK_GLASS_TOOL_FILL
            toolBgPressPaint.color = KeyboardPalette.DARK_GLASS_TOOL_PRESSED
            toolStrokePaint.color = ToolbarIconTone.DARK_STROKE_ARGB
            toolFillPaint.color = ToolbarIconTone.DARK_STROKE_ARGB
        }
    }

    /** 更新候选栏内容（拼音 + 全部候选，内部只取前 MAX_CANDIDATES 个）；prediction=true 表示上屏后联想态 */
    /** 当前候选栏实际展示的预编辑原文（发送键在异步快照竞态下兜底读取，保证拼音/英文原文一定上屏） */
    fun currentPreeditText(): String = preedit

    /** 当前是否展示联想候选（preedit 为空、prediction=true）。 */
    fun isPredictionShowing(): Boolean = prediction && preedit.isEmpty()

    fun setState(preedit: String, candidates: List<String>, prediction: Boolean = false, hint: String = "") {
        // 候选数量正常不超过上限，直接复用传入列表视图，避免每次按键都 take() 新建列表
        val shown = if (candidates.size > MAX_CANDIDATES) candidates.subList(0, MAX_CANDIDATES) else candidates
        val pred = prediction && preedit.isEmpty()
        val cleanHint = if (pred || preedit.isEmpty()) "" else hint
        // 传入列表常是每次快照新建的 subList 视图，引用相等很难命中；逐项比较最多 8 个字符串避免无效重绘
        if (preedit == this.preedit && pred == this.prediction && cleanHint == this.cuoyinHint && shown.size == this.candidates.size) {
            var same = true
            for (i in shown.indices) if (shown[i] != this.candidates[i]) { same = false; break }
            if (same) return
        }
        val wasExpanded = expanded
        val oldCount = this.candidates.size
        val oldCandidates = this.candidates
        val oldPreedit = this.preedit
        val oldHint = this.cuoyinHint
        val oldPrediction = this.prediction
        val oldCachedPreeditWidth = cachedPreeditWidth
        val oldLayoutAtOrigin = rowOffset == 0 &&
            kotlin.math.abs(rowDragShiftPx) <= 0.01f &&
            kotlin.math.abs(rowDragScrollPx) <= 0.01f
        val oldIdle = isIdle()
        val newIdle = preedit.isEmpty() && shown.isEmpty()
        // 仅折叠态→折叠态、非联想态、非空闲→空闲切换时走局部刷新；首帧/尺寸未定/展开收起仍整栏刷新兜底
        val canPartial = !wasExpanded && !oldPrediction && !pred && !oldIdle && !newIdle &&
            oldLayoutAtOrigin && width > 0 && height > 0
        this.preedit = preedit
        this.candidates = shown
        this.prediction = pred
        this.cuoyinHint = cleanHint
        // 拼音宽度只在内容变化时量一次，光标绘制不再每帧 measureText
        preeditPaint.textSize = preTextSize * density
        cachedPreeditWidth = if (preedit.isEmpty()) 0f else preeditPaint.measureText(preedit)
        // 折叠态槽位几何只取决于宽度/槽位数/是否显示箭头；普通逐键输入时直接复用旧槽位，避免每键分配一组 RectF
        if (wasExpanded || oldCount != shown.size) invalidateSlots()
        this.expanded = false
        updateNativeBackdrop()
        this.pressedKind = KIND_NONE
        this.pressedIndex = -1
        this.downKind = KIND_NONE
        this.downIndex = -1
        this.movedBeyondSlop = false
        this.gridScrollY = 0f
        this.gridScrolling = false
        // 新候选集合：横滑窗口归零，不沿用上一批候选的偏移
        stopRowFling(false)
        rowFlingTarget = -1
        this.rowOffset = 0
        this.rowDragAccum = 0f
        this.rowPaging = false
        this.rowDragScrollPx = 0f
        this.rowDragShiftPx = 0f
        this.rowDragStepPx = 0f
        restartCaretBlink()
        // 高度恒定（未展开时与候选数量无关），内容更新只重绘不重新布局；
        // 但若之前是展开网格，折叠回单行后必须重新布局，否则会留下整块网格高度的空白
        if (wasExpanded) requestLayout()
        // v0.9.131：移除 120ms 候选行归位动效。它每次空闲↔组字切换都会按帧整栏重绘（120Hz 下约 14 帧），
        // 首个字母的候选刚出现就额外拉起一串帧，与按键/候选更新抢队列；候选直接落位不影响可读性。
        notifyAccessibilityChanged()
        if (!canPartial) {
            invalidate()
            return
        }
        // v0.9.133：只刷新拼音区与从首个变化候选起（其后槽位可能整体顺移）的候选行脏矩形。
        // 前序候选文本一致 → 宽度与刚性偏移不变 → 首个变化槽位左缘以前的候选无需重绘。
        val dirtyPreedit = preedit != oldPreedit || cleanHint != oldHint || cachedPreeditWidth != oldCachedPreeditWidth
        var firstDiff = -1
        val common = minOf(oldCandidates.size, shown.size)
        for (i in 0 until common) {
            if (oldCandidates[i] != shown[i]) { firstDiff = i; break }
        }
        if (firstDiff < 0 && oldCandidates.size != shown.size) firstDiff = common
        if (dirtyPreedit) invalidatePreeditArea()
        if (firstDiff >= 0) {
            val firstChangedLeft = if (firstDiff < shown.size) slotRect(KIND_SELECT, firstDiff)?.left else null
            invalidateCandidateRowFrom(firstChangedLeft ?: 0f)
        }
    }

    /** 只刷新拼音区（顶部留白 + 预编辑行，到候选行上沿为止） */
    private fun invalidatePreeditArea() {
        if (width <= 0 || height <= 0) return
        val bottom = candidateRowTop.toInt().coerceAtLeast(1).coerceAtMost(height)
        invalidate(0, 0, width, bottom)
    }

    /** 只刷新候选行从 leftPx 起的区域（含右侧竖线/箭头与底部留白，不含拼音区） */
    private fun invalidateCandidateRowFrom(leftPx: Float) {
        if (width <= 0 || height <= 0) return
        val pad = 2f * density
        val l = (leftPx - pad).toInt().coerceAtLeast(0)
        val t = candidateRowTop.toInt().coerceAtLeast(0).coerceAtMost(height)
        invalidate(l, t, width, height)
    }

    /** 只刷新拼音光标小矩形（约 10dp 宽），不重绘候选槽位与面板其它区域 */
    private fun invalidateCaret() {
        if (width <= 0 || height <= 0 || preedit.isEmpty()) return
        preeditPaint.textSize = preTextSize * density
        val baseline = CandidateSpacing.preeditBaselinePx(density)
        val x = preeditLeft * density
        val pw = if (cachedPreeditWidth >= 0f) cachedPreeditWidth else preeditPaint.measureText(preedit)
        val caretX = (x + pw + 2f * density).coerceAtMost(width * 0.72f)
        val caretCy = baseline - 3.3f * density
        val half = 6f * density
        val pad = 2f * density
        val l = (caretX - pad).toInt().coerceAtLeast(0)
        val t = (caretCy - half - pad).toInt().coerceAtLeast(0)
        val r = (caretX + 1.5f * density + pad).toInt().coerceAtMost(width)
        val b = (caretCy + half + pad).toInt().coerceAtMost(height)
        if (r > l && b > t) invalidate(l, t, r, b)
    }

    // ---------- 几何计算 ----------

    /** 内容起点固定：即使没有拼音也把拼音行的高度留着，保证候选栏高度恒定 */
    /** 候选行 top（px）：v0.9.94 为 14dp（中心 28dp，较 v0.9.93 上移 2dp），由 CandidateSpacing 唯一真源推导 */
    private val candidateRowTop: Float
        get() = CandidateSpacing.candidateRowTopPx(density)

    /** 空闲态（无拼音、无候选）：候选栏显示工具栏图标；开始打字后图标隐藏换成候选 */
    private fun isIdle(): Boolean = preedit.isEmpty() && candidates.isEmpty()

    /**
     * 折叠态一屏槽位数：上限为设置项 maxVisible（默认 8，可选 4~8）；
     * 固定字号下按「实际文字宽度 + 统一最小间距」递减槽位，长词自然少显示几个，
     * 绝不压缩字号或缩小字距硬塞，其余候选通过横滑查看。
     */
    private fun effectiveSlotCount(): Int {
        val first = candidates.firstOrNull()
        val limit = maxVisible // 固定按最多可见槽位 + 固定 12dp 间距减槽，不随首候选字数变化
        val widths = ensureCandidateWidths()
        return CandidateSpacing.slotCountForWidths(
            widths, usablePx(), PreferenceRules.CAND_ROW_GAP_DP * density, limit
        )
    }

    /** 联想态候选可用宽度：左基准到收起键盘按钮安全左缘 */
    private fun predictionUsablePx(): Float =
        (CandidateSpacing.predictionCandidateRightLimitPx(width.toFloat(), density) - preeditLeft * density)
            .coerceAtLeast(40f * density)

    /**
     * 当前横向候选窗口一屏槽位数：联想态用「收起按钮安全右缘」算出的槽位数，
     * 不再误用组字态 effectiveSlotCount()（后者右侧只让到竖线，会把联想可见槽位算多，
     * 导致 `total > slots` 判断失真、末词无法滑出，且 rowOffsets/fling 步长窗口错位）。
     */
    private fun activeWindowSlots(): Int {
        if (!expanded && prediction && candidates.isNotEmpty()) {
            return CandidateSpacing.predictionSlotCount(
                ensureCandidateWidths(), predictionUsablePx(),
                PreferenceRules.CAND_ROW_GAP_DP * density, maxVisible
            ).coerceAtLeast(1)
        }
        return effectiveSlotCount()
    }

    /** 竖线锚点 x（px）：固定在候选行右侧，与候选数量/窗口偏移/字号全部解耦 */
    private val dividerX: Float
        get() = width - CandidateSpacing.DIVIDER_RIGHT_DP * density

    /** 候选区域可用宽度（px）：左起 sidePad，右到竖线锚点；候选文字不得越过竖线 */
    private fun usablePx(): Float =
        (dividerX - sidePad * density).coerceAtLeast(80f * density)

    /** 折叠态可见候选数（窗口内）；槽位全局下标 = rowOffset + i */
    private fun visibleCount(): Int =
        (candidates.size - rowOffset).coerceAtLeast(0).coerceAtMost(effectiveSlotCount())

    /** 空闲态工具栏槽位缓存：宽高不变时复用，避免无候选空闲重绘时每次分配 ArrayList/Slot/RectF */
    private var cachedToolbarSlots: List<Slot>? = null
    private var cachedToolbarW = -1
    private var cachedToolbarH = -1

    /** 联想态：不恢复齿轮/剪贴板，只在右侧固定位置保留「收起键盘」按钮，同时联想词保持可点 */
    private fun predictionSlots(): List<Slot> {
        val out = ArrayList<Slot>(candidates.size + 2)
        // 收起键盘按钮垂直居中于候选行（不是整条 foldedBar 中心），并置于右侧固定位置；不恢复齿轮/剪贴板。
        val hideCx = CandidateSpacing.predictionHideCenterX(width.toFloat(), density)
        val hideCy = CandidateSpacing.predictionHideCenterY(density)
        val half = (toolSize / 2f + 4f) * density
        out.add(Slot(KIND_TOOL_BASE, TOOL_HIDE, RectF(hideCx - half, hideCy - half, hideCx + half, hideCy + half)))
        if (candidates.isEmpty()) return out
        // 联想态不得事后 clamp rect 裁字：按收起按钮安全左缘算实际可用宽，固定字号/gap 求可用槽位数，
        // 放不下就少显示一个词；每个选中槽位完整容纳文字宽度，绝不截断。
        val rightLimit = CandidateSpacing.predictionCandidateRightLimitPx(width.toFloat(), density)
        val leftBase = preeditLeft * density
        val usablePred = predictionUsablePx()
        val widths = ensureCandidateWidths()
        val top = candidateRowTop
        val rowHpx = rowH * density
        val slots = CandidateSpacing.predictionSlotCount(
            widths, usablePred, PreferenceRules.CAND_ROW_GAP_DP * density, maxVisible
        ).coerceAtLeast(1)
        // v0.9.93 修复联想词又滑不动：联想态窗口必须和组字态一样应用 rowOffset + 刚性行偏移 +
        // rowDragShiftPx 平移，而旧实现每次从候选 0 重算 slots，松手后瞬间弹回首屏，后续联想词永远滑不出。
        rowOffset = CandidateSpacing.clampOffset(rowOffset, candidates.size, slots)
        val dragging = kotlin.math.abs(rowDragShiftPx) > 0.01f
        val window = CandidateSpacing.predictionWindowSlots(
            widths, rowOffset, slots, leftBase, rightLimit,
            PreferenceRules.CAND_ROW_GAP_DP * density, dragging
        )
        for (w in window) {
            val g = w.geom
            out.add(Slot(KIND_SELECT, w.index, RectF(g.left, top, g.right, top + rowHpx)))
        }
        return out
    }

    /** 空闲态工具栏槽位：左侧设置，右侧剪贴板 + 隐藏键盘（已移除表情与语音入口） */
    private fun toolbarSlots(): List<Slot> {
        val cached = cachedToolbarSlots
        if (cached != null && cachedToolbarW == width && cachedToolbarH == height) return cached
        val out = ArrayList<Slot>(4)
        val cy = CandidateSpacing.toolbarCenterYAt(density)
        val half = (toolSize / 2f + 4f) * density
        val settingsCx = CandidateSpacing.toolbarSettingsCenterX(width.toFloat(), density)
        out += Slot(KIND_TOOL_BASE, TOOL_SETTINGS, RectF(settingsCx - half, cy - half, settingsCx + half, cy + half))
        val hideCx = CandidateSpacing.toolbarHideCenterX(width.toFloat(), density)
        out += Slot(KIND_TOOL_BASE, TOOL_HIDE, RectF(hideCx - half, cy - half, hideCx + half, cy + half))
        val clipCx = CandidateSpacing.toolbarClipboardCenterX(width.toFloat(), density)
        out += Slot(KIND_TOOL_BASE, TOOL_CLIPBOARD, RectF(clipCx - half, cy - half, clipCx + half, cy + half))
        cachedToolbarSlots = out
        cachedToolbarW = width
        cachedToolbarH = height
        return out
    }

    /** 展开网格显示文本/宽度缓存：首行保持折叠槽位原文，第 2 行起长候选省略号截断。 */
    private var cachedGridTextsSource: List<String>? = null
    private var cachedGridTextsFirst = -1
    private var cachedGridTexts: List<String> = emptyList()
    private var cachedGridWidthsSource: List<String>? = null
    private var cachedGridWidthsSize = -1f
    private var cachedGridWidthsFirst = -1
    private var cachedGridWidths = FloatArray(0)

    private fun gridFirstRowCount(): Int = minOf(candidates.size, effectiveSlotCount())

    private fun ensureGridTexts(): List<String> {
        val first = gridFirstRowCount()
        if (cachedGridTextsSource === candidates && cachedGridTextsFirst == first) return cachedGridTexts
        val n = candidates.size
        val out = ArrayList<String>(n)
        for (i in 0 until n) {
            out += if (i < first) candidates[i] else ExpandedGridPolicy.ellipsizeForGrid(candidates[i])
        }
        cachedGridTexts = out
        cachedGridTextsSource = candidates
        cachedGridTextsFirst = first
        return out
    }

    private fun ensureGridWidths(): FloatArray {
        val texts = ensureGridTexts()
        val first = gridFirstRowCount()
        val sizePx = gridTextSize * density
        if (cachedGridWidthsSource === candidates && cachedGridWidthsSize == sizePx &&
            cachedGridWidthsFirst == first && cachedGridWidths.size == candidates.size
        ) return cachedGridWidths
        val n = candidates.size
        if (cachedGridWidths.size != n) cachedGridWidths = FloatArray(n)
        val folded = ensureCandidateWidths()
        candPaint.textSize = sizePx
        for (i in 0 until n) {
            cachedGridWidths[i] = if (i < first) folded[i] else candPaint.measureText(texts[i])
        }
        cachedGridWidthsSource = candidates
        cachedGridWidthsSize = sizePx
        cachedGridWidthsFirst = first
        return cachedGridWidths
    }

    /** 展开网格最长候选文字宽度缓存：候选列表/字号不变时不逐帧重复 measureText */
    private var gridMaxWidthSource: List<String>? = null
    private var gridMaxWidthSize = -1f
    private var gridMaxWidth = 0f

    private fun gridMaxTextWidth(): Float {
        val sizePx = gridTextSize * density
        if (gridMaxWidthSource === candidates && gridMaxWidthSize == sizePx) return gridMaxWidth
        candPaint.textSize = sizePx
        var maxW = 0f
        for (i in candidates.indices) {
            val w = candPaint.measureText(candidates[i])
            if (w > maxW) maxW = w
        }
        gridMaxWidthSource = candidates
        gridMaxWidthSize = sizePx
        gridMaxWidth = maxW
        return maxW
    }

    private fun gridAnchor(): CandidateSpacing.AnchorGeom =
        CandidateSpacing.foldedBarChevronAnchor(width.toFloat(), density)

    private fun expandedGridTop(): Float =
        ExpandedGridPolicy.gridTop(gridAnchor(), candidateRowTop)

    /**
     * 展开态首行槽位：直接复用折叠态候选行几何，保留折叠行全部可见候选（单字 8 个或实际可容纳数量），
     * 同一批/同一顺序/同一 x/top/centerY，展开不重排首行；第 2 行起列数与首行一致（最多 8 列），铺满可用宽度。
     */
    private fun foldedFirstRowCells(): List<ExpandedGridPolicy.Cell> {
        val widths = ensureCandidateWidths()
        val gap = PreferenceRules.CAND_ROW_GAP_DP * density
        // v0.9.93：首行数量 = 折叠态实际可见槽位数（不再被旧的 5 列上限截断），
        // 折叠行平时显示的 8 个候选展开后全部留在原位；第 2 行起按同一批列锚点继续排布。
        val fit = minOf(candidates.size, effectiveSlotCount())
        val geom = CandidateSpacing.foldedFirstRowGeom(widths, preeditLeft * density, gap, fit)
        val top = candidateRowTop
        val bottom = top + rowH * density
        return geom.map { ExpandedGridPolicy.Cell(it.left, top, it.right, bottom) }
    }

    /**
     * 展开面板实际可见高度（px）：优先取自身测量高与父容器剩余高的较小值。
     * 系统把 IME 窗口裁短时，候选栏自身测量高可能仍是完整偏好高度，只按 height 计算会得到
     * maxGridScroll()==0，导致末尾候选被裁掉且无法滑动；这里统一用可见高度做网格视口。
     */
    private fun visiblePanelHeight(): Float =
        PanelLayoutPolicy.visiblePanelHeightPx(
            height.toFloat(), (parent as? View)?.height?.toFloat() ?: 0f, top.toFloat()
        )

    private fun gridGeom(firstRow: List<ExpandedGridPolicy.Cell> = emptyList()): ExpandedGridPolicy.Geom =
        ExpandedGridPolicy.geom(
            width.toFloat(), visiblePanelHeight(), expandedGridTop(), sidePad, density, firstRow
        )

    /** 展开网格按首行全部列锚点排布（含首行；长词按文字宽度顺延/跳列），命中/绘制/滚动都复用同一份矩形。 */
    private fun gridLayout(g: ExpandedGridPolicy.Geom): ExpandedGridPolicy.GridLayout =
        ExpandedGridPolicy.layoutGrid(ensureGridWidths(), g)

    private fun gridHeight(): Float {
        val first = foldedFirstRowCells()
        val g = gridGeom(first)
        val gl = gridLayout(g)
        val rows = (gl.rowCount - 1).coerceAtLeast(0)
        if (rows <= 0) return 0f
        // 滚动视口从首行底开始，但第 2 行起内容从 restTop 开始（两者相差约 6dp）；
        // 把这截顶部偏移计入可滚动内容高，滚到底时最后一行底才能刚好贴住面板底，不被裁掉一截。
        val topGap = (g.restTop - g.firstRowBottom).coerceAtLeast(0f)
        return topGap + rows * g.cellH
    }

    /** 滚动区（第二行起、首行固定）的可用高度 */
    private fun gridAreaHeight(): Float = gridGeom(foldedFirstRowCells()).restViewportH

    /** 滚动区内容超出可视区时的最大滚动偏移；放不下内容时为 0 */
    private fun maxGridScroll(): Float =
        PanelLayoutPolicy.maxScroll(gridHeight(), gridAreaHeight())

    /** 把当前滚动偏移钳制到合法范围（0 .. 内容-区域） */
    private fun clampGridScroll() {
        gridScrollY = PanelLayoutPolicy.clampScroll(gridScrollY, gridHeight(), gridAreaHeight())
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val foldedH = foldedHeightPx()
        if (expanded && candidates.isNotEmpty()) {
            // 展开态覆盖层可用总高 = 折叠栏 + 键区实测高（不取父级 AT_MOST 上限，那可能是整屏高）。
            // v0.9.92：面板高度按实际候选行数自适应、行 pitch 固定紧凑 40dp，不再为铺满全高硬拉开行距；
            // 候选行多到超出可用高度时才占满并纵向滚动，始终不超过键盘/导航栏区域。
            val kbH = expandedKeyboardHeight?.invoke() ?: 0
            val extra = if (kbH > 0) kbH else (MeasureSpec.getSize(heightMeasureSpec) - foldedH).coerceIn(0, (260f * density).toInt())
            val availableH = PanelLayoutPolicy.panelHeightPx(foldedH, extra)
            val first = foldedFirstRowCells()
            val gAvail = ExpandedGridPolicy.geom(
                w.toFloat(), availableH.toFloat(), expandedGridTop(), sidePad, density, first
            )
            val glAvail = gridLayout(gAvail)
            val restRows = (glAvail.rowCount - 1).coerceAtLeast(0)
            val desired = ExpandedGridPolicy.preferredPanelHeightPx(gAvail, restRows, density)
                .coerceIn(foldedH.toFloat(), availableH.toFloat())
            val target = kotlin.math.ceil(desired).toInt()
            setMeasuredDimension(w, resolveSize(target, heightMeasureSpec))
        } else {
            setMeasuredDimension(w, resolveSize(foldedH, heightMeasureSpec))
        }
    }

    /** 折叠态：首选带高亮块，其余候选等距排在竖线左侧；右侧竖线 + 展开箭头钉在固定锚点 */
    private fun collapsedSlots(slotsCount: Int, n: Int, reuse: List<Slot>? = null): List<Slot> {
        if (n == 0) return reuse?.takeIf { it.isEmpty() } ?: ArrayList(0)
        val top = candidateRowTop
        val rowHpx = rowH * density
        // 右侧展开箭头：rect.top = 候选行 top，中心 y = 候选行中心（与候选文字同一垂直中心，不被预编辑行顶上去）
        val anchor = CandidateSpacing.foldedBarChevronAnchor(width.toFloat(), density)
        val widths = ensureCandidateWidths()
        val slots = effectiveSlotCount()
        // 全局刚性行（固定间距 + 全部候选左偏移一次算好）；滑动时只平移，不按 rowOffset 重新分配间距，
        // 修复真机「滑动时字间距会动、字会漂移」。首个可见候选左边缘恒严格等于预编辑左基准。
        val offsets = rowOffsets(slots)
        val leftBasePx = preeditLeft * density
        // 拖动/惯性中在窗口两侧各多带一位，保证刚性平移时左右边缘连续露出内容
        val dragging = kotlin.math.abs(rowDragShiftPx) > 0.01f
        val from = if (dragging) (rowOffset - 1).coerceAtLeast(0) else rowOffset
        val to = if (dragging) (rowOffset + n).coerceAtMost(candidates.size - 1) else (rowOffset + n - 1)
        val chevron = candidates.size > slotsCount
        val candidateSlots = (to - from + 1).coerceAtLeast(0)
        val expected = candidateSlots + if (chevron) 1 else 0
        // v0.9.129：槽位结构（模式/宽度/槽位数/可见数/箭头/偏移/拖动）不变时，原地更新 RectF，
        // 不再每个按键 new ArrayList + N 个 Slot + N 个 RectF。
        val mutableReuse = reuse as? ArrayList<Slot>
        val canReuse = mutableReuse != null && mutableReuse.size == expected &&
            (expected == 0 || (mutableReuse[0].kind == KIND_SELECT &&
                mutableReuse[expected - 1].kind == (if (chevron) KIND_EXPAND else KIND_SELECT)))
        val out: ArrayList<Slot> = if (canReuse) mutableReuse!! else ArrayList(expected)
        var outIdx = 0
        for (i in from..to) {
            val w = widths[i]
            val l = CandidateSpacing.rigidSlotLeftPx(leftBasePx, offsets, i, rowOffset)
            val r = l + w
            if (canReuse) {
                out[outIdx++].rect.set(l, top, r, top + rowHpx)
            } else {
                out += Slot(KIND_SELECT, i, RectF(l, top, r, top + rowHpx))
                outIdx++
            }
        }
        // 有隐藏候选才显示箭头与竖线；位置/宽高与候选数量/窗口偏移/字号全部无关
        if (chevron) {
            if (canReuse) {
                out[outIdx].rect.set(
                    anchor.chevronRectLeft, anchor.chevronRectTop,
                    anchor.chevronRectRight, anchor.chevronRectBottom
                )
            } else {
                out += Slot(
                    KIND_EXPAND, -1,
                    RectF(anchor.chevronRectLeft, anchor.chevronRectTop,
                        anchor.chevronRectRight, anchor.chevronRectBottom)
                )
            }
        }
        return out
    }
    /** 展开态：顶部预编辑行右侧放向上收起箭头；下方首行沿用折叠槽位、后续行动态列数网格铺满可用高度，箭头不占候选格 */
    private fun gridSlots(): List<Slot> {
        val n = candidates.size
        val first = foldedFirstRowCells()
        val g = gridGeom(first)
        val gl = gridLayout(g)
        val out = ArrayList<Slot>(n + 1)
        for (i in 0 until n) {
            val c = gl.cells[i]
            out += Slot(KIND_SELECT, i, RectF(c.left, c.top, c.right, c.bottom))
        }
        val a = ExpandedGridPolicy.collapseRect(width.toFloat(), density, gridAnchor())
        out += Slot(KIND_COLLAPSE, -1, RectF(a.left, a.top, a.right, a.bottom))
        return out
    }

    private fun currentSlots(): List<Slot> {
        if (!expanded && isIdle()) return toolbarSlots()
        if (!expanded && prediction) return predictionSlots()
        val cached = cachedSlots
        if (!expanded) {
            val slotsCount = effectiveSlotCount()
            rowOffset = CandidateSpacing.clampOffset(rowOffset, candidates.size, slotsCount)
            val n = visibleCount()
            val chevron = candidates.size > slotsCount
            val dragging = kotlin.math.abs(rowDragShiftPx) > 0.01f
            val geomSame = cached != null && cachedSlotsWidth == width && cachedSlotMode == 0 &&
                cachedSlotCount == slotsCount && cachedSlotVisible == n && cachedSlotChevron == chevron &&
                cachedSlotOffset == rowOffset && cachedSlotDragging == dragging
            if (geomSame && cachedSlotsSource === candidates) return cached!!
            val built = collapsedSlots(slotsCount, n, if (geomSame) cached else null)
            cachedSlots = built
            cachedSlotsSource = candidates
            cachedSlotsWidth = width
            cachedSlotMode = 0
            cachedSlotCount = slotsCount
            cachedSlotVisible = n
            cachedSlotChevron = chevron
            cachedSlotOffset = rowOffset
            cachedSlotDragging = dragging
            return built
        }
        if (cached != null && cachedSlotsWidth == width && cachedSlotMode == 1 &&
            cachedSlotTotal == candidates.size && cachedSlotsSource === candidates) {
            return cached
        }
        val built = gridSlots()
        cachedSlots = built
        cachedSlotsSource = candidates
        cachedSlotsWidth = width
        cachedSlotMode = 1
        cachedSlotTotal = candidates.size
        return built
    }

    // ---------- 绘制 ----------

    override fun onDraw(canvas: Canvas) {
        canvas.getClipBounds(drawClip)
        val preeditClipBottom = candidateRowTop.toInt()
        if (expanded && candidates.isNotEmpty()) {
            // 展开网格覆盖在键盘上方：QPR2+ 用原生 Backdrop 实时模糊下方键帽，再叠半透明磨砂色；
            // 老系统或非玻璃模式回退不透明底色，保证候选文字可读。
            expandedBgPaint.color = when {
                glassMode && darkTheme && backdropApplied -> KeyboardPalette.DARK_GLASS_BACKDROP_BG
                glassMode && darkTheme -> KeyboardPalette.DARK_GLASS_EXPANDED_BG
                glassMode && backdropApplied -> KeyboardPalette.LIGHT_GLASS_BACKDROP_BG
                glassMode -> KeyboardPalette.LIGHT_GLASS_EXPANDED_BG
                (bgPaint.color ushr 24) == 0xFF -> bgPaint.color
                else -> KeyboardPalette.DARK_PLATTER
            }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), expandedBgPaint)
        } else {
            // 液态玻璃下 bgPaint 全透明，面板底色由外层渐变层负责，跳过空底色整栏绘制
            if ((bgPaint.color ushr 24) != 0) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        }

        // ---- 上一行：正在输入的拼音 ----
        if (preedit.isNotEmpty() && drawClip.top < preeditClipBottom) {
            preeditPaint.textSize = preTextSize * density
            // 基线固定在 15.7dp（参考图里拼音基线在面板顶下 48px）
            // 预编辑行独立计算：基线 = 预编辑行 top + 9.4dp（小字号 11.5sp 紧贴候选行上方，与候选行坐标解耦）
            val baseline = CandidateSpacing.preeditBaselinePx(density)
            val x = preeditLeft * density
            canvas.drawText(preedit, x, baseline, preeditPaint)
            if (caretOn) {
                val pw = if (cachedPreeditWidth >= 0f) cachedPreeditWidth else preeditPaint.measureText(preedit)
                val caretX = (x + pw + 2f * density).coerceAtMost(width * 0.72f)
                val caretCy = baseline - 3.3f * density
                val half = 6f * density
                canvas.drawRoundRect(
                    caretX, caretCy - half, caretX + 1.5f * density, caretCy + half,
                    0.8f * density, 0.8f * density, caretPaint
                )
            }
            if (cuoyinHint.isNotEmpty()) {
                hintPaint.textSize = 10.5f * density
                val hintRight = width - 46f * density
                val pw = if (cachedPreeditWidth >= 0f) cachedPreeditWidth else preeditPaint.measureText(preedit)
                val hintText = "读 " + cuoyinHint
                if (x + pw + 6f * density < hintRight - hintPaint.measureText(hintText)) {
                    canvas.drawText(hintText, hintRight, baseline, hintPaint)
                }
            }
        }

        // 空闲态：候选栏里显示工具栏图标（剪贴板 / 设置 / 隐藏键盘），打字开始即隐藏换成候选
        if (isIdle()) {
            if (drawClip.bottom > preeditClipBottom) drawToolbar(canvas)
            return
        }
        // 没有候选时什么都不画（不画框）：候选栏高度仍固定占位，键盘不会跳动
        if (candidates.isEmpty()) return
        // 本次脏区只落在拼音行（如光标闪烁/仅拼音变化）：候选行及右侧固定按钮无需进入绘制
        if (drawClip.bottom <= preeditClipBottom) return

        val slots = currentSlots()
        if (!expanded && !prediction && candidates.size > effectiveSlotCount()) {
            // 右侧竖线：固定锚点 x，落在候选行内；位置与候选数量/窗口偏移/字号无关；联想态只有收起按钮，不画线
            val lineHalf = dividerPaint.strokeWidth
            if (drawClip.right >= dividerX - lineHalf && drawClip.left <= dividerX + lineHalf) {
                val rowCenter = CandidateSpacing.candidateRowCenterYPx(density)
                canvas.drawLine(dividerX, rowCenter - 10f * density, dividerX, rowCenter + 10f * density, dividerPaint)
            }
        }

        // 滚动层：候选格子；展开态随 gridScrollY 上下平移；折叠态横滑时按剩余位移逐像素平移候选层
        // （硬裁剪在竖线左侧，候选绝不遮挡固定箭头/竖线；箭头与竖线在固定层单独绘制，不随横滑移动）
        if (slots.any { it.kind == KIND_SELECT }) {
            if (expanded) {
                val g = gridGeom(foldedFirstRowCells())
                val firstCount = gridLayout(g).firstRowCount
                // 首行固定层：直接按折叠态候选行矩形绘制，不随滚动偏移移动
                canvas.save()
                canvas.clipRect(0f, candidateRowTop, width.toFloat(), g.firstRowBottom)
                for (slot in slots) {
                    if (slot.kind != KIND_SELECT || slot.index >= firstCount) continue
                    if (!slotVisible(slot.rect, drawClip)) continue
                    val pressed = slot.kind == pressedKind && slot.index == pressedIndex
                    drawGridCell(canvas, slot, slot.index == 0, pressed)
                }
                canvas.restore()
                // 滚动层：第二行起随 gridScrollY 上下平移；硬裁剪在首行底部下方，绝不盖到首行
                canvas.save()
                canvas.clipRect(0f, g.firstRowBottom, width.toFloat(), visiblePanelHeight())
                canvas.translate(0f, -gridScrollY)
                for (slot in slots) {
                    if (slot.kind != KIND_SELECT || slot.index < firstCount) continue
                    if (!slotVisible(slot.rect, drawClip, shiftY = gridScrollY)) continue
                    val pressed = slot.kind == pressedKind && slot.index == pressedIndex
                    drawGridCell(canvas, slot, slot.index == 0, pressed)
                }
                canvas.restore()
            } else {
                val rowShift = rowDragShiftPx
                canvas.save()
                if (rowShift != 0f || prediction) {
                    val clipRight = if (prediction) CandidateSpacing.predictionCandidateRightLimitPx(width.toFloat(), density) else dividerX
                    canvas.clipRect(0f, candidateRowTop - 1f, clipRight, height.toFloat())
                    if (rowShift != 0f) canvas.translate(-rowShift, 0f)
                }
                for (slot in slots) {
                    if (slot.kind != KIND_SELECT) continue
                    if (!slotVisible(slot.rect, drawClip, shiftX = rowShift)) continue
                    val pressed = slot.kind == pressedKind && slot.index == pressedIndex
                    drawCandidate(canvas, slot, slot.index == 0, pressed)
                }
                canvas.restore()
            }
        }
        // 固定层：展开/收起箭头、工具栏图标，不随网格滚动；画在滚动层之上，
        // 展开态「收起」下方垫一层同色底，避免滚动后的候选文字与它重叠。
        for (slot in slots) {
            if (slot.kind != KIND_SELECT && slotVisible(slot.rect, drawClip)) drawFixedSlot(canvas, slot)
        }
    }

    /** 槽位在绘制平移后是否与本次脏区相交；局部刷新时跳过脏区外候选的文字/高亮绘制 */
    private fun slotVisible(rect: RectF, clip: Rect, shiftX: Float = 0f, shiftY: Float = 0f): Boolean =
        rect.right - shiftX >= clip.left && rect.left - shiftX <= clip.right &&
            rect.bottom - shiftY >= clip.top && rect.top - shiftY <= clip.bottom

    /** 绘制固定层槽位（箭头 / 收起 / 工具栏），不随网格滚动 */
    private fun drawFixedSlot(canvas: Canvas, slot: Slot) {
        val pressed = slot.kind == pressedKind && slot.index == pressedIndex
        // 仅浅色玻璃用深色图标；深色透明玻璃沿用近白 DARK_* 图标色
        val lightGlass = glassMode && !darkTheme
        when (slot.kind) {
            KIND_EXPAND -> {
                val normal = if (lightGlass) colorChevronGlass else colorChevron
                chevronPaint.color = if (pressed) {
                    if (lightGlass) ToolbarIconTone.GLASS_CHEVRON_PRESSED_ARGB else ToolbarIconTone.DARK_CHEVRON_PRESSED_ARGB
                } else normal
                drawChevron(canvas, slot.rect.centerX(), CandidateSpacing.candidateIconCenterYPx(density), up = false)
            }
            KIND_COLLAPSE -> {
                if (expanded && gridScrollY > 0f) {
                    // 滚动后垫一层同色底，挡住滑到箭头下方的候选文字
                    val pad = 3f * density
                    pressRect.set(slot.rect.left - pad, slot.rect.top - pad, slot.rect.right + pad, slot.rect.bottom + pad)
                    canvas.drawRoundRect(pressRect, gridRadius * density, gridRadius * density, expandedBgPaint)
                }
                if (pressed) {
                    canvas.drawRoundRect(slot.rect, gridRadius * density, gridRadius * density, pressPaint)
                }
                val normal = if (lightGlass) colorChevronGlass else colorChevron
                chevronPaint.color = if (pressed) {
                    if (lightGlass) ToolbarIconTone.GLASS_CHEVRON_PRESSED_ARGB else ToolbarIconTone.DARK_CHEVRON_PRESSED_ARGB
                } else normal
                drawChevron(canvas, slot.rect.centerX(), CandidateSpacing.candidateIconCenterYPx(density), up = true)
            }
            KIND_TOOL_BASE -> drawToolIcon(canvas, slot.index, slot.rect.centerX(), CandidateSpacing.candidateIconCenterYPx(density), pressed)
            else -> Unit
        }
    }

    /** 折叠态候选：固定字号纯文字（不画任何框），首选用亮一点的蓝色，按下给一层极淡的底 */
    private fun drawCandidate(canvas: Canvas, slot: Slot, first: Boolean, pressed: Boolean) {
        val widths = ensureCandidateWidths()
        val tw = widths.getOrNull(slot.index) ?: run {
            candPaint.textSize = candTextSize * density
            candPaint.measureText(candidates[slot.index])
        }
        if (first && !glassMode) {
            // 黑夜模式首选：深灰圆角底块 + 蓝字（与深色候选栏一致）
            val cw = maxOf(tw + 10f * density, 30f * density).coerceAtMost(slot.rect.width() + 4f * density)
            val ch = minOf(32f * density, slot.rect.height())
            val cx = slot.rect.centerX()
            val cy = slot.rect.centerY()
            pressRect.set(cx - cw / 2f, cy - ch / 2f, cx + cw / 2f, cy + ch / 2f)
            canvas.drawRoundRect(pressRect, 6f * density, 6f * density, chipPaint)
        }
        if (pressed) {
            pressRect.set(slot.rect)
            pressRect.inset(2f * density, 2f * density)
            canvas.drawRoundRect(pressRect, 6f * density, 6f * density, pressPaint)
        }
        // v0.9.130：正常命中槽宽时不再逐候选 save/clipRect/restore；
        // 裁剪只在极端窄屏/超长候选确实溢槽时兜底，减少 RenderThread 的裁剪状态切换与批次打断。
        val needsClip = CandidateClipPolicy.shouldClip(tw, slot.rect.width())
        drawFixedText(canvas, candidates[slot.index], slot.rect, if (first) firstPaint else candPaint, candTextSize * density, needsClip)
    }

    /** 展开网格里的一格：固定字号纯文字，不画格子底 */
    private fun drawGridCell(canvas: Canvas, slot: Slot, first: Boolean, pressed: Boolean) {
        if (pressed) {
            pressRect.set(slot.rect)
            pressRect.inset(2f * density, 2f * density)
            canvas.drawRoundRect(pressRect, 6f * density, 6f * density, pressPaint)
        }
        val paint = if (first) firstPaint else candPaint
        paint.textSize = gridTextSize * density
        val texts = ensureGridTexts()
        val text = texts.getOrElse(slot.index) { candidates.getOrElse(slot.index) { "" } }
        val baseline = slot.rect.centerY() + baselineOffset(gridTextSize * density)
        // 字号固定 19sp 不缩小；v0.9.92 单元格宽=实际文字宽、left=列锚点（首行折叠槽位/首行文字左缘），
        // 以 centerX 居中绘制后文字左缘严格等于 cell.left，各行列左缘完全对齐。
        val save = canvas.save()
        canvas.clipRect(slot.rect.left, slot.rect.top, slot.rect.right, slot.rect.bottom)
        if (pressed && glassMode && glowActive) {
            // v0.9.277：按下格子叠跟随触点的交互式玻璃高光（裁剪在本格内，脏区一致）
            // v0.9.278：展开态已挂 shader 链时由整块玻璃表面的 AGSL 连续高光接管，这里只在
            // 不支持 Backdrop / 兜底纯模糊路径时作为兜底绘制。
            if (!backdropApplied) {
                touchGlow.draw(
                    canvas, glowX, glowY,
                    GlassTouchGlowPolicy.radiusPx(density),
                    GlassTouchGlowPolicy.alpha(darkTheme),
                )
            }
        }
        canvas.drawText(text, slot.rect.centerX(), baseline, paint)
        canvas.restoreToCount(save)
    }

    /**
     * 固定字号居中绘制：所有候选永远同一字号，绝不做水平压缩/缩小；
     * 槽位数已按最长候选宽度自适应，保证文字完整且大小一致。
     */
    private fun drawFixedText(
        canvas: Canvas,
        text: String,
        rect: RectF,
        paint: Paint,
        fixedSize: Float,
        clipToSlot: Boolean = true,
    ) {
        paint.textSize = fixedSize
        val baseline = rect.centerY() + baselineOffset(fixedSize)
        if (!clipToSlot) {
            canvas.drawText(text, rect.centerX(), baseline, paint)
            return
        }
        // 硬裁剪到本槽位矩形：极端窄屏/超长候选也绝不画过竖线与右侧按钮
        val save = canvas.save()
        canvas.clipRect(rect.left, rect.top, rect.right, rect.bottom)
        canvas.drawText(text, rect.centerX(), baseline, paint)
        canvas.restoreToCount(save)
    }

    // ---------- 空闲态工具栏图标（线稿矢量，与键盘图标同一画风） ----------

    private fun drawToolbar(canvas: Canvas) {
        val cy = CandidateSpacing.candidateIconCenterYPx(density)
        val settingsCx = toolEdgeLeft * density
        val hideCx = width - toolEdgeRight * density
        val clipCx = hideCx - toolGapClipboardToHide * density
        drawToolIcon(canvas, TOOL_SETTINGS, settingsCx, cy, false)
        drawToolIcon(canvas, TOOL_CLIPBOARD, clipCx, cy, false)
        drawToolIcon(canvas, TOOL_HIDE, hideCx, cy, false)
    }

    private fun drawToolIcon(canvas: Canvas, icon: Int, cx: Float, cy: Float, pressed: Boolean) {
        val r = toolRadius * density
        if (glassMode && !pressed) {
            // 极淡中性投影：参考图圆钮下方略暗于面板，无蓝调；浅色更浅避免灰晕
            toolShadowPaint.color = if (glassMode && !darkTheme) 0x0C000000 else 0x12000000
            toolShadowPaint.style = Paint.Style.FILL
            toolShadowPaint.setMaskFilter(BlurMaskFilter(2.4f * density, BlurMaskFilter.Blur.NORMAL))
            canvas.drawCircle(cx, cy + 1.0f * density, r, toolShadowPaint)
            toolShadowPaint.setMaskFilter(null)
        }
        canvas.drawCircle(cx, cy, r, if (pressed) toolBgPressPaint else toolBgPaint)
        if (pressed && glassMode && glowActive) {
            // v0.9.277：按下圆钮叠交互式玻璃高光（裁剪在圆内）
            val save = canvas.save()
            toolPath.reset()
            toolPath.addCircle(cx, cy, r, Path.Direction.CW)
            canvas.clipPath(toolPath)
            touchGlow.draw(
                canvas, glowX, glowY,
                GlassTouchGlowPolicy.radiusPx(density),
                GlassTouchGlowPolicy.alpha(darkTheme),
            )
            canvas.restoreToCount(save)
        }
        if (glassMode && !darkTheme && !pressed) {
            // v0.9.275：浅色圆钮加 0.8dp 白玻璃高光边，与浅色键帽同一套玻璃轮廓
            toolBorderPaint.strokeWidth = 0.8f * density
            toolBorderPaint.color = KeyboardPalette.LIGHT_GLASS_KEY_STROKE
            canvas.drawCircle(cx, cy, r - 0.4f * density, toolBorderPaint)
        }
        // v0.9.100：线宽收细（2.4→1.8dp / 1.55→1.45dp）+ 柔和半透明着色；圆钮背景/半径/中心不变
        val lightGlass = glassMode && !darkTheme
        toolStrokePaint.strokeWidth = (if (lightGlass) ToolbarIconTone.GLASS_TOOL_STROKE_DP else ToolbarIconTone.DARK_TOOL_STROKE_DP) * density
        toolStrokePaint.color = when {
            pressed && lightGlass -> ToolbarIconTone.GLASS_PRESSED_ARGB
            pressed -> ToolbarIconTone.DARK_PRESSED_ARGB
            lightGlass -> ToolbarIconTone.GLASS_STROKE_ARGB
            else -> ToolbarIconTone.DARK_STROKE_ARGB
        }
        toolFillPaint.color = toolStrokePaint.color
        when (icon) {
            TOOL_SETTINGS -> drawToolbox(canvas, cx, cy)
            TOOL_CLIPBOARD -> drawClipboard(canvas, cx, cy)
            TOOL_HIDE -> drawHideChevron(canvas, cx, cy)
        }
    }

    /** 剪贴板：参考图 48×56px @density3.5 ≈ 13.7×16dp，粗线稿 */
    private fun drawClipboard(canvas: Canvas, cx: Float, cy: Float) {
        val d = density
        val w = 11.2f * d
        val h = 14.6f * d
        val top = cy - h / 2f + 0.6f * d
        val r = 2.2f * d
        toolRect.set(cx - w / 2f, top, cx + w / 2f, top + h)
        canvas.drawRoundRect(toolRect, r, r, toolStrokePaint)
        val cw = 5.2f * d
        val ch = 3.0f * d
        toolRect.set(cx - cw / 2f, top - ch * 0.45f, cx + cw / 2f, top + ch * 0.55f)
        canvas.drawRoundRect(toolRect, 1.2f * d, 1.2f * d, toolStrokePaint)
        val lw = 4.8f * d
        val y1 = top + h * 0.50f
        val y2 = top + h * 0.72f
        canvas.drawLine(cx - lw / 2f, y1, cx + lw / 2f, y1, toolStrokePaint)
        canvas.drawLine(cx - lw / 2f, y2, cx + lw / 2f, y2, toolStrokePaint)
    }

    /** v0.9.100：左侧工具栏入口按用户参考图改为圆角“工具箱/手提箱”线稿（原齿轮），包围盒约 14×14dp。 */
    private fun drawToolbox(canvas: Canvas, cx: Float, cy: Float) {
        val d = density
        val w = 13.6f * d
        val h = 9.2f * d
        val left = cx - w / 2f
        val right = cx + w / 2f
        val top = cy - h / 2f + 1.0f * d
        val bottom = top + h
        val r = 2.1f * d
        // 箱体
        toolRect.set(left, top, right, bottom)
        canvas.drawRoundRect(toolRect, r, r, toolStrokePaint)
        // 顶部提手：圆角小框，与箱体上缘自然衔接
        val hw = 6.0f * d
        val hh = 2.6f * d
        toolRect.set(cx - hw / 2f, top - hh + 0.5f * d, cx + hw / 2f, top + 0.9f * d)
        canvas.drawRoundRect(toolRect, 1.25f * d, 1.25f * d, toolStrokePaint)
        // 中缝横线 + 中央小锁扣
        val seamY = top + h * 0.52f
        canvas.drawLine(left, seamY, right, seamY, toolStrokePaint)
        canvas.drawLine(cx, seamY, cx, seamY + 1.9f * d, toolStrokePaint)
    }

    /** 隐藏键盘的「∨」：几何 12.6×6.9dp 不变；线宽沿用 drawToolIcon 设置的轻线宽（v0.9.100）。 */
    private fun drawHideChevron(canvas: Canvas, cx: Float, cy: Float) {
        val d = density
        val half = 5.9f * d
        val h = 3.1f * d
        toolPath.reset()
        toolPath.moveTo(cx - half, cy - h)
        toolPath.lineTo(cx, cy + h)
        toolPath.lineTo(cx + half, cy - h)
        canvas.drawPath(toolPath, toolStrokePaint)
    }

    /** 候选栏右侧展开/收起用的小箭头：宽 16dp、高 9dp 几何不变；线宽 1.05dp（v0.9.100 更轻） */
    private fun drawChevron(canvas: Canvas, cx: Float, cy: Float, up: Boolean = false) {
        val half = 8f * density
        val h = 4.5f * density
        chevronPaint.strokeWidth = ToolbarIconTone.CHEVRON_STROKE_DP * density
        chevronPath.reset()
        if (up) {
            // 展开态收起：向上箭头 ∧（V 反向），线宽/尺寸与折叠态向下箭头一致
            chevronPath.moveTo(cx - half, cy + h)
            chevronPath.lineTo(cx, cy - h)
            chevronPath.lineTo(cx + half, cy + h)
        } else {
            // 折叠态展开：向下箭头 V
            chevronPath.moveTo(cx - half, cy - h)
            chevronPath.lineTo(cx, cy + h)
            chevronPath.lineTo(cx + half, cy - h)
        }
        canvas.drawPath(chevronPath, chevronPaint)
    }

    /** 当前候选列表中第 index 条文本（长按兜底隐藏时用） */
    fun candidateAt(index: Int): String? = candidates.getOrNull(index)

    // ---------- 触摸 ----------

    /**
     * 命中测试：返回打包的 Long（高 32 位 kind，低 32 位 index+1），
     * 每次 ACTION_DOWN/MOVE/UP 都不再分配 Pair。
     */
    private fun hit(x: Float, y: Float): Long {
        val slots = currentSlots()
        // 展开网格里候选格子被滚动偏移平移，命中测试时把触点 y 还原到未滚动坐标；
        // 固定层（收起箭头/工具栏）仍用原始 y。
        val scrollY = if (expanded) gridScrollY else 0f
        val fixedFirstCount = if (expanded) gridLayout(gridGeom(foldedFirstRowCells())).firstRowCount else 0
        // 折叠态刚性横滑：绘制层被 translate(-rowDragShiftPx)，槽位矩形仍是未平移坐标；
        // 命中时必须把触点按同一平移还原，否则拖动/惯性/吸附未结束时点到的是旧位置的邻居（预测态也会漂移）。
        val contentX = if (!expanded) x + rowDragShiftPx else x
        for (slot in slots) {
            val sx = if (slot.kind == KIND_SELECT) contentX else x
            val ry = if (slot.kind == KIND_SELECT && !(expanded && slot.index < fixedFirstCount)) y + scrollY else y
            if (slot.rect.contains(sx, ry)) return packHit(slot.kind, slot.index)
        }
        // 候选字容错命中：候选槽位之间、网格行间都有窄缝，落在缝里按最近候选算，
        // 不再出现「明明点到了候选字却因为指尖差几像素而没反应」。
        var bestKind = KIND_NONE
        var bestIndex = -1
        var bestDist = Float.MAX_VALUE
        val maxGapX = (if (expanded) 5f else 12f) * density
        val maxGapY = (if (expanded) 6f else 8f) * density
        for (slot in slots) {
            if (slot.kind != KIND_SELECT) continue
            val r = slot.rect
            val ry = if (expanded && slot.index < fixedFirstCount) y else y + scrollY
            val sx = if (!expanded) contentX else x
            val dx = when {
                sx < r.left -> r.left - sx
                sx > r.right -> sx - r.right
                else -> 0f
            }
            val dy = when {
                ry < r.top -> r.top - ry
                ry > r.bottom -> ry - r.bottom
                else -> 0f
            }
            if (dx > maxGapX || dy > maxGapY) continue
            val d = dx * dx + dy * dy
            if (d < bestDist) {
                bestDist = d
                bestKind = slot.kind
                bestIndex = slot.index
            }
        }
        if (bestKind == KIND_NONE) {
            // 工具按钮 12dp 中心容错回退（剪贴板/隐藏/设置），避免指尖擦边时落空
            val maxToolDist = 12f * density
            val maxToolDist2 = maxToolDist * maxToolDist
            for (slot in slots) {
                if (slot.kind != KIND_TOOL_BASE) continue
                val c = slot.rect
                val dx = x - c.centerX()
                val dy = y - c.centerY()
                val d = dx * dx + dy * dy
                if (d <= maxToolDist2 && d < bestDist) {
                    bestDist = d
                    bestKind = slot.kind
                    bestIndex = slot.index
                }
            }
        }
        return packHit(bestKind, bestIndex)
    }

    private fun packHit(kind: Int, index: Int): Long =
        (kind.toLong() shl 32) or ((index + 1).toLong() and 0xFFFFFFFFL)

    /** 停止惯性/回弹动画；snap=true 时吸附到最近整数槽位并清除剩余平移 */
    private fun stopRowFling(snap: Boolean) {
        removeCallbacks(rowFlingRunnable)
        rowFlingFramePosted = false
        if (!rowFlingRunning) {
            if (snap) {
                rowDragShiftPx = 0f
                rowDragScrollPx = rowOffset * rowDragStepPx
            }
            return
        }
        rowFlingRunning = false
        if (snap) {
            val slotsCount = activeWindowSlots()
            val offsets = rowOffsets(slotsCount)
            val target = if (rowFlingTarget >= 0) rowFlingTarget else CandidateSpacing.nearestRowOffset(rowDragScrollPx, offsets, candidates.size, slotsCount)
            rowFlingTarget = -1
            rowOffset = target
            rowDragScrollPx = offsets.getOrElse(target) { 0f }
            rowDragShiftPx = 0f
            invalidateSlots()
            invalidate(0, candidateRowTop.toInt().coerceAtLeast(0), width, height)
        }
    }

    /**
     * 应用折叠态横滑滚动像素：手指移多少内容带多少（1:1），越界按策略阻尼；
     * 视觉位移 = rowOffset*step + rowDragShiftPx，候选层按 shift 逐像素平移，箭头/竖线不动。
     */
    private fun applyRowScroll(rawScrollPx: Float, slotsCount: Int, applyResistance: Boolean = true) {
        if (slotsCount <= 0) return
        val offsets = rowOffsets(slotsCount)
        val maxOff = CandidateSpacing.maxOffset(candidates.size, slotsCount)
        val maxScroll = offsets.getOrElse(maxOff) { 0f }
        val s = if (!applyResistance) rawScrollPx else when {
            rawScrollPx < 0f -> rawScrollPx * CandidateSpacing.OVERSCROLL_RESISTANCE
            rawScrollPx > maxScroll -> maxScroll + (rawScrollPx - maxScroll) * CandidateSpacing.OVERSCROLL_RESISTANCE
            else -> rawScrollPx
        }
        rowDragScrollPx = s
        val off = CandidateSpacing.nearestRowOffset(s, offsets, candidates.size, slotsCount)
        // 视觉位移 = 全局偏移[off] + shift == s；slot 按全局刚性布局排，整体只平移 shift
        rowDragShiftPx = s - offsets.getOrElse(off) { 0f }
        if (off != rowOffset) {
            rowOffset = off
            invalidateSlots()
        }
        invalidate(0, candidateRowTop.toInt().coerceAtLeast(0), width, height)
    }

    /**
     * 横滑抬手：允许自然惯性减速滑行，并按速度预测最终槽位，OverScroller 只在该目标槽位区间内
     * 单调减速到精确目标（不越界、不回弹）；停止后不再二次吸附或继续移动。
     */
    private fun finishRowSwipe(velocityXPxPerSec: Float) {
        val slotsCount = activeWindowSlots()
        val offsets = rowOffsets(slotsCount)
        val step = rowDragStepPx
        val maxOff = CandidateSpacing.maxOffset(candidates.size, slotsCount)
        if (slotsCount <= 0 || step <= 0f || maxOff <= 0 || offsets.isEmpty()) {
            stopRowFling(true)
            return
        }
        val startScroll = rowDragScrollPx.coerceIn(0f, offsets.getOrElse(maxOff) { 0f })
        // 手指左滑（velocity<0）→ 内容滚动速度为正（露出后面的候选）
        // 注意：flingTargetOffset 入参是手指水平速度（左滑为负，内部再取反为滚动速度）；
        // 此前这里先 -velocity 再传入导致双重取反：左滑被预测成回到更小槽位（弹回 0）。
        val scrollVel = -velocityXPxPerSec
        val target = CandidateSpacing.rowFlingTargetFromFinger(startScroll, velocityXPxPerSec, step, candidates.size, slotsCount)
            .coerceIn(0, maxOff)
        val same = target == rowOffset && kotlin.math.abs(startScroll - offsets.getOrElse(rowOffset) { 0f }) < 0.5f
        val targetScroll = offsets.getOrElse(target) { 0f }
        if (same) {
            // 已精确对准目标槽位：直接定格
            rowFlingRunning = false
            rowFlingTarget = -1
            rowOffset = target
            rowDragScrollPx = targetScroll
            rowDragShiftPx = 0f
            invalidateSlots()
            invalidate(0, candidateRowTop.toInt().coerceAtLeast(0), width, height)
            return
        }
        // 低速/无速度也走短缓出吸附到最近槽位（不再瞬跳回弹）；标准惯性 180–420ms
        val duration = RowFlingPolicy.durationMs(startScroll, targetScroll, scrollVel).let { if (it <= 0) 140 else it }
        removeCallbacks(rowFlingRunnable)
        rowFlingFramePosted = false
        rowFlingRunning = true
        rowFlingTarget = target
        rowFlingStartScroll = startScroll
        rowFlingTargetScroll = targetScroll
        rowFlingStartNs = System.nanoTime()
        rowFlingDurationMs = duration
        // 时间驱动单调减速：任意起止方向都有效（修复 OverScroller min==max 时起止越界直接不动/跳变）
        scheduleRowFlingFrame()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                glowActive = true
                glowX = event.x
                glowY = event.y
                updateShaderTouch(event.x, event.y, 1f, force = true)
                // 工具栏直通：空输入态且按在工具栏带内时，按 x 与三个中心最近者确定 tool，
                // 不依赖 rect.contains / packHit / downIndex，避免三者被误路由成同一功能。
                if (isIdle()) {
                    val tool = CandidateSpacing.toolbarToolNearest(event.x, event.y, width.toFloat(), density)
                    if (tool >= 0) {
                        toolbarDownTool = tool
                        downX = event.x; downY = event.y
                        lastTouchX = event.x; lastTouchY = event.y
                        movedBeyondSlop = false
                        return true
                    }
                }
                // v0.9.280：空闲态且未命中任何工具栏图标时直接消费事件，不进入候选行几何计算
                // （此前会走 rowPos(rowOffset) → activeWindowSlots() → 空宽度数组越界导致整个输入法进程崩溃）
                if (isIdle()) return true
                toolbarDownTool = -1
                // 按下任何位置：停住正在滑行的候选窗口并吸附，保证箭头/候选点击命中当前窗口
                stopRowFling(true)
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                rowDragScrollPx = rowPos(rowOffset)
                rowDragShiftPx = 0f
                val h = hit(event.x, event.y)
                downKind = (h ushr 32).toInt()
                downIndex = (h and 0xFFFFFFFFL).toInt() - 1
                pressedKind = downKind
                pressedIndex = downIndex
                downX = event.x
                downY = event.y
                lastTouchY = event.y
                lastTouchX = event.x
                movedBeyondSlop = false
                gridScrolling = false
                rowPaging = false
                rowDragAccum = 0f
                invalidateSlot(pressedKind, pressedIndex)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (glowActive) {
                    val oldGlowX = glowX
                    val oldGlowY = glowY
                    glowX = event.x
                    glowY = event.y
                    if (glassMode && pressedKind != KIND_NONE && (oldGlowX != glowX || oldGlowY != glowY)) {
                        // 只刷新当前按下槽位的小矩形，交互高光跟手且不整栏重绘
                        invalidateSlot(pressedKind, pressedIndex)
                    }
                    // 展开态 shader 级表面高光：移动超过阈值才更新 uniform（节流，避免整栏频繁重绘）
                    updateShaderTouch(event.x, event.y, 1f)
                }
                if (toolbarDownTool >= 0) return true
                velocityTracker?.addMovement(event)
                // 展开网格：超过容错半径的垂直拖拽优先转为网格滚动；滚动手势不触发滑选/选词
                if (expanded && !gridScrolling) {
                    val sdx = event.x - downX
                    val sdy = event.y - downY
                    if (sdx * sdx + sdy * sdy > touchSlop * touchSlop && maxGridScroll() > 0f) {
                        gridScrolling = true
                        movedBeyondSlop = true
                    }
                }
                if (gridScrolling) {
                    gridScrollY -= event.y - lastTouchY
                    clampGridScroll()
                    lastTouchY = event.y
                    // 只刷新键区覆盖段（拼音行以下），不整栏重绘
                    invalidate(0, candidateRowTop.toInt().coerceAtLeast(0), width, height)
                    return true
                }
                if (rowPaging) {
                    // 连续跟手横滑：手指位移 1:1 映射到内容滚动像素，窗口逐像素跟随（左滑看后面的候选）
                    val slotsCount = activeWindowSlots()
                    val rawScroll = rowDragStartScrollPx - (event.x - downX)
                    applyRowScroll(rawScroll, slotsCount, applyResistance = true)
                    lastTouchX = event.x
                    return true
                }
                if (!movedBeyondSlop) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (dx * dx + dy * dy > touchSlop * touchSlop) {
                        movedBeyondSlop = true
                    }
                }
                if (!movedBeyondSlop) { lastTouchX = event.x; return true }
                // 折叠态：横向拖拽优先进入连续横滑（跟手位移 + 松手惯性/吸附）；只挪候选层，
                // 不 requestLayout（高度恒定），右侧箭头/竖线固定不动；横滑手势抬手不上屏候选。
                if (!rowPaging && CandidateSpacing.shouldBeginRowSwipe(
                        expanded = expanded,
                        downIsSelect = downKind == KIND_SELECT,
                        total = candidates.size,
                        slots = activeWindowSlots(),
                        absDx = kotlin.math.abs(event.x - downX),
                        absDy = kotlin.math.abs(event.y - downY),
                        swipeSlopPx = CandidateSpacing.ROW_SWIPE_START_DP * density
                    )) {
                    val slotsCount = activeWindowSlots()
                    val step = ((if (prediction) predictionUsablePx() else usablePx()) / slotsCount).coerceAtLeast(20f * density)
                    rowPaging = true
                    rowDragStepPx = step
                    rowDragStartScrollPx = rowPos(rowOffset)
                    rowDragAccum = 0f
                    val oldK = pressedKind
                    val oldI = pressedIndex
                    pressedKind = KIND_NONE
                    pressedIndex = -1
                    invalidateSlot(oldK, oldI)
                    applyRowScroll(rowDragStartScrollPx - (event.x - downX), slotsCount, applyResistance = true)
                    lastTouchX = event.x
                    return true
                }
                lastTouchX = event.x
                val h = hit(event.x, event.y)
                val k = (h ushr 32).toInt()
                val i = (h and 0xFFFFFFFFL).toInt() - 1
                if (downKind == KIND_SELECT) {
                    // 滑选：高亮跟随指尖下的候选；滑出候选区则取消选中
                    val nk = if (k == KIND_SELECT) k else KIND_NONE
                    val ni = if (k == KIND_SELECT) i else -1
                    if (nk != pressedKind || ni != pressedIndex) {
                        val oldK = pressedKind
                        val oldI = pressedIndex
                        pressedKind = nk
                        pressedIndex = ni
                        invalidateSlot(oldK, oldI)
                        invalidateSlot(nk, ni)
                    }
                } else if (k != pressedKind || i != pressedIndex) {
                    val oldK = pressedKind
                    val oldI = pressedIndex
                    pressedKind = k
                    pressedIndex = i
                    invalidateSlot(oldK, oldI)
                    invalidateSlot(k, i)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                glowActive = false
                updateShaderTouch(glowX, glowY, 0f, force = true)
                if (toolbarDownTool >= 0) {
                    val downTool = toolbarDownTool
                    toolbarDownTool = -1
                    val upTool = CandidateSpacing.toolbarToolNearest(event.x, event.y, width.toFloat(), density)
                    if (upTool == downTool) {
                        performClick()
                        dispatchTool(downTool)
                    }
                    return true
                }
                velocityTracker?.addMovement(event)
                var upVelocityX = 0f
                velocityTracker?.let {
                    it.computeCurrentVelocity(1000)
                    upVelocityX = it.xVelocity
                    it.recycle()
                }
                velocityTracker = null
                if (gridScrolling) {
                    // 滚动拖拽抬手：只停住网格，不上屏任何候选
                    gridScrolling = false
                    resetPress()
                    return true
                }
                if (rowPaging) {
                    // 横滑抬手：按速度惯性滑行并吸附到槽位，不上屏任何候选
                    finishRowSwipe(upVelocityX)
                    rowPaging = false
                    rowDragAccum = 0f
                    resetPress()
                    return true
                }
                performClick()
                val h = hit(event.x, event.y)
                val upK = (h ushr 32).toInt()
                val upI = (h and 0xFFFFFFFFL).toInt() - 1
                val dx = event.x - downX
                val dy = event.y - downY
                // 按钮/展开箭头用宽松 tap 半径，点不准时手指轻微抖动仍按按下项触发
                val tapRadius = maxOf(touchSlop, CandidateSpacing.ROW_SWIPE_START_DP * density)
                val withinSlop = dx * dx + dy * dy <= tapRadius * tapRadius
                val dk = downKind
                val di = downIndex
                resetPress()
                if (dk == KIND_NONE) return true
                var targetKind = KIND_NONE
                var targetIndex = -1
                if (dk == KIND_SELECT) {
                    // P0 真机「明明点中了，结果是旁边的词」：未进入横滑/网格滚动时，
                    // 抬手永远按 ACTION_DOWN 命中的候选上屏，绝不按指尖偏移后的 upI 重算邻居。
                    targetKind = KIND_SELECT
                    targetIndex = di
                } else {
                    targetKind = if ((upK == dk && upI == di) || withinSlop) dk else KIND_NONE
                    targetIndex = di
                }
                when (targetKind) {
                    KIND_SELECT -> if (targetIndex >= 0) onSelectListener?.onSelect(targetIndex)
                    KIND_EXPAND -> setExpanded(true)
                    KIND_COLLAPSE -> setExpanded(false)
                    KIND_TOOL_BASE -> dispatchTool(di)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                glowActive = false
                updateShaderTouch(glowX, glowY, 0f, force = true)
                toolbarDownTool = -1
                gridScrolling = false
                if (rowPaging) stopRowFling(true)
                rowPaging = false
                rowDragAccum = 0f
                velocityTracker?.recycle()
                velocityTracker = null
                downKind = KIND_NONE
                downIndex = -1
                resetPress()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun setExpanded(value: Boolean) {
        if (expanded == value) return
        expanded = value
        gridScrollY = 0f
        gridScrolling = false
        stopRowFling(false)
        rowPaging = false
        rowDragAccum = 0f
        rowDragScrollPx = 0f
        rowDragShiftPx = 0f
        updateNativeBackdrop()
        invalidateSlots()
        requestLayout()
        notifyAccessibilityChanged()
        invalidate()
    }

    // ---------- 无障碍（候选 / 展开 / 工具栏的虚拟节点） ----------

    private var a11yFocusedId = Int.MIN_VALUE

    private fun virtualIdForSlot(slot: Slot): Int = when (slot.kind) {
        KIND_SELECT -> slot.index + 1
        KIND_EXPAND -> 100
        KIND_COLLAPSE -> 101
        KIND_TOOL_BASE -> 200 + slot.index
        else -> -1
    }

    private fun slotForVirtualId(id: Int): Slot? {
        if (id <= 0) return null
        for (slot in currentSlots()) {
            if (virtualIdForSlot(slot) == id) return slot
        }
        return null
    }

    private fun slotLabel(slot: Slot): String = when (slot.kind) {
        KIND_SELECT -> {
            val word = candidates.getOrNull(slot.index) ?: ""
            if (prediction) "联想候选 ${slot.index + 1}：$word" else "候选 ${slot.index + 1}：$word"
        }
        KIND_EXPAND -> "展开更多候选"
        KIND_COLLAPSE -> "收起候选"
        KIND_TOOL_BASE -> when (slot.index) {
            TOOL_SETTINGS -> "设置"
            TOOL_CLIPBOARD -> "剪贴板"
            TOOL_HIDE -> "隐藏键盘"
            else -> "工具"
        }
        else -> ""
    }

    private fun activateSlot(slot: Slot) {
        when (slot.kind) {
            KIND_SELECT -> if (slot.index >= 0) onSelectListener?.onSelect(slot.index)
            KIND_EXPAND -> setExpanded(true)
            KIND_COLLAPSE -> setExpanded(false)
            KIND_TOOL_BASE -> dispatchTool(slot.index)
        }
    }

    private val accessibilityManager =
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager

    private fun sendVirtualAccessibilityEvent(id: Int, eventType: Int, text: CharSequence? = null) {
        val manager = accessibilityManager
        if (manager?.isEnabled != true) return
        val event = AccessibilityEvent.obtain(eventType)
        event.packageName = context.packageName
        event.className = "android.widget.Button"
        if (text != null) event.contentDescription = text
        event.setSource(this, id)
        parent?.requestSendAccessibilityEvent(this, event)
    }

    private fun notifyAccessibilityChanged() {
        if (accessibilityManager?.isEnabled != true || !isAttachedToWindow) return
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    private val a11yNodeProvider = object : AccessibilityNodeProvider() {
        override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
            if (virtualViewId == View.NO_ID) {
                val info = AccessibilityNodeInfo.obtain(this@CandidateBar)
                info.packageName = context.packageName
                info.className = CandidateBar::class.java.name
                info.contentDescription = when {
                    preedit.isNotEmpty() -> "候选栏，拼音 $preedit"
                    prediction -> "联想候选栏"
                    else -> "候选栏"
                }
                info.setParent(null)
                for (slot in currentSlots()) {
                    val id = virtualIdForSlot(slot)
                    if (id > 0) info.addChild(this@CandidateBar, id)
                }
                return info
            }
            val slot = slotForVirtualId(virtualViewId) ?: return null
            val info = AccessibilityNodeInfo.obtain()
            info.setSource(this@CandidateBar, virtualViewId)
            info.setParent(this@CandidateBar)
            info.packageName = context.packageName
            info.className = "android.widget.Button"
            val label = slotLabel(slot)
            info.contentDescription = label
            if (slot.kind == KIND_SELECT) info.text = candidates.getOrNull(slot.index)
            info.isEnabled = true
            info.isClickable = true
            info.isFocusable = true
            info.isSelected = pressedKind == slot.kind && pressedIndex == slot.index
            info.isLongClickable = false
            info.addAction(AccessibilityNodeInfo.ACTION_CLICK)
            info.isAccessibilityFocused = a11yFocusedId == virtualViewId
            if (a11yFocusedId == virtualViewId) info.addAction(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS)
            else info.addAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            val bounds = Rect()
            slot.rect.round(bounds)
            info.setBoundsInParent(bounds)
            val screen = Rect(bounds)
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            screen.offset(loc[0], loc[1])
            info.setBoundsInScreen(screen)
            info.isVisibleToUser = isShown
            return info
        }

        override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            if (virtualViewId == View.NO_ID) return false
            val slot = slotForVirtualId(virtualViewId) ?: return false
            return when (action) {
                AccessibilityNodeInfo.ACTION_CLICK -> {
                    activateSlot(slot)
                    sendVirtualAccessibilityEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED, slotLabel(slot))
                    true
                }
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                    if (a11yFocusedId != virtualViewId) {
                        a11yFocusedId = virtualViewId
                        invalidate()
                        sendVirtualAccessibilityEvent(virtualViewId,
                            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED, slotLabel(slot))
                    }
                    true
                }
                AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                    if (a11yFocusedId == virtualViewId) {
                        a11yFocusedId = Int.MIN_VALUE
                        invalidate()
                        sendVirtualAccessibilityEvent(virtualViewId,
                            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED, slotLabel(slot))
                    }
                    true
                }
                else -> false
            }
        }

        override fun findFocus(focus: Int): AccessibilityNodeInfo? {
            if (focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY && a11yFocusedId != Int.MIN_VALUE) {
                return createAccessibilityNodeInfo(a11yFocusedId)
            }
            return null
        }
    }

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider = a11yNodeProvider

    /** 按 kind/index 找当前槽位矩形（触摸局部重绘用）；找不到返回 null */
    private fun slotRect(kind: Int, index: Int): RectF? =
        currentSlots().firstOrNull { it.kind == kind && it.index == index }?.rect

    /** 只刷新单个槽位的小矩形；槽位不存在时回退整栏刷新 */
    private fun invalidateSlot(kind: Int, index: Int) {
        val r = if (kind == KIND_NONE) null else slotRect(kind, index)
        if (r == null) { invalidate(); return }
        val pad = 2f * density
        invalidate(
            (r.left - pad).toInt().coerceAtLeast(0),
            (r.top - pad).toInt().coerceAtLeast(0),
            (r.right + pad).toInt().coerceAtMost(width),
            (r.bottom + pad).toInt().coerceAtMost(height)
        )
    }

    private fun resetPress() {
        val oldKind = pressedKind
        val oldIndex = pressedIndex
        pressedKind = KIND_NONE
        pressedIndex = -1
        invalidateSlot(oldKind, oldIndex)
    }

    companion object {
        /** 一次最多展示并可选中的候选数（与 Rust 侧 MAX_CANDIDATES 对齐） */
        const val MAX_CANDIDATES = CandidateUi.MAX_CANDIDATES // v0.9.101：40（与 Rust 对齐；每键最多 40 个候选）

        /** 折叠态候选栏总高度（dp）：顶部发丝线下方固定占位，展开覆盖时不推动键盘 */
        const val FOLDED_HEIGHT_DP = CandidateSpacing.TOP_PAD_DP + CandidateSpacing.PREEDIT_ROW_DP +
            CandidateSpacing.CANDIDATE_ROW_DP + CandidateSpacing.BOTTOM_PAD_DP

        private const val CARET_BLINK_MS = 530L

        /** v0.9.278：shader 交互高光触点移动阈值（dp），超过才更新 uniform 并整栏刷新 */
        private const val SHADER_TOUCH_STEP_DP = 8f

        private const val KIND_NONE = 0
        private const val KIND_SELECT = 1
        private const val KIND_EXPAND = 2
        private const val KIND_COLLAPSE = 3
        private const val KIND_TOOL_BASE = 4

        const val TOOL_SETTINGS = 0
        const val TOOL_CLIPBOARD = 1
        const val TOOL_HIDE = 2
    }
}

/**
 * 面板布局等高策略（纯函数，不依赖 Android，可在宿主 JVM 单测里直接验证）。
 *
 * 折叠 / 展开 / 剪贴板三种状态下面板总高恒 = 折叠栏高 + 键区高；
 * 展开网格与剪贴板面板作为覆盖层只占键区那一段，自身增高不得顶高窗口。
 */
internal object PanelLayoutPolicy {

    /** 任一面板状态下的总高（px）：折叠栏 + 键区，展开/剪贴板都不改这个值 */
    fun panelHeightPx(foldedBarPx: Int, keyboardPx: Int): Int = foldedBarPx + keyboardPx

    /** 覆盖层（展开网格 / 剪贴板）可用高度：精确等于键区实测高度，不多占 */
    fun overlayHeightPx(keyboardPx: Int): Int = keyboardPx

    /** 最大滚动偏移：内容放得下时为 0，放不下时为 内容高-区域高 */
    fun maxScroll(contentH: Float, areaH: Float): Float =
        (contentH - areaH).coerceAtLeast(0f)

    /** 网格滚动偏移钳制：内容放得下时不滚动；放不下时滚动范围 0 .. 内容高-区域高 */
    fun clampScroll(scroll: Float, contentH: Float, areaH: Float): Float =
        scroll.coerceIn(0f, maxScroll(contentH, areaH))

    /**
     * 展开面板实际可见高度：IME 窗口/父容器可能比候选栏自测高度矮（例如应用自身底部面板占位后
     * 系统把输入法窗口裁短），此时以父容器实际可用高度为准，否则网格会误判「内容放得下」而无法滚动。
     * [parentH] <= 0（尚未布局/父容器未知）时退回 [measuredH]。
     */
    fun visiblePanelHeightPx(measuredH: Float, parentH: Float, topPx: Float): Float {
        if (parentH <= 0f) return measuredH
        val parentVisible = (parentH - topPx).coerceAtLeast(1f)
        return if (measuredH > 0f) minOf(measuredH, parentVisible) else parentVisible
    }
}
