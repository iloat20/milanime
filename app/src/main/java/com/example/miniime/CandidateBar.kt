package com.example.miniime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View

/**
 * 候选栏（两行结构，对应参考图）：
 *  - 上一行：正在输入的拼音（如 ni'hao），左对齐大字 + 闪烁光标；
 *  - 下一行：候选词。首选是蓝色液态玻璃胶囊（高亮），其余是浅色文字；
 *    候选多于 5 个时右侧出现「∨」，点它把全部候选（最多 30 个）展开成 5 列网格，网格最后一格是「收起」。
 *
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

    /** 当前按下的热点：类型 + 下标（见 KIND_* 常量） */
    private var pressedKind = KIND_NONE
    private var pressedIndex = -1

    private class Slot(val kind: Int, val index: Int, val rect: RectF)

    // ---------- 尺寸 ----------

    private val density = resources.displayMetrics.density
    private val topPad = 10f * density
    private val bottomPad = 8f * density
    private val preH = 32f * density
    private val rowH = 46f * density
    private val gridRowH = 38f * density
    private val gridGap = 6f * density
    private val sidePad = 12f * density
    private val chevronW = 36f * density
    private val pillGap = 6f * density

    // ---------- 画笔 ----------

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x14FFFFFF; strokeWidth = 1f * density }

    private val preeditPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF4F5F7.toInt()
        textAlign = Paint.Align.LEFT
    }
    private val caretPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF7FA8FF.toInt() }

    private val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x4DFFFFFF
    }
    private val pressOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2EFFFFFF }

    private val firstTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val candTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFEDF0F4.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val gridFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x24FFFFFF
    }
    private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFFA9B6CC.toInt()
    }
    private val accentTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8FB4FF.toInt()
        textAlign = Paint.Align.CENTER
    }

    private val firstTextSize = 19f * density
    private val candTextSize = 19f * density
    private val gridTextSize = 16f * density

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
        setBackgroundColor(Color.TRANSPARENT)
        visibility = GONE
        // 明确关闭系统音效与触感反馈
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

    /**
     * 更新候选栏内容（拼音 + 全部候选，内部只取前 MAX_CANDIDATES 个）。
     * 内容变化时自动收起展开网格；纯空态自动隐藏。
     */
    fun setState(preedit: String, candidates: List<String>) {
        val shown = candidates.take(MAX_CANDIDATES)
        if (shown == this.candidates && preedit == this.preedit) return
        this.preedit = preedit
        this.candidates = shown
        this.expanded = false
        this.pressedKind = KIND_NONE
        this.pressedIndex = -1
        visibility = if (shown.isEmpty() && preedit.isEmpty()) GONE else VISIBLE
        restartCaretBlink()
        requestLayout()
        invalidate()
    }

    // ---------- 几何计算 ----------

    private val contentTop: Float
        get() = topPad + (if (preedit.isNotEmpty()) preH else 0f)

    private fun gridRowCount(): Int = (candidates.size + 1 + GRID_COLS - 1) / GRID_COLS

    private fun gridHeight(): Float {
        val rows = gridRowCount()
        return rows * gridRowH + (rows - 1) * gridGap
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val visible = candidates.isNotEmpty() || preedit.isNotEmpty()
        val desired = if (!visible) 0 else {
            var h = topPad + bottomPad
            if (preedit.isNotEmpty()) h += preH
            h += if (expanded) gridHeight() else rowH
            h
        }
        setMeasuredDimension(w, resolveSize(desired.toInt(), heightMeasureSpec))
    }

    /** 折叠态：首选蓝色胶囊 + 其余最多 4 个均分槽位 + 右侧展开箭头 */
    private fun collapsedSlots(): List<Slot> {
        val n = candidates.size
        val out = ArrayList<Slot>(n + 1)
        if (n == 0) return out
        val top = contentTop
        val bottom = top + rowH
        val showChevron = n > COLLAPSED_MAX
        val rightLimit = width - sidePad - (if (showChevron) chevronW else 0f)

        // 首选胶囊：宽度按文字量，上下留出一点呼吸空间
        firstTextPaint.textSize = firstTextSize
        val firstTextW = firstTextPaint.measureText(candidates[0])
        val maxFirstW = minOf(rightLimit - sidePad, width * 0.46f).coerceAtLeast(48f * density)
        val firstW = (firstTextW + 30f * density).coerceIn(48f * density, maxFirstW)
        val firstRect = RectF(sidePad, top + 2f * density, sidePad + firstW, bottom - 5f * density)
        out += Slot(KIND_SELECT, 0, firstRect)

        var x = firstRect.right + pillGap
        val others = minOf(n - 1, COLLAPSED_MAX - 1)
        if (others > 0) {
            val slotW = (rightLimit - x) / others
            for (i in 1..others) {
                val l = x + (i - 1) * slotW
                out += Slot(KIND_SELECT, i, RectF(l + 2f * density, top, l + slotW - 2f * density, bottom))
            }
        }

        if (showChevron) {
            out += Slot(KIND_EXPAND, -1, RectF(rightLimit, top, width - 4f * density, bottom))
        }
        return out
    }

    /** 展开态：5 列网格，最后一格是「收起」 */
    private fun gridSlots(): List<Slot> {
        val n = candidates.size
        val totalCells = n + 1
        val cellW = (width - sidePad * 2 - gridGap * (GRID_COLS - 1)) / GRID_COLS
        val out = ArrayList<Slot>(totalCells)
        val top0 = contentTop
        for (cell in 0 until totalCells) {
            val r = cell / GRID_COLS
            val c = cell % GRID_COLS
            val l = sidePad + c * (cellW + gridGap)
            val t = top0 + r * (gridRowH + gridGap)
            val rect = RectF(l, t, l + cellW, t + gridRowH)
            if (cell < n) out += Slot(KIND_SELECT, cell, rect) else out += Slot(KIND_COLLAPSE, -1, rect)
        }
        return out
    }

    private fun currentSlots(): List<Slot> = if (expanded) gridSlots() else collapsedSlots()

    // ---------- 绘制 ----------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // 面板底色：与键盘同一套深色液态玻璃渐变，顶部大圆角
        val r = 22f * density
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, height.toFloat(),
            0xFF181A20.toInt(), 0xFF0E1013.toInt(), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(-r, -r, width + r, height + r, r, r, bgPaint)
        // 底部一根发丝线与键盘分界
        canvas.drawLine(0f, height - 0.5f * density, width.toFloat(), height - 0.5f * density, hairlinePaint)

        // ---- 上一行：正在输入的拼音 ----
        if (preedit.isNotEmpty()) {
            preeditPaint.textSize = 21f * density
            val rowCenterY = topPad + preH / 2f
            val baseline = rowCenterY - (preeditPaint.descent() + preeditPaint.ascent()) / 2f
            val x = 16f * density
            canvas.save()
            canvas.drawText(preedit, x, baseline, preeditPaint)
            canvas.restore()
            // 光标：跟在拼音后面的一条细竖线，闪烁
            if (caretOn) {
                val caretX = (x + preeditPaint.measureText(preedit) + 2.5f * density).coerceAtMost(width * 0.8f)
                val half = 10f * density
                canvas.drawRoundRect(
                    caretX, rowCenterY - half, caretX + 2f * density, rowCenterY + half,
                    1f * density, 1f * density, caretPaint
                )
            }
        }

        if (candidates.isEmpty()) return

        // ---- 下一行：候选 ----
        val slots = currentSlots()
        for (slot in slots) {
            val pressed = slot.kind == pressedKind && slot.index == pressedIndex
            when (slot.kind) {
                KIND_SELECT -> {
                    if (!expanded && slot.index == 0) {
                        drawAccentPill(canvas, slot.rect, candidates[slot.index], firstTextPaint, firstTextSize, pressed)
                    } else if (expanded) {
                        if (slot.index == 0) {
                            drawAccentPill(canvas, slot.rect, candidates[slot.index], firstTextPaint, gridTextSize + 1f * density, pressed)
                        } else {
                            drawGlassCell(canvas, slot.rect, candidates[slot.index], pressed)
                        }
                    } else {
                        // 折叠态的普通候选：纯文字，按下时给一层淡淡的玻璃底
                        if (pressed) canvas.drawRoundRect(slot.rect, 10f * density, 10f * density, pressOverlayPaint)
                        candTextPaint.color = 0xFFEDF0F4.toInt()
                        drawFittedText(canvas, candidates[slot.index], slot.rect, candTextPaint, candTextSize)
                    }
                }
                KIND_EXPAND -> {
                    chevronPaint.color = if (pressed) 0xFFFFFFFF.toInt() else 0xFFA9B6CC.toInt()
                    drawChevron(canvas, slot.rect.centerX(), slot.rect.centerY(), chevronPaint, down = true)
                    chevronPaint.color = 0xFFA9B6CC.toInt()
                }
                KIND_COLLAPSE -> {
                    if (pressed) canvas.drawRoundRect(slot.rect, 10f * density, 10f * density, pressOverlayPaint)
                    accentTextPaint.textSize = gridTextSize
                    val baseline = slot.rect.centerY() - (accentTextPaint.descent() + accentTextPaint.ascent()) / 2f
                    canvas.drawText("收起", slot.rect.centerX(), baseline, accentTextPaint)
                }
            }
        }
    }

    /** 首选候选 / 展开网格里的首选：蓝色液态玻璃胶囊 */
    private fun drawAccentPill(canvas: Canvas, rect: RectF, text: String, paint: Paint, maxSize: Float, pressed: Boolean) {
        val radius = 13f * density
        pillFillPaint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.bottom,
            0xFF4C8DFF.toInt(), 0xFF2A63E0.toInt(), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, pillFillPaint)
        // 顶部反光
        pillSheenPaint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.top + rect.height() * 0.6f,
            0x47FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, pillSheenPaint)
        if (pressed) canvas.drawRoundRect(rect, radius, radius, pressOverlayPaint)
        // 描边
        canvas.drawRoundRect(rect, radius, radius, pillStrokePaint)
        // 文字
        paint.color = Color.WHITE
        drawFittedText(canvas, text, rect, paint, maxSize)
    }

    /** 展开网格里的普通候选：淡白玻璃格 */
    private fun drawGlassCell(canvas: Canvas, rect: RectF, text: String, pressed: Boolean) {
        val radius = 11f * density
        gridFillPaint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.bottom,
            0x1FFFFFFF, 0x0AFFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, gridFillPaint)
        if (pressed) canvas.drawRoundRect(rect, radius, radius, pressOverlayPaint)
        canvas.drawRoundRect(rect, radius, radius, gridStrokePaint)
        candTextPaint.color = 0xFFEDF0F4.toInt()
        drawFittedText(canvas, text, rect, candTextPaint, gridTextSize)
    }

    /** 在 rect 内居中绘制文字；放不下时按比例缩小字号（最小 9dp） */
    private fun drawFittedText(canvas: Canvas, text: String, rect: RectF, paint: Paint, maxSize: Float) {
        paint.textSize = maxSize
        val maxW = rect.width() - 10f * density
        val rawW = paint.measureText(text)
        if (rawW > maxW && rawW > 0f) {
            paint.textSize = (maxSize * maxW / rawW).coerceAtLeast(9f * density)
        }
        val baseline = rect.centerY() - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(text, rect.centerX(), baseline, paint)
    }

    /** 画一个「∨」或「∧」箭头 */
    private fun drawChevron(canvas: Canvas, cx: Float, cy: Float, paint: Paint, down: Boolean) {
        val half = 5.5f * density
        val h = 3.4f * density * (if (down) 1f else -1f)
        val path = Path().apply {
            moveTo(cx - half, cy - h)
            lineTo(cx, cy + h)
            lineTo(cx + half, cy - h)
        }
        canvas.drawPath(path, paint)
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

        /** 折叠态一行最多显示的候选数（首选 + 4 个） */
        private const val COLLAPSED_MAX = 5

        /** 展开网格的列数 */
        private const val GRID_COLS = 5

        private const val CARET_BLINK_MS = 530L

        private const val KIND_NONE = 0
        private const val KIND_SELECT = 1
        private const val KIND_EXPAND = 2
        private const val KIND_COLLAPSE = 3
    }
}