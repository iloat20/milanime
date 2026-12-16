package com.example.miniime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * 候选栏：单 Canvas 自绘，左侧显示正在输入的拼音，右侧横向排布候选词。
 * 只显示前 MAX_VISIBLE 个候选（索引与引擎的 select(index) 一一对应：0..显示数量-1）。
 * 点击某个候选通过 OnSelectListener 回调给 ImeService 做上屏。
 *
 * 没有拼音也没有候选时自动隐藏（View.GONE），键盘整体上移。
 */
class CandidateBar(context: Context) : View(context) {

    /** 候选点击回调：index 为候选项在引擎候选列表中的下标 */
    fun interface OnSelectListener {
        fun onSelect(index: Int)
    }

    var onSelectListener: OnSelectListener? = null

    // 当前显示的拼音与候选（候选最多 MAX_VISIBLE 个）
    private var preedit: String = ""
    private var candidates: List<String> = emptyList()
    // 当前按下的候选下标，-1 表示没有
    private var pressedIndex: Int = -1

    private val density = resources.displayMetrics.density
    private val paddingH = 12f * density
    private val preeditGap = 8f * density
    private val slotGap = 4f * density

    private val bgPaint = Paint().apply { color = Color.parseColor("#FF1C1C1C") }
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF3E3E3E") }
    private val preeditPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF8F8F8F")
        textAlign = Paint.Align.LEFT
    }
    private val candidatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF2F2F2")
        textAlign = Paint.Align.CENTER
    }
    private val dividerPaint = Paint().apply { color = Color.parseColor("#FF3A3A3A") }

    private val preeditTextSize = 16f * density
    private val candidateTextSize = 21f * density

    init {
        isClickable = true
        setBackgroundColor(Color.TRANSPARENT)
        visibility = GONE
        // 明确关闭系统按键音与触感反馈：本输入法不发声、不震动
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
    }

    /**
     * 更新候选栏内容。preedit 为空且 candidates 为空时隐藏；内容没变时跳过重绘。
     */
    fun setState(preedit: String, candidates: List<String>) {
        val shown = candidates.take(MAX_VISIBLE)
        if (shown == this.candidates && preedit == this.preedit) return
        this.preedit = preedit
        this.candidates = shown
        this.pressedIndex = -1
        visibility = if (shown.isEmpty() && preedit.isEmpty()) GONE else VISIBLE
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = (44f * density).toInt()
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec)
        )
    }

    /** 左侧拼音区宽度：拼音实测宽度 + 间距，最多占整栏 35% */
    private fun preeditWidth(): Float {
        if (preedit.isEmpty()) return 0f
        preeditPaint.textSize = preeditTextSize
        val textW = preeditPaint.measureText(preedit)
        val maxW = width * 0.35f
        return minOf(textW + preeditGap * 2, maxW)
    }

    /** 第 index 个候选的矩形区域（与 onDraw 使用同一套几何计算） */
    private fun slotRect(index: Int, out: RectF) {
        val n = candidates.size
        if (n == 0) {
            out.setEmpty()
            return
        }
        val left = preeditWidth()
        val slotW = (width - left) / n
        val m = slotGap
        out.set(
            left + index * slotW + m,
            4f * density,
            left + (index + 1) * slotW - m,
            height - 4f * density
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        // 左侧：正在输入的拼音
        val left = preeditWidth()
        if (preedit.isNotEmpty()) {
            preeditPaint.textSize = preeditTextSize
            val baseline = height / 2f - (preeditPaint.descent() + preeditPaint.ascent()) / 2f
            canvas.save()
            // 拼音过长时裁在拼音区内，避免压到候选
            canvas.clipRect(0f, 0f, left - preeditGap * 0.5f, height.toFloat())
            canvas.drawText(preedit, paddingH, baseline, preeditPaint)
            canvas.restore()
            if (candidates.isNotEmpty()) {
                canvas.drawRect(left, 8f * density, left + 1f * density, height - 8f * density, dividerPaint)
            }
        }

        if (candidates.isEmpty()) return

        // 右侧：候选词，按槽位均分
        val radius = 6f * density
        val rect = RectF()
        for (i in candidates.indices) {
            slotRect(i, rect)
            if (i == pressedIndex) {
                canvas.drawRoundRect(rect, radius, radius, pressedPaint)
            }
            val text = candidates[i]
            // 字号自适应：先按基准字号量，放不下就按比例缩小
            candidatePaint.textSize = candidateTextSize
            val maxTextW = rect.width() - 4f * density
            val rawW = candidatePaint.measureText(text)
            if (rawW > maxTextW && rawW > 0f) {
                candidatePaint.textSize = (candidateTextSize * maxTextW / rawW).coerceAtLeast(9f * density)
            }
            val baseline = rect.centerY() - (candidatePaint.descent() + candidatePaint.ascent()) / 2f
            canvas.drawText(text, rect.centerX(), baseline, candidatePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedIndex = hitIndex(event.x, event.y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val current = hitIndex(event.x, event.y)
                if (current != pressedIndex) {
                    pressedIndex = current
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val index = pressedIndex
                pressedIndex = -1
                invalidate()
                // 抬手时仍在按下时的那个候选上，才触发选择
                if (index >= 0 && index == hitIndex(event.x, event.y)) {
                    onSelectListener?.onSelect(index)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressedIndex = -1
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** 坐标命中的候选下标，未命中返回 -1 */
    private fun hitIndex(x: Float, y: Float): Int {
        val rect = RectF()
        for (i in candidates.indices) {
            slotRect(i, rect)
            if (rect.contains(x, y)) return i
        }
        return -1
    }

    companion object {
        /** 候选栏最多显示并可选中的候选数（与引擎返回顺序一致，从 0 开始） */
        const val MAX_VISIBLE = 5
    }
}