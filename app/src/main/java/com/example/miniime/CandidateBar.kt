package com.example.miniime

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View

/**
 * 微信输入法「深色」一比一复刻候选栏：
 *  - 上一行：正在输入的拼音（如 ni'hao），左对齐，15dp 浅色字，末尾一根细光标；
 *  - 下一行：候选词。首选是 37×33dp 的浅灰圆角块 + 蓝字（#5C89D2），其余候选等距排在 42dp 的槽位上；
 *    右侧一根 1dp 竖线分隔，再右侧一个「∨」，点它把全部候选（最多 30 个）展开成 5 列网格，最后一格是「收起」。
 *
 * 尺寸与配色全部取自参考图像素（1256px 宽截图，按 411dp 屏宽折算）。
 * 没有拼音也没有候选时自动隐藏（View.GONE），键盘整体上移。
 * 点击候选通过 OnSelectListener.onSelect(index) 回调，index 与引擎候选列表下标一致。
 */
class CandidateBar(context: Context) : View(context) {

    /** 候选点击回调：index 为候选项在引擎候选列表中的下标 */
    fun interface OnSelectListener {
        fun onSelect(index: Int)
    }

    var onSelectListener: OnSelectListener? = null

    // ---------- 状态 ----------

    private var preedit: String = ""
    private var candidates: List<String> = emptyList()
    private var expanded = false

    private var pressedKind = KIND_NONE
    private var pressedIndex = -1

    private class Slot(val kind: Int, val index: Int, val rect: RectF)

    // ---------- 尺寸（dp，取自参考图） ----------

    private val density = resources.displayMetrics.density

    /** 候选栏顶部留白 */
    private val topPad = 5.2f

    /** 拼音行高度 */
    private val preH = 20f

    /** 候选行高度 */
    private val rowH = 34f

    /** 底部留白 */
    private val bottomPad = 6f

    /** 候选槽位节距（参考图 129px） */
    private val slotPitch = 42.2f

    /** 首选高亮块尺寸（参考图 113×106px） */
    private val chipW = 37f
    private val chipH = 34f
    private val chipRadius = 4f

    /** 左右留白（与键盘同一套：9dp） */
    private val sidePad = 9f

    /** 拼音文字左边距（参考图 56px） */
    private val preeditLeft = 18f

    /** 右侧竖线距离屏幕右边 64dp，箭头中心距离右边 36dp */
    private val dividerRight = 64f
    private val chevronRight = 36f

    private val gridRowH = 34f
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
    private val colorChipGlass = 0x0DFFFFFF
    private val colorCellGlass = 0x0DFFFFFF
    private val colorPressGlass = 0x2EFFFFFF
    private val colorRimGlass = 0x3DFFFFFF
    private val colorAccentGlass = 0xFF8FC2FF.toInt()
    private val colorGlassShadow = 0x99000000
    private var glassMode = false

    // ---------- 画笔 ----------

    private val bgPaint = Paint().apply { color = colorBg }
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

    /** 候选字号（参考图 58px 字高） */
    private val candTextSize = 19.5f
    private val preTextSize = 14.5f
    private val gridTextSize = 17.5f

    // 光标闪烁
    private val mainHandler = Handler(Looper.getMainLooper())
    private var caretOn = true
    private val caretRunnable = object : Runnable {
        override fun run() {
            if (preedit.isEmpty()) return
            caretOn = !caretOn
            invalidate()
            mainHandler.postDelayed(this, CARET_BLINK_MS)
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
        super.onDetachedFromWindow()
        mainHandler.removeCallbacks(caretRunnable)
    }

    private fun restartCaretBlink() {
        mainHandler.removeCallbacks(caretRunnable)
        caretOn = true
        if (preedit.isNotEmpty()) mainHandler.postDelayed(caretRunnable, CARET_BLINK_MS)
    }

    /** 切换液态玻璃：候选栏不自己画底，胶囊/格子换半透明色 */
    fun setGlassMode(on: Boolean) {
        if (glassMode == on) return
        glassMode = on
        val bg = if (on) 0x00000000 else colorBg
        bgPaint.color = bg
        setBackgroundColor(bg)
        // 玻璃上首选词换成更亮的蓝，其余文字加淡投影，保证亮背景可读
        firstPaint.color = if (on) colorAccentGlass else colorAccent
        collapsePaint.color = if (on) colorAccentGlass else colorAccent
        val blur = if (on) 2.4f else 0f
        candPaint.setShadowLayer(blur, 0f, 1f * density, colorGlassShadow)
        firstPaint.setShadowLayer(blur, 0f, 1f * density, colorGlassShadow)
        preeditPaint.setShadowLayer(if (on) 1f else 0f, 0f, 0.8f * density, colorGlassShadow)
        collapsePaint.setShadowLayer(blur, 0f, 1f * density, colorGlassShadow)
        chevronPaint.color = if (on) 0xCCFFFFFF.toInt() else colorChevron
        invalidate()
    }

    /** 更新候选栏内容（拼音 + 全部候选，内部只取前 MAX_CANDIDATES 个） */
    fun setState(preedit: String, candidates: List<String>) {
        val shown = candidates.take(MAX_CANDIDATES)
        if (shown == this.candidates && preedit == this.preedit) return
        this.preedit = preedit
        this.candidates = shown
        this.expanded = false
        this.pressedKind = KIND_NONE
        this.pressedIndex = -1
        restartCaretBlink()
        requestLayout()
        invalidate()
    }

    // ---------- 几何计算 ----------

    /** 内容起点固定：即使没有拼音也把拼音行的高度留着，保证候选栏高度恒定 */
    private val contentTop: Float
        get() = (topPad + preH) * density

    private fun collapsedMax(): Int {
        val usable = width / density - sidePad - chipW / 2f - dividerRight
        return ((usable / slotPitch).toInt() + 1).coerceIn(3, 8)
    }

    private fun visibleCount(): Int = minOf(candidates.size, collapsedMax())

    private fun gridRowCount(): Int = (candidates.size + 1 + GRID_COLS - 1) / GRID_COLS

    private fun gridHeight(): Float {
        val rows = gridRowCount()
        return (rows * gridRowH + (rows - 1) * gridGap) * density
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        // 高度恒定：拼音行 + 候选行 + 上下留白；展开网格时按行数变高（这是用户主动点击的结果）
        var h = topPad + preH + bottomPad
        h += if (expanded && candidates.isNotEmpty()) gridHeight() / density else rowH
        setMeasuredDimension(w, resolveSize((h * density).toInt(), heightMeasureSpec))
    }

    /** 折叠态：首选带高亮块，其余候选等距排在 42dp 槽位，右侧竖线 + 展开箭头 */
    private fun collapsedSlots(): List<Slot> {
        val out = ArrayList<Slot>(visibleCount() + 1)
        val n = visibleCount()
        if (n == 0) return out
        val top = contentTop
        val rowCenter = top + rowH * density / 2f
        val chevronCx = width - chevronRight * density
        val showChevron = candidates.size > n

        for (i in 0 until n) {
            val cx = sidePad * density + chipW * density / 2f + slotPitch * density * i
            val halfW = slotPitch * density / 2f - 2f * density
            out += Slot(KIND_SELECT, i, RectF(cx - halfW, top, cx + halfW, top + rowH * density))
        }
        if (showChevron) {
            out += Slot(
                KIND_EXPAND, -1,
                RectF(chevronCx - 20f * density, rowCenter - rowH * density / 2f, width.toFloat(), rowCenter + rowH * density / 2f)
            )
        }
        return out
    }

    /** 展开态：5 列网格，最后一格是「收起」 */
    private fun gridSlots(): List<Slot> {
        val n = candidates.size
        val totalCells = n + 1
        val cellW = (width - sidePad * 2f * density - gridGap * density * (GRID_COLS - 1)) / GRID_COLS
        val out = ArrayList<Slot>(totalCells)
        val top0 = contentTop
        for (cell in 0 until totalCells) {
            val r = cell / GRID_COLS
            val c = cell % GRID_COLS
            val l = sidePad * density + c * (cellW + gridGap * density)
            val t = top0 + r * (gridRowH + gridGap) * density
            val rect = RectF(l, t, l + cellW, t + gridRowH * density)
            if (cell < n) out += Slot(KIND_SELECT, cell, rect)
            else out += Slot(KIND_COLLAPSE, -1, rect)
        }
        return out
    }

    private fun currentSlots(): List<Slot> = if (expanded) gridSlots() else collapsedSlots()

    // ---------- 绘制 ----------

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        // ---- 上一行：正在输入的拼音 ----
        if (preedit.isNotEmpty()) {
            preeditPaint.textSize = preTextSize * density
            // 基线固定在 15.7dp（参考图里拼音基线在面板顶下 48px）
            val baseline = 15.7f * density
            val x = preeditLeft * density
            canvas.drawText(preedit, x, baseline, preeditPaint)
            if (caretOn) {
                val caretX = (x + preeditPaint.measureText(preedit) + 2f * density).coerceAtMost(width * 0.72f)
                val caretCy = baseline - 3.9f * density
                val half = 8f * density
                canvas.drawRoundRect(
                    caretX, caretCy - half, caretX + 1.5f * density, caretCy + half,
                    0.8f * density, 0.8f * density, caretPaint
                )
            }
        }

        // 没有候选时画一个空的候选框：候选栏常驻，键盘高度就不会因为出现候选而跳动
        if (candidates.isEmpty()) {
            drawEmptyChip(canvas)
            return
        }

        val slots = currentSlots()
        if (!expanded) {
            // 右侧竖线（候选区与箭头之间的分隔）
            val dividerX = width - dividerRight * density
            val rowCenter = contentTop + rowH * density / 2f
            canvas.drawLine(dividerX, rowCenter - 10f * density, dividerX, rowCenter + 10f * density, dividerPaint)
        }

        for (slot in slots) {
            val pressed = slot.kind == pressedKind && slot.index == pressedIndex
            when (slot.kind) {
                KIND_SELECT -> {
                    if (!expanded) {
                        if (slot.index == 0) drawFirstChip(canvas, slot, pressed) else drawPlainCandidate(canvas, slot, pressed)
                    } else {
                        drawGridCell(canvas, slot, slot.index == 0, pressed)
                    }
                }
                KIND_EXPAND -> {
                    chevronPaint.color = if (pressed) 0xFFFFFFFF.toInt() else colorChevron
                    drawChevron(canvas, slot.rect.centerX(), slot.rect.centerY())
                    chevronPaint.color = colorChevron
                }
                KIND_COLLAPSE -> {
                    if (pressed) {
                        canvas.drawRoundRect(slot.rect, gridRadius * density, gridRadius * density, pressPaint)
                    }
                    collapsePaint.textSize = gridTextSize * density
                    val baseline = slot.rect.centerY() - (collapsePaint.descent() + collapsePaint.ascent()) / 2f
                    canvas.drawText("收起", slot.rect.centerX(), baseline, collapsePaint)
                }
            }
        }
    }

    /**
     * 玻璃表面（候选框、首选胶囊、展开网格共用）：和键帽同一套 Liquid Glass 光照——
     * 玻璃体竖向渐变 + 镜面边缘（顶部最亮、两侧淡出、底部回光）。比之前的 5% 白 + 24% 白边
     * 更实，浅色 App 背景下也看得清。
     */
    private fun drawGlassSurface(canvas: Canvas, rect: RectF, radius: Float, pressed: Boolean) {
        val top = rect.top
        val bottom = rect.bottom
        if (pressed) {
            chipPaint.shader = null
            chipPaint.color = colorPressGlass
        } else {
            chipPaint.shader = LinearGradient(
                0f, top, 0f, bottom,
                intArrayOf(0x38FFFFFF, 0x1CFFFFFF, 0x1FFFFFFF, 0x33FFFFFF),
                floatArrayOf(0f, 0.42f, 0.82f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(rect, radius, radius, chipPaint)
        chipPaint.shader = null

        val stroke = 1.2f * density
        rimPaint.strokeWidth = stroke
        if (pressed) {
            rimPaint.shader = null
            rimPaint.color = 0x99FFFFFF.toInt()
        } else {
            rimPaint.shader = LinearGradient(
                0f, top, 0f, bottom,
                intArrayOf(0xB3FFFFFF.toInt(), 0x66FFFFFF, 0x40FFFFFF, 0x73FFFFFF),
                floatArrayOf(0f, 0.18f, 0.72f, 1f), Shader.TileMode.CLAMP
            )
        }
        val rim = RectF(rect)
        rim.inset(stroke / 2f, stroke / 2f)
        canvas.drawRoundRect(rim, (radius - stroke / 2f).coerceAtLeast(0f), (radius - stroke / 2f).coerceAtLeast(0f), rimPaint)
        rimPaint.shader = null
    }

    /** 空候选框：玻璃圆角框，常驻占住首选候选的位置 */
    private fun drawEmptyChip(canvas: Canvas) {
        val cx = sidePad * density + chipW * density / 2f
        val cy = contentTop + rowH * density / 2f
        val chip = RectF(
            cx - chipW * density / 2f, cy - chipH * density / 2f,
            cx + chipW * density / 2f, cy + chipH * density / 2f
        )
        val r = chipRadius * density
        if (glassMode) {
            drawGlassSurface(canvas, chip, r, false)
        } else {
            chipPaint.shader = null
            chipPaint.color = colorChip
            canvas.drawRoundRect(chip, r, r, chipPaint)
            rimPaint.shader = null
            rimPaint.strokeWidth = 1f * density
            rimPaint.color = 0xFF3A3A3A.toInt()
            val rim = RectF(chip)
            rim.inset(0.5f * density, 0.5f * density)
            canvas.drawRoundRect(rim, r - 0.5f * density, r - 0.5f * density, rimPaint)
        }
    }

    /** 首选：浅灰圆角块 + 蓝字 */
    private fun drawFirstChip(canvas: Canvas, slot: Slot, pressed: Boolean) {
        val cx = slot.rect.centerX()
        val cy = slot.rect.centerY()
        val chip = RectF(
            cx - chipW * density / 2f, cy - chipH * density / 2f,
            cx + chipW * density / 2f, cy + chipH * density / 2f
        )
        val r = chipRadius * density
        if (glassMode) {
            drawGlassSurface(canvas, chip, r, pressed)
        } else {
            chipPaint.shader = null
            chipPaint.color = if (pressed) 0xFF3C3C3C.toInt() else colorChip
            canvas.drawRoundRect(chip, r, r, chipPaint)
        }
        drawFittedText(canvas, candidates[0], chip, firstPaint, candTextSize * density)
    }

    /** 普通候选：纯文字，按下时给一层极淡的底 */
    private fun drawPlainCandidate(canvas: Canvas, slot: Slot, pressed: Boolean) {
        if (pressed) {
            val bg = RectF(slot.rect)
            bg.inset(2f * density, 2f * density)
            canvas.drawRoundRect(bg, chipRadius * density, chipRadius * density, pressPaint)
        }
        drawFittedText(canvas, candidates[slot.index], slot.rect, candPaint, candTextSize * density)
    }

    /** 展开网格里的一格：首选蓝字，其余白字，全部浅灰圆角块 */
    private fun drawGridCell(canvas: Canvas, slot: Slot, first: Boolean, pressed: Boolean) {
        val r = gridRadius * density
        if (glassMode) {
            drawGlassSurface(canvas, slot.rect, r, pressed)
        } else {
            cellPaint.shader = null
            cellPaint.color = if (pressed) 0xFF3C3C3C.toInt() else colorCell
            canvas.drawRoundRect(slot.rect, r, r, cellPaint)
        }
        drawFittedText(
            canvas, candidates[slot.index], slot.rect,
            if (first) firstPaint else candPaint, gridTextSize * density
        )
    }

    /** 在 rect 内居中绘制文字；放不下时按比例缩小字号（最小 10dp） */
    private fun drawFittedText(canvas: Canvas, text: String, rect: RectF, paint: Paint, maxSize: Float) {
        paint.textSize = maxSize
        val maxW = rect.width() - 6f * density
        val rawW = paint.measureText(text)
        if (rawW > maxW && rawW > 0f) {
            paint.textSize = (maxSize * maxW / rawW).coerceAtLeast(10f * density)
        }
        val baseline = rect.centerY() - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(text, rect.centerX(), baseline, paint)
    }

    /** 「∨」箭头：宽 16dp、高 9dp、线宽 1.15dp（参考图 50×28px） */
    private fun drawChevron(canvas: Canvas, cx: Float, cy: Float) {
        val half = 8f * density
        val h = 4.5f * density
        chevronPaint.strokeWidth = 1.15f * density
        val path = Path().apply {
            moveTo(cx - half, cy - h)
            lineTo(cx, cy + h)
            lineTo(cx + half, cy - h)
        }
        canvas.drawPath(path, chevronPaint)
    }

    // ---------- 触摸 ----------

    private fun hit(x: Float, y: Float): Pair<Int, Int> {
        if (candidates.isEmpty()) return KIND_NONE to -1
        for (slot in currentSlots()) {
            if (slot.rect.contains(x, y)) return slot.kind to slot.index
        }
        return KIND_NONE to -1
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val (k, i) = hit(event.x, event.y)
                pressedKind = k
                pressedIndex = i
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val (k, i) = hit(event.x, event.y)
                if (k != pressedKind || i != pressedIndex) {
                    pressedKind = k
                    pressedIndex = i
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val downK = pressedKind
                val downI = pressedIndex
                val (upK, upI) = hit(event.x, event.y)
                pressedKind = KIND_NONE
                pressedIndex = -1
                invalidate()
                if (downK == KIND_NONE || downK != upK || downI != upI) return true
                when (downK) {
                    KIND_SELECT -> onSelectListener?.onSelect(downI)
                    KIND_EXPAND -> {
                        expanded = true
                        requestLayout()
                        invalidate()
                    }
                    KIND_COLLAPSE -> {
                        expanded = false
                        requestLayout()
                        invalidate()
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressedKind = KIND_NONE
                pressedIndex = -1
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        /** 一次最多展示并可选中的候选数（与 Rust 侧 MAX_CANDIDATES 对齐） */
        const val MAX_CANDIDATES = 30

        /** 展开网格的列数 */
        private const val GRID_COLS = 5

        private const val CARET_BLINK_MS = 530L

        private const val KIND_NONE = 0
        private const val KIND_SELECT = 1
        private const val KIND_EXPAND = 2
        private const val KIND_COLLAPSE = 3
    }
}
