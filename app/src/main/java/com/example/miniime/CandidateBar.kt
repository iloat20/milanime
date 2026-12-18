package com.example.miniime

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider

/**
 * 微信输入法「深色」一比一复刻候选栏：
 *  - 上一行：正在输入的拼音（如 ni'hao），左对齐，15dp 浅色字，末尾一根细光标；
 *  - 下一行：候选词。首选是 37×33dp 的浅灰圆角块 + 蓝字（#5C89D2），其余候选等距排在 42dp 的槽位上；
 *    右侧一根 1dp 竖线分隔，再右侧一个「∨」，点它把全部候选（最多 30 个）展开成 5 列网格；「收起」固定在展开箭头同一位置。
 *
 * 尺寸与配色全部取自参考图像素（1256px 宽截图，按 411dp 屏宽折算）。
 * 没有拼音也没有候选时自动隐藏（View.GONE），键盘整体上移。
 * 点击候选通过 OnSelectListener.onSelect(index) 回调，index 与引擎候选列表下标一致。
 */
class CandidateBar(context: Context) : View(context) {

    /** 候选点击回调：index 为候选项在当前显示列表中的下标 */
    fun interface OnSelectListener {
        fun onSelect(index: Int)
    }

    var onSelectListener: OnSelectListener? = null

    /** 空闲态候选栏里的工具栏图标点击回调：0=设置 1=剪贴板 2=隐藏键盘 */
    var onToolbarListener: ((Int) -> Unit)? = null

    /** 长按候选回调（用于「不再推荐」本地隐藏），index 为当前显示列表下标 */
    var onLongPressListener: ((Int) -> Unit)? = null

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

    /** 设置折叠态候选字号（sp，12~18）：全行统一字号，变化时重测宽度并重排槽位 */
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
        val want = glassMode && expanded && candidates.isNotEmpty() &&
            backdropRadiusPx > 0f && NativeBackdrop.isSupported()
        if (want) {
            val ok = NativeBackdrop.applyLiquidGlass(this, backdropRadiusPx, 1.18f)
            backdropApplied = ok
            if (!ok) NativeBackdrop.clear(this)
        } else {
            if (backdropApplied || NativeBackdrop.isSupported()) NativeBackdrop.clear(this)
            backdropApplied = false
        }
    }


    // ---------- 状态 ----------

    private var preedit: String = ""
    private var candidates: List<String> = emptyList()
    private var expanded = false
    /** 是否处于上屏后联想态（与组字候选区分，仅影响状态判断，不改变字号和样式） */
    private var prediction = false

    private var pressedKind = KIND_NONE
    private var pressedIndex = -1
    /** 本次按下的原始目标与落点：抬手容错、滑动选词与长按防误触都用这一组状态 */
    private var downKind = KIND_NONE
    private var downIndex = -1
    private var downX = 0f
    private var downY = 0f
    private var movedBeyondSlop = false

    private class Slot(val kind: Int, val index: Int, val rect: RectF)

    /** 槽位矩形缓存：只在候选/宽度/展开态变化时重建，onDraw 与触摸命中不再每帧分配 ArrayList/RectF */
    private var cachedSlots: List<Slot>? = null
    private var cachedSlotsWidth = -1
    private var cachedSlotMode = -1          // 0 折叠 1 展开
    private var cachedSlotCount = -1         // 折叠态槽位数
    private var cachedSlotVisible = -1       // 折叠态候选数
    private var cachedSlotChevron = false    // 折叠态是否显示展开箭头
    private var cachedSlotTopMode = false    // 4 字候选 5 槽时展开箭头是否移到拼音行右侧
    private var cachedSlotTotal = -1         // 展开态候选总数
    private var cachedSlotsSource: List<String>? = null // 候选文字变化时槽位几何必须失效（可变槽宽）
    private var cachedPreeditWidth = -1f

    /** 候选文字宽度缓存：每批候选只 measureText 一次，供槽位数/箭头判定/网格列数复用 */
    private var cachedCandidateWidths = FloatArray(0)
    private var cachedWidthsSource: List<String>? = null
    private var cachedWidthsTextSize = -1f
    /** 展开网格文字宽度缓存：只在候选/字号/格子宽度变化时测量，按下拖动不逐帧 measureText */
    private var gridTextWidths = FloatArray(0)
    private var gridWidthsSource: List<String>? = null
    private var gridWidthsTextSize = -1f
    private var gridWidthsCellW = -1f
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
        if (cachedCandidateWidths.size < n) cachedCandidateWidths = FloatArray(n)
        // 折叠态只用到前 maxVisible 个候选的宽度；展开网格不依赖这份宽度缓存
        val measureCount = minOf(n, maxVisible.coerceIn(4, 8))
        if (measureCount > 0) {
            candPaint.textSize = sizePx
            for (i in 0 until measureCount) cachedCandidateWidths[i] = candPaint.measureText(candidates[i])
        }
        cachedWidthsSource = candidates
        cachedWidthsTextSize = sizePx
        return cachedCandidateWidths
    }

    private fun ensureGridWidths(cellW: Float): FloatArray {
        val sizePx = gridTextSize * density
        if (gridWidthsSource === candidates && gridWidthsTextSize == sizePx && gridWidthsCellW == cellW) {
            return gridTextWidths
        }
        val n = candidates.size
        if (gridTextWidths.size < n) gridTextWidths = FloatArray(n)
        if (n > 0) {
            candPaint.textSize = sizePx
            for (i in 0 until n) gridTextWidths[i] = candPaint.measureText(candidates[i])
        }
        gridWidthsSource = candidates
        gridWidthsTextSize = sizePx
        gridWidthsCellW = cellW
        return gridTextWidths
    }

    private fun invalidateSlots() {
        cachedSlots = null
    }

    // ---------- 尺寸（dp，取自参考图） ----------

    private val density = resources.displayMetrics.density

    /** 候选栏触摸容错与滑选阈值：8dp */
    private val touchSlop = 8f * density

    /** 候选栏顶部留白 */
    private val topPad = 4f

    /** 拼音行高度 */
    private val preH = 18f

    /** 候选行高度 */
    private val rowH = 32f

    /** 底部留白（与键盘顶部留白组合后，面板顶到首排键 216px @density3.5） */
    private val bottomPad = 2.14f


    /** 首选高亮块尺寸（参考图 113×106px） */
    private val chipW = 37f
    private val chipH = 34f
    private val chipRadius = 4f

    /** 左右留白（与键盘同一套：9dp） */
    private val sidePad = 4f

    /** 拼音文字左边距（参考图 56px） */
    private val preeditLeft = 18f

    /** 右侧竖线距离屏幕右边 42dp，箭头中心距离右边 20dp（收紧右侧留白，把更多宽度还给候选词） */
    private val dividerRight = 42f
    private val chevronRight = 20f

    private val gridRowH = 32f
    private val gridGap = 6f
    private val gridRadius = 6f

    // ---------- 配色（取自参考图像素） ----------

    private val colorBg = 0xFF050505.toInt()
    private val colorText = 0xFFE9E9E9.toInt()
    private val colorPreedit = 0xFFE7E7E7.toInt()
    private val colorAccent = 0xFF5C89D2.toInt()
    private val colorDivider = 0xFF686868.toInt()
    private val colorChevron = 0xFFE7E7E7.toInt()
    private val colorChip = 0xFF2A2A2A.toInt()
    private val colorCell = 0xFF2A2A2A.toInt()

    // 液态玻璃：首选胶囊与展开网格也是透明玻璃体 + 1dp 亮边，面板底色由 ImeService 的容器画
    // 浅色液态玻璃配色：深色文字直接画在半透明面板上，强调色用更深的蓝保证对比度
    private val colorTextGlass = 0xFF17171A.toInt()
    private val colorSubGlass = 0x99000000.toInt()
    private val colorAccentGlass = 0xFF2F6FD6.toInt()
    private val colorChevronGlass = 0xCC17171A.toInt()
    private val colorGlassShadow = 0x00000000
    private var glassMode = false
    /** 原生 Backdrop 模糊半径（px）与当前是否已生效 */
    private var backdropRadiusPx = 0f
    private var backdropApplied = false

    // ---------- 画笔 ----------

    private val bgPaint = Paint().apply { color = colorBg }
    private val expandedBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chevronPath = Path()
    private val pressRect = RectF()
    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colorChip }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colorCell }
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1FFFFFFF }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorDivider
        strokeWidth = 1f * resources.displayMetrics.density
    }
    private val caretPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF808080.toInt() }

    private val typefaceRegular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val typefaceMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val preeditPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorPreedit
        textAlign = Paint.Align.LEFT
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
    private val collapsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorAccent
        textAlign = Paint.Align.CENTER
        typeface = typefaceRegular
    }

    // 空闲态工具栏图标：与键盘同一套线稿风格，画在候选栏里，打字时自动隐藏
    private val toolShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val toolBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A2A2A.toInt() }
    private val toolBgPressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3E3E3E.toInt() }
    private val toolStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFFDEDEDE.toInt()
    }
    private val toolFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFDEDEDE.toInt() }
    private val toolRect = RectF()
    private val toolPath = Path()
    /** 工具栏圆钮半径：参考图 110px 直径 @density3.5 = 31.4dp */
    private val toolRadius = 15.7f
    private val toolSize = 31.4f
    /** 圆钮圆心相对面板顶（候选栏坐标）高度：参考图 105px = 30dp */
    private val toolbarCenterY = 30f
    /** 圆钮圆心到左右屏幕边缘：参考图 110px / 112px */
    private val toolEdgeLeft = 31.4f
    private val toolEdgeRight = 32f
    /** 剪贴板圆钮与右侧下拉圆钮的圆心距：参考图 149px = 42.6dp */
    private val toolGapClipboardToHide = 42.6f

    /** 候选字号（sp，参考截图 17.5sp；设置页可调，全行统一字号） */
    private var candTextSize = PreferenceRules.CAND_FONT_DEFAULT
    private val preTextSize = 13.5f
    private val gridTextSize = 15.5f

    // 光标闪烁
    private val mainHandler = Handler(Looper.getMainLooper())
    private var caretOn = true
    /** 窗口是否可见：隐藏键盘期间彻底停掉光标定时器，避免后台空转耗电 */
    private var windowVisible = true
    private val caretRunnable = object : Runnable {
        override fun run() {
            if (preedit.isEmpty() || !windowVisible || !isAttachedToWindow) return
            caretOn = !caretOn
            invalidate()
            mainHandler.postDelayed(this, CARET_BLINK_MS)
        }
    }

    // 状态切换时的候选行归位动效：仅在空闲↔组字、组字↔联想切换时触发，不干扰逐键输入
    private var settleStartNs = 0L
    private var settleRunning = false
    private val settleRunnable = object : Runnable {
        override fun run() {
            if (!settleRunning || !windowVisible) return
            val ms = (System.nanoTime() - settleStartNs) / 1_000_000f
            if (ms >= SETTLE_MS) { settleRunning = false }
            invalidate()
            if (settleRunning) postOnAnimation(this)
        }
    }

    // 长按候选：按住选中槽位超过 380ms 触发一次，松手不再上屏
    private var longPressFired = false
    private val longPressRunnable = Runnable {
        if (pressedKind == KIND_SELECT && pressedIndex >= 0) {
            longPressFired = true
            val idx = pressedIndex
            pressedKind = KIND_NONE
            pressedIndex = -1
            invalidate()
            onLongPressListener?.invoke(idx)
        }
    }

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

    override fun onDetachedFromWindow() {
        if (backdropApplied || NativeBackdrop.isSupported()) NativeBackdrop.clear(this)
        backdropApplied = false
        super.onDetachedFromWindow()
        mainHandler.removeCallbacks(caretRunnable)
        mainHandler.removeCallbacks(longPressRunnable)
        mainHandler.removeCallbacks(settleRunnable)
        settleRunning = false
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
            mainHandler.removeCallbacks(longPressRunnable)
            settleRunning = false
            removeCallbacks(settleRunnable)
            longPressFired = false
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
        val bg = if (on) 0x00000000 else colorBg
        bgPaint.color = bg
        setBackgroundColor(bg)
        // 浅色玻璃：深色文字 + 深蓝强调色，按压态用更亮的白色底
        firstPaint.color = if (on) colorAccentGlass else colorAccent
        collapsePaint.color = if (on) colorAccentGlass else colorAccent
        candPaint.color = if (on) colorTextGlass else colorText
        preeditPaint.color = if (on) colorSubGlass else colorPreedit
        caretPaint.color = if (on) colorAccentGlass else 0xFF808080.toInt()
        candPaint.setShadowLayer(0f, 0f, 0f, 0)
        firstPaint.setShadowLayer(0f, 0f, 0f, 0)
        preeditPaint.setShadowLayer(0f, 0f, 0f, 0)
        collapsePaint.setShadowLayer(0f, 0f, 0f, 0)
        chevronPaint.color = if (on) colorChevronGlass else colorChevron
        dividerPaint.color = if (on) 0x33000000 else colorDivider
        pressPaint.color = if (on) 0x18000000 else 0x1FFFFFFF
        toolBgPaint.color = if (on) 0xD9FFFFFF.toInt() else 0xFF2A2A2A.toInt()
        toolBgPressPaint.color = if (on) 0xFFFFFFFF.toInt() else 0xFF3E3E3E.toInt()
        toolStrokePaint.color = if (on) 0xFF181818.toInt() else 0xFFDEDEDE.toInt()
        toolFillPaint.color = if (on) 0xFF181818.toInt() else 0xFFDEDEDE.toInt()
        updateNativeBackdrop()
        invalidate()
    }

    /** 更新候选栏内容（拼音 + 全部候选，内部只取前 MAX_CANDIDATES 个）；prediction=true 表示上屏后联想态 */
    fun setState(preedit: String, candidates: List<String>, prediction: Boolean = false) {
        // 候选数量正常不超过上限，直接复用传入列表视图，避免每次按键都 take() 新建列表
        val shown = if (candidates.size > MAX_CANDIDATES) candidates.subList(0, MAX_CANDIDATES) else candidates
        val pred = prediction && preedit.isEmpty()
        // 传入列表常是每次快照新建的 subList 视图，引用相等很难命中；逐项比较最多 8 个字符串避免无效重绘
        if (preedit == this.preedit && pred == this.prediction && shown.size == this.candidates.size) {
            var same = true
            for (i in shown.indices) if (shown[i] != this.candidates[i]) { same = false; break }
            if (same) return
        }
        val wasExpanded = expanded
        val wasIdle = isIdle()
        val wasComposing = this.preedit.isNotEmpty()
        this.preedit = preedit
        this.candidates = shown
        this.prediction = pred
        // 拼音宽度只在内容变化时量一次，光标绘制不再每帧 measureText
        preeditPaint.textSize = preTextSize * density
        cachedPreeditWidth = if (preedit.isEmpty()) 0f else preeditPaint.measureText(preedit)
        // 折叠态槽位几何只取决于宽度/槽位数/是否显示箭头；普通逐键输入时直接复用旧槽位，避免每键分配一组 RectF
        if (wasExpanded) invalidateSlots()
        this.expanded = false
        updateNativeBackdrop()
        this.pressedKind = KIND_NONE
        this.pressedIndex = -1
        this.downKind = KIND_NONE
        this.downIndex = -1
        this.movedBeyondSlop = false
        this.longPressFired = false
        mainHandler.removeCallbacks(longPressRunnable)
        restartCaretBlink()
        // 高度恒定（未展开时与候选数量无关），内容更新只重绘不重新布局；
        // 但若之前是展开网格，折叠回单行后必须重新布局，否则会留下整块网格高度的空白
        if (wasExpanded) requestLayout()
        // 空闲工具栏↔候选、拼音组字结束→联想：候选行从上方 4dp 缓动归位（120ms），
        // 同一次组字内的逐键刷新不触发，避免候选行随打字抖动。
        val nowIdle = isIdle()
        val composingNow = preedit.isNotEmpty()
        if (!nowIdle && (wasIdle != nowIdle || wasComposing != composingNow || wasExpanded)) startSettle()
        notifyAccessibilityChanged()
        invalidate()
    }

    private fun startSettle() {
        settleStartNs = System.nanoTime()
        settleRunning = true
        removeCallbacks(settleRunnable)
        postOnAnimation(settleRunnable)
    }

    // ---------- 几何计算 ----------

    /** 内容起点固定：即使没有拼音也把拼音行的高度留着，保证候选栏高度恒定 */
    private val contentTop: Float
        get() = (topPad + preH) * density

    /** 空闲态（无拼音、无候选）：候选栏显示工具栏图标；开始打字后图标隐藏换成候选 */
    private fun isIdle(): Boolean = preedit.isEmpty() && candidates.isEmpty()

    /**
     * 折叠态实际使用的槽位数：单字候选默认 8 个、两字词语最多 6 个；
     * 三字/四字候选固定 5 个（不因宽度回退槽位，也绝不压缩字号/文字）；
     * 其余词语/长短语在最长候选放不下时继续减少槽位数（可降到 1 个），避免固定字号下候选互相重叠。
     */
    private fun effectiveSlotCount(): Int {
        val first = candidates.firstOrNull()
        val limit = PreferenceRules.candidateSlotLimit(maxVisible, first)
        if (PreferenceRules.prefersFiveSlots(first) && limit >= 5 && candidates.isNotEmpty()) return 5
        val widths = ensureCandidateWidths()
        for (slots in limit downTo 1) {
            val n = minOf(candidates.size, slots)
            if (n <= 0) return limit
            val usablePx = usableWidthForSlots(slots) * density
            if (CandidateSpacing.fits(widths, n, usablePx, density)) return slots
        }
        return 1
    }

    /**
     * 四字（或含四字）候选在 5 槽下，正常右侧箭头区 42dp 会把候选槽压到约 62dp，
     * 四字词在固定 17.5sp 下需要约 70dp，导致首尾贴边/拥挤。此时把展开箭头移到拼音行右侧，
     * 候选行拿回完整宽度；折叠箭头与展开态「收起」仍保持同一位置。
     */
    private fun usesTopChevron(): Boolean {
        if (candidates.size <= 5) return false
        val first = candidates.firstOrNull() ?: return false
        if (!PreferenceRules.prefersFiveSlots(first)) return false
        if (PreferenceRules.candidateSlotLimit(maxVisible, first) < 5) return false
        val widths = ensureCandidateWidths()
        val normalAvailPx = ((width / density - sidePad - dividerRight).coerceAtLeast(1f)) * density
        return CandidateSpacing.needsTopChevron(widths, normalAvailPx, density)
    }

    /** 给 slots 个槽位时每行可用宽度（dp）：候选多于槽位时要预留右侧展开箭头 42dp */
    private fun usableWidthForSlots(slots: Int): Float {
        val reserveDivider = candidates.size > slots && !usesTopChevron()
        val rightPad = if (reserveDivider) dividerRight else sidePad
        return (width / density - sidePad - rightPad).coerceAtLeast(80f)
    }

    /** 当前行是否需要右侧箭头/竖线位置：候选数超过本行实际槽位数时预留右侧 42dp */
    private fun needsChevronSpace(): Boolean {
        if (candidates.isEmpty()) return false
        return candidates.size > effectiveSlotCount() && !usesTopChevron()
    }

    private fun usableWidthDp(): Float {
        val rightPad = if (needsChevronSpace()) dividerRight else sidePad
        return (width / density - sidePad - rightPad).coerceAtLeast(80f)
    }

    /** 顶部箭头/收起按钮热区：折叠与展开完全同位同尺寸（拼音行右侧 40dp 宽） */
    private fun topChevronRect(): RectF =
        RectF(width - 40f * density, topPad * density, width.toFloat(), contentTop)

    /** 展开网格首行可放候选数：顶部箭头模式把「收起」放在拼音行，首行可放满 cols 个 */
    private fun gridFirstRow(cols: Int): Int = if (usesTopChevron()) cols else cols - 1

    /** 每个候选槽位的宽度（dp）：可用宽度平均分给实际槽位数 */
    private fun slotWidthDp(slots: Int): Float = (usableWidthForSlots(slots) / slots).coerceAtLeast(24f)

    private fun visibleCount(): Int = minOf(candidates.size, effectiveSlotCount())

    /** 空闲态工具栏槽位缓存：宽高不变时复用，避免无候选空闲重绘时每次分配 ArrayList/Slot/RectF */
    private var cachedToolbarSlots: List<Slot>? = null
    private var cachedToolbarW = -1
    private var cachedToolbarH = -1

    /** 空闲态工具栏槽位：左侧设置，右侧剪贴板 + 隐藏键盘（已移除表情与语音入口） */
    private fun toolbarSlots(): List<Slot> {
        val cached = cachedToolbarSlots
        if (cached != null && cachedToolbarW == width && cachedToolbarH == height) return cached
        val out = ArrayList<Slot>(4)
        val cy = toolbarCenterY * density
        val half = (toolSize / 2f + 4f) * density
        val settingsCx = toolEdgeLeft * density
        out += Slot(KIND_TOOL_BASE, TOOL_SETTINGS, RectF(settingsCx - half, cy - half, settingsCx + half, cy + half))
        val hideCx = width - toolEdgeRight * density
        out += Slot(KIND_TOOL_BASE, TOOL_HIDE, RectF(hideCx - half, cy - half, hideCx + half, cy + half))
        val clipCx = hideCx - toolGapClipboardToHide * density
        out += Slot(KIND_TOOL_BASE, TOOL_CLIPBOARD, RectF(clipCx - half, cy - half, clipCx + half, cy + half))
        cachedToolbarSlots = out
        cachedToolbarW = width
        cachedToolbarH = height
        return out
    }

    /**
     * 展开网格列数：优先 5 列；若最长候选在固定字号下放不进格子，则降到 4/3 列，
     * 保证候选字号始终不缩小、不压缩；超长短语最低回退到 2 列，避免格子文字互相重叠。
     */
    private fun gridColumns(): Int {
        if (candidates.isEmpty()) return GRID_COLS
        val avail = (width / density - sidePad * 2f).coerceAtLeast(120f)
        val sizePx = gridTextSize * density
        candPaint.textSize = sizePx
        var maxW = 0f
        for (i in candidates.indices) {
            val w = candPaint.measureText(candidates[i])
            if (w > maxW) maxW = w
        }
        val maxWdp = maxW / density
        for (cols in GRID_COLS downTo 2) {
            val cellW = (avail - gridGap * (cols - 1)) / cols
            if (maxWdp <= cellW + 1f) return cols
        }
        return 2
    }

    private fun gridRowCount(): Int {
        val cols = gridColumns()
        val n = candidates.size
        if (n <= 0) return 1
        // 常规模式首行右侧一格留给「收起」按钮；顶部箭头模式下抽离到拼音行，首行放满
        val firstRow = gridFirstRow(cols)
        if (n <= firstRow) return 1
        return 1 + (n - firstRow + cols - 1) / cols
    }

    private fun gridHeight(): Float {
        val rows = gridRowCount()
        return (rows * gridRowH + (rows - 1) * gridGap) * density
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        // 折叠态高度恒定；展开时自身按网格行数变高，作为覆盖层向下盖住键盘（键盘位置不变）
        var h = topPad + preH + bottomPad
        h += if (expanded && candidates.isNotEmpty()) gridHeight() / density else rowH
        setMeasuredDimension(w, resolveSize((h * density).toInt(), heightMeasureSpec))
    }

    /** 折叠态：首选带高亮块，其余候选等距排在 42dp 槽位，右侧竖线 + 展开箭头 */
    private fun collapsedSlots(slotsCount: Int, n: Int): List<Slot> {
        val out = ArrayList<Slot>(n + 1)
        if (n == 0) return out
        val top = contentTop
        val rowCenter = top + rowH * density / 2f
        val chevronCx = width - chevronRight * density
        val showChevron = candidates.size > n

        // 可变槽宽：按每个候选文字宽度分配槽位，剩余宽度平均外扩；
        // 4 字词占更宽、3 字词占更窄，后续候选自然右移，候选词之间保持同一舒适间距。
        val widths = ensureCandidateWidths()
        val availablePx = usableWidthForSlots(slotsCount) * density
        val slotWidths = CandidateSpacing.distributeWidths(widths, n, availablePx)
        var x = sidePad * density
        for (i in 0 until n) {
            val sw = slotWidths[i]
            val tw = if (i < widths.size) widths[i] else sw
            val extra = sw - tw
            val inset = minOf(2f * density, maxOf(0f, extra * 0.25f))
            val cx = x + sw / 2f
            val halfW = maxOf(1f * density, sw / 2f - inset)
            out += Slot(KIND_SELECT, i, RectF(cx - halfW, top, cx + halfW, top + rowH * density))
            x += sw
        }
        if (showChevron) {
            if (usesTopChevron()) {
                out += Slot(KIND_EXPAND, -1, topChevronRect())
            } else {
                out += Slot(
                    KIND_EXPAND, -1,
                    RectF(chevronCx - 20f * density, rowCenter - rowH * density / 2f, width.toFloat(), rowCenter + rowH * density / 2f)
                )
            }
        }
        return out
    }

    /** 展开态：5 列网格；首行右侧一格固定为「收起」按钮，与折叠态展开箭头完全同位同尺寸 */
    private fun gridSlots(): List<Slot> {
        val n = candidates.size
        val cols = gridColumns()
        val topMode = usesTopChevron()
        val firstRow = gridFirstRow(cols)
        val cellW = (width - sidePad * 2f * density - gridGap * density * (cols - 1)) / cols
        val out = ArrayList<Slot>(n + 1)
        val top0 = contentTop
        for (i in 0 until n) {
            val r: Int
            val c: Int
            if (i < firstRow) {
                r = 0; c = i
            } else {
                val k = i - firstRow
                r = 1 + k / cols
                c = k % cols
            }
            val l = sidePad * density + c * (cellW + gridGap * density)
            val t = top0 + r * (gridRowH + gridGap) * density
            out += Slot(KIND_SELECT, i, RectF(l, t, l + cellW, t + gridRowH * density))
        }
        // 收起热区与折叠态展开箭头 slot 完全一致（常规在候选行右侧；四字拥挤模式在拼音行右侧）
        if (topMode) {
            out += Slot(KIND_COLLAPSE, -1, topChevronRect())
        } else {
            val chevronCx = width - chevronRight * density
            val rowCenter = top0 + rowH * density / 2f
            out += Slot(
                KIND_COLLAPSE, -1,
                RectF(chevronCx - 20f * density, rowCenter - rowH * density / 2f, width.toFloat(), rowCenter + rowH * density / 2f)
            )
        }
        return out
    }

    private fun currentSlots(): List<Slot> {
        if (!expanded && isIdle()) return toolbarSlots()
        val cached = cachedSlots
        val topMode = usesTopChevron()
        if (!expanded) {
            val slotsCount = effectiveSlotCount()
            val n = minOf(candidates.size, slotsCount)
            val chevron = candidates.size > n
            if (cached != null && cachedSlotsWidth == width && cachedSlotMode == 0 &&
                cachedSlotCount == slotsCount && cachedSlotVisible == n && cachedSlotChevron == chevron &&
                cachedSlotTopMode == topMode && cachedSlotsSource === candidates) {
                return cached
            }
            val built = collapsedSlots(slotsCount, n)
            cachedSlots = built
            cachedSlotsSource = candidates
            cachedSlotsWidth = width
            cachedSlotMode = 0
            cachedSlotCount = slotsCount
            cachedSlotVisible = n
            cachedSlotChevron = chevron
            cachedSlotTopMode = topMode
            return built
        }
        if (cached != null && cachedSlotsWidth == width && cachedSlotMode == 1 &&
            cachedSlotTotal == candidates.size && cachedSlotTopMode == topMode &&
            cachedSlotsSource === candidates) {
            return cached
        }
        val built = gridSlots()
        cachedSlots = built
        cachedSlotsSource = candidates
        cachedSlotsWidth = width
        cachedSlotMode = 1
        cachedSlotTotal = candidates.size
        cachedSlotTopMode = topMode
        return built
    }

    // ---------- 绘制 ----------

    override fun onDraw(canvas: Canvas) {
        if (expanded && candidates.isNotEmpty()) {
            // 展开网格覆盖在键盘上方：QPR2+ 用原生 Backdrop 实时模糊下方键帽，再叠半透明磨砂色；
            // 老系统或非玻璃模式回退不透明底色，保证候选文字可读。
            expandedBgPaint.color = when {
                glassMode && backdropApplied -> 0xB8F7F7F5.toInt()
                glassMode -> 0xFFF6F6F3.toInt()
                (bgPaint.color ushr 24) == 0xFF -> bgPaint.color
                else -> 0xFF050505.toInt()
            }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), expandedBgPaint)
        } else {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        }

        // ---- 上一行：正在输入的拼音 ----
        if (preedit.isNotEmpty()) {
            preeditPaint.textSize = preTextSize * density
            // 基线固定在 15.7dp（参考图里拼音基线在面板顶下 48px）
            val baseline = (topPad + 10.2f) * density
            val x = preeditLeft * density
            canvas.drawText(preedit, x, baseline, preeditPaint)
            if (caretOn) {
                val pw = if (cachedPreeditWidth >= 0f) cachedPreeditWidth else preeditPaint.measureText(preedit)
                val caretX = (x + pw + 2f * density).coerceAtMost(width * 0.72f)
                val caretCy = baseline - 3.9f * density
                val half = 8f * density
                canvas.drawRoundRect(
                    caretX, caretCy - half, caretX + 1.5f * density, caretCy + half,
                    0.8f * density, 0.8f * density, caretPaint
                )
            }
        }

        // 空闲态：候选栏里显示工具栏图标（表情 / 剪贴板 / 设置），打字开始即隐藏换成候选
        if (isIdle()) {
            drawToolbar(canvas)
            return
        }
        // 没有候选时什么都不画（不画框）：候选栏高度仍固定占位，键盘不会跳动
        if (candidates.isEmpty()) return

        val slots = currentSlots()
        // 归位动效：候选行整体从 -4dp 处三次缓出落回正常位置（只影响候选行，不动拼音与光标）
        var settleDy = 0f
        if (settleRunning) {
            val t = ((System.nanoTime() - settleStartNs) / 1_000_000f / SETTLE_MS).coerceIn(0f, 1f)
            if (t >= 1f) {
                settleRunning = false
            } else {
                val inv = 1f - t
                settleDy = -inv * inv * inv * 4f * density
            }
        }
        val translated = settleDy != 0f
        if (translated) {
            canvas.save()
            canvas.translate(0f, settleDy)
        }
        if (!expanded && candidates.size > visibleCount() && !usesTopChevron()) {
            // 右侧竖线（仅有更多候选且箭头留在候选行时才画）
            val dividerX = width - dividerRight * density
            val rowCenter = contentTop + rowH * density / 2f
            canvas.drawLine(dividerX, rowCenter - 10f * density, dividerX, rowCenter + 10f * density, dividerPaint)
        }

        for (slot in slots) {
            val pressed = slot.kind == pressedKind && slot.index == pressedIndex
            when (slot.kind) {
                KIND_SELECT -> {
                    if (expanded) drawGridCell(canvas, slot, slot.index == 0, pressed)
                    else drawCandidate(canvas, slot, slot.index == 0, pressed)
                }
                KIND_EXPAND -> {
                    val normal = if (glassMode) colorChevronGlass else colorChevron
                    chevronPaint.color = if (pressed) (if (glassMode) 0xFF17171A.toInt() else 0xFFFFFFFF.toInt()) else normal
                    drawChevron(canvas, slot.rect.centerX(), slot.rect.centerY())
                }
                KIND_COLLAPSE -> {
                    if (pressed) {
                        canvas.drawRoundRect(slot.rect, gridRadius * density, gridRadius * density, pressPaint)
                    }
                    collapsePaint.textSize = gridTextSize * density
                    val baseline = slot.rect.centerY() - (collapsePaint.descent() + collapsePaint.ascent()) / 2f
                    canvas.drawText("收起", slot.rect.centerX(), baseline, collapsePaint)
                }
                KIND_TOOL_BASE -> drawToolIcon(canvas, slot.index, slot.rect.centerX(), slot.rect.centerY(), pressed)
            }
        }
        if (translated) canvas.restore()
    }

    /** 折叠态候选：固定字号纯文字（不画任何框），首选用亮一点的蓝色，按下给一层极淡的底 */
    private fun drawCandidate(canvas: Canvas, slot: Slot, first: Boolean, pressed: Boolean) {
        if (first && !glassMode) {
            // 黑夜模式首选：深灰圆角底块 + 蓝字（与深色候选栏一致）
            val widths = ensureCandidateWidths()
            val limit = minOf(candidates.size, maxVisible.coerceIn(4, 8))
            val tw = if (slot.index < limit && slot.index < widths.size) widths[slot.index]
                else { firstPaint.textSize = candTextSize * density; firstPaint.measureText(candidates[slot.index]) }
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
        drawFixedText(canvas, candidates[slot.index], slot.rect, if (first) firstPaint else candPaint, candTextSize * density)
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
        val text = candidates[slot.index]
        val baseline = slot.rect.centerY() + baselineOffset(gridTextSize * density)
        // 字号始终不缩小、不做水平压缩；列数已按最长候选宽度自适应
        canvas.drawText(text, slot.rect.centerX(), baseline, paint)
    }

    /**
     * 固定字号居中绘制：所有候选永远同一字号，绝不做水平压缩/缩小；
     * 槽位数已按最长候选宽度自适应，保证文字完整且大小一致。
     */
    private fun drawFixedText(canvas: Canvas, text: String, rect: RectF, paint: Paint, fixedSize: Float) {
        paint.textSize = fixedSize
        val baseline = rect.centerY() + baselineOffset(fixedSize)
        canvas.drawText(text, rect.centerX(), baseline, paint)
    }

    // ---------- 空闲态工具栏图标（线稿矢量，与键盘图标同一画风） ----------

    private fun drawToolbar(canvas: Canvas) {
        val cy = toolbarCenterY * density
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
            // 极淡中性投影：参考图圆钮下方略暗于面板，无蓝调
            toolShadowPaint.color = 0x12000000
            toolShadowPaint.style = Paint.Style.FILL
            toolShadowPaint.setMaskFilter(BlurMaskFilter(2.4f * density, BlurMaskFilter.Blur.NORMAL))
            canvas.drawCircle(cx, cy + 1.0f * density, r, toolShadowPaint)
            toolShadowPaint.setMaskFilter(null)
        }
        canvas.drawCircle(cx, cy, r, if (pressed) toolBgPressPaint else toolBgPaint)
        toolStrokePaint.strokeWidth = (if (glassMode) 2.4f else 1.55f) * density
        when (icon) {
            TOOL_SETTINGS -> drawGear(canvas, cx, cy)
            TOOL_CLIPBOARD -> drawClipboard(canvas, cx, cy)
            TOOL_HIDE -> drawHideChevron(canvas, cx, cy)
        }
    }

    /** 参考图左侧工具箱/公文包图标：圆角箱体 + 顶部提手 + 中间箱盖线与锁扣 */
    private fun drawBriefcase(canvas: Canvas, cx: Float, cy: Float) {
        val d = density
        val bw = 17.4f * d
        val bh = 12.2f * d
        val top = cy - 4.8f * d
        val left = cx - bw / 2f
        val right = cx + bw / 2f
        toolRect.set(left, top, right, top + bh)
        canvas.drawRoundRect(toolRect, 2.8f * d, 2.8f * d, toolStrokePaint)

        // 提手（顶部圆角 U 形）
        val hw = 3.2f * d
        val hTop = top - 3.5f * d
        toolPath.reset()
        toolPath.moveTo(cx - hw, top + 0.3f * d)
        toolPath.lineTo(cx - hw, hTop + 1.5f * d)
        toolPath.quadTo(cx - hw, hTop, cx - hw + 1.5f * d, hTop)
        toolPath.lineTo(cx + hw - 1.5f * d, hTop)
        toolPath.quadTo(cx + hw, hTop, cx + hw, hTop + 1.5f * d)
        toolPath.lineTo(cx + hw, top + 0.3f * d)
        canvas.drawPath(toolPath, toolStrokePaint)

        // 箱盖分界线 + 中央锁扣
        val seamY = top + bh * 0.40f
        canvas.drawLine(left, seamY, right, seamY, toolStrokePaint)
        canvas.drawLine(cx, seamY, cx, seamY + 2.6f * d, toolStrokePaint)
    }

    private fun drawSmile(canvas: Canvas, cx: Float, cy: Float) {
        val r = 7.6f * density
        canvas.drawCircle(cx, cy, r, toolStrokePaint)
        val e = 1.25f * density
        canvas.drawCircle(cx - 2.9f * density, cy - 1.8f * density, e, toolFillPaint)
        canvas.drawCircle(cx + 2.9f * density, cy - 1.8f * density, e, toolFillPaint)
        toolRect.set(cx - 4.4f * density, cy - 1.2f * density, cx + 4.4f * density, cy + 5.2f * density)
        canvas.drawArc(toolRect, 28f, 124f, false, toolStrokePaint)
    }

    /** 剪贴板：参考图 48×56px @density3.5 ≈ 13.7×16dp，粗线稿 */
    /** 麦克风线稿图标：竖胶囊 + 半圆托架 + 短柄，与其它工具栏图标同画笔 */
    private fun drawMic(canvas: Canvas, cx: Float, cy: Float) {
        val d = density
        val stroke = toolStrokePaint.strokeWidth
        toolStrokePaint.style = Paint.Style.STROKE
        toolStrokePaint.strokeCap = Paint.Cap.ROUND
        toolStrokePaint.strokeJoin = Paint.Join.ROUND
        val capsule = RectF(cx - 2.6f * d, cy - 8.2f * d, cx + 2.6f * d, cy + 0.8f * d)
        canvas.drawRoundRect(capsule, 2.6f * d, 2.6f * d, toolStrokePaint)
        val arc = RectF(cx - 6.0f * d, cy - 4.6f * d, cx + 6.0f * d, cy + 6.2f * d)
        canvas.drawArc(arc, 0f, 180f, false, toolStrokePaint)
        canvas.drawLine(cx, cy + 6.2f * d, cx, cy + 9.6f * d, toolStrokePaint)
        canvas.drawLine(cx - 3.4f * d, cy + 9.6f * d, cx + 3.4f * d, cy + 9.6f * d, toolStrokePaint)
        toolStrokePaint.strokeWidth = stroke
    }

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

    private fun drawGear(canvas: Canvas, cx: Float, cy: Float) {
        val save = canvas.save()
        canvas.translate(cx, cy)
        val tw = 2.5f * density
        val th = 3.2f * density
        val tr = 1.1f * density
        val dist = 6.9f * density
        for (i in 0 until 8) {
            canvas.save()
            canvas.rotate(i * 45f)
            toolRect.set(-tw / 2f, -dist - th / 2f, tw / 2f, -dist + th / 2f)
            canvas.drawRoundRect(toolRect, tr, tr, toolStrokePaint)
            canvas.restore()
        }
        canvas.restoreToCount(save)
        canvas.drawCircle(cx, cy, 5.3f * density, toolStrokePaint)
        canvas.drawCircle(cx, cy, 1.9f * density, toolStrokePaint)
    }

    /** 隐藏键盘的粗线「∨」：参考图 44×24px @density3.5 ≈ 12.6×6.9dp，线宽 2.4dp */
    private fun drawHideChevron(canvas: Canvas, cx: Float, cy: Float) {
        val d = density
        val half = 5.9f * d
        val h = 3.1f * d
        toolStrokePaint.strokeWidth = 2.4f * d
        toolPath.reset()
        toolPath.moveTo(cx - half, cy - h)
        toolPath.lineTo(cx, cy + h)
        toolPath.lineTo(cx + half, cy - h)
        canvas.drawPath(toolPath, toolStrokePaint)
    }

    /** 候选栏右侧展开/收起用的小箭头：宽 16dp、高 9dp、线宽 1.15dp（参考图 50×28px） */
    private fun drawChevron(canvas: Canvas, cx: Float, cy: Float) {
        val half = 8f * density
        val h = 4.5f * density
        chevronPaint.strokeWidth = 1.15f * density
        chevronPath.reset()
        chevronPath.moveTo(cx - half, cy - h)
        chevronPath.lineTo(cx, cy + h)
        chevronPath.lineTo(cx + half, cy - h)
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
        for (slot in slots) {
            if (slot.rect.contains(x, y)) return packHit(slot.kind, slot.index)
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
            val dx = when {
                x < r.left -> r.left - x
                x > r.right -> x - r.right
                else -> 0f
            }
            val dy = when {
                y < r.top -> r.top - y
                y > r.bottom -> y - r.bottom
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
        return packHit(bestKind, bestIndex)
    }

    private fun packHit(kind: Int, index: Int): Long =
        (kind.toLong() shl 32) or ((index + 1).toLong() and 0xFFFFFFFFL)

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (settleRunning) {
                    settleRunning = false
                    removeCallbacks(settleRunnable)
                }
                val h = hit(event.x, event.y)
                downKind = (h ushr 32).toInt()
                downIndex = (h and 0xFFFFFFFFL).toInt() - 1
                pressedKind = downKind
                pressedIndex = downIndex
                downX = event.x
                downY = event.y
                movedBeyondSlop = false
                longPressFired = false
                mainHandler.removeCallbacks(longPressRunnable)
                if (pressedKind == KIND_SELECT && pressedIndex >= 0) {
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!movedBeyondSlop) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (dx * dx + dy * dy > touchSlop * touchSlop) {
                        movedBeyondSlop = true
                        // 手指开始滑动就取消长按计时，避免滑选途中误触发「长按删词/不再推荐」
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                }
                if (!movedBeyondSlop || longPressFired) return true
                val h = hit(event.x, event.y)
                val k = (h ushr 32).toInt()
                val i = (h and 0xFFFFFFFFL).toInt() - 1
                if (downKind == KIND_SELECT) {
                    // 滑选：高亮跟随指尖下的候选；滑出候选区则取消选中
                    val nk = if (k == KIND_SELECT) k else KIND_NONE
                    val ni = if (k == KIND_SELECT) i else -1
                    if (nk != pressedKind || ni != pressedIndex) {
                        pressedKind = nk
                        pressedIndex = ni
                        invalidate()
                    }
                } else if (k != pressedKind || i != pressedIndex) {
                    pressedKind = k
                    pressedIndex = i
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (longPressFired) {
                    longPressFired = false
                    resetPress()
                    return true
                }
                performClick()
                val h = hit(event.x, event.y)
                val upK = (h ushr 32).toInt()
                val upI = (h and 0xFFFFFFFFL).toInt() - 1
                val dx = event.x - downX
                val dy = event.y - downY
                val withinSlop = dx * dx + dy * dy <= touchSlop * touchSlop
                val dk = downKind
                val di = downIndex
                resetPress()
                if (dk == KIND_NONE) return true
                var targetKind = KIND_NONE
                var targetIndex = -1
                if (dk == KIND_SELECT) {
                    targetKind = when {
                        // 轻微抖动仍按最开始按下的候选，不因指尖刚过槽位边界就误选邻居
                        !movedBeyondSlop && withinSlop -> dk
                        // 明确滑动后松手：按指尖最后停留的候选上屏
                        upK == KIND_SELECT -> KIND_SELECT
                        withinSlop -> dk
                        else -> KIND_NONE
                    }
                    targetIndex = when {
                        targetKind == KIND_NONE -> -1
                        upK == KIND_SELECT && movedBeyondSlop -> upI
                        else -> di
                    }
                } else {
                    targetKind = if ((upK == dk && upI == di) || withinSlop) dk else KIND_NONE
                    targetIndex = di
                }
                when (targetKind) {
                    KIND_SELECT -> if (targetIndex >= 0) onSelectListener?.onSelect(targetIndex)
                    KIND_EXPAND -> setExpanded(true)
                    KIND_COLLAPSE -> setExpanded(false)
                    KIND_TOOL_BASE -> onToolbarListener?.invoke(di)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                longPressFired = false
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
            KIND_TOOL_BASE -> onToolbarListener?.invoke(slot.index)
        }
    }

    private fun sendVirtualAccessibilityEvent(id: Int, eventType: Int, text: CharSequence? = null) {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        if (manager?.isEnabled != true) return
        val event = AccessibilityEvent.obtain(eventType)
        event.packageName = context.packageName
        event.className = "android.widget.Button"
        if (text != null) event.contentDescription = text
        event.setSource(this, id)
        parent?.requestSendAccessibilityEvent(this, event)
    }

    private fun notifyAccessibilityChanged() {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        if (manager?.isEnabled == true && isAttachedToWindow) {
            sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }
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
            val longClickable = slot.kind == KIND_SELECT && onLongPressListener != null
            info.isLongClickable = longClickable
            info.addAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (longClickable) info.addAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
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
                AccessibilityNodeInfo.ACTION_LONG_CLICK -> {
                    if (slot.kind == KIND_SELECT && onLongPressListener != null && slot.index >= 0) {
                        onLongPressListener?.invoke(slot.index)
                        sendVirtualAccessibilityEvent(virtualViewId,
                            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED, slotLabel(slot))
                        true
                    } else false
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

    private fun resetPress() {
        pressedKind = KIND_NONE
        pressedIndex = -1
        invalidate()
    }

    companion object {
        /** 一次最多展示并可选中的候选数（与 Rust 侧 MAX_CANDIDATES 对齐） */
        const val MAX_CANDIDATES = 30
        private const val SETTLE_MS = 120f

        /** 展开网格的列数（固定，不随候选长度切换） */
        private const val GRID_COLS = 5

        /** 折叠态候选栏总高度（dp）：顶部发丝线下方固定占位，展开覆盖时不推动键盘 */
        const val FOLDED_HEIGHT_DP = 56.14f

        private const val CARET_BLINK_MS = 530L
        private const val LONG_PRESS_MS = 380L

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
