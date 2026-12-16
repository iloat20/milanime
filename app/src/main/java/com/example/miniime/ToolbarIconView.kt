package com.example.miniime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * 工具栏圆形图标按钮：线稿矢量绘制（与键盘里的 Shift / 退格 / 剪贴板图标同一套画风），
 * 不再用系统 emoji 当图标（彩色 emoji 和深色键盘不搭）。按下时圆底提亮。
 */
class ToolbarIconView(
    context: Context,
    private val icon: Int,
    desc: String,
    private val onClick: () -> Unit,
) : View(context) {

    companion object {
        const val ICON_SMILE = 0
        const val ICON_CLIPBOARD = 1
        const val ICON_GEAR = 2
    }

    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A2A2A.toInt() }
    private val bgPressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3E3E3E.toInt() }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.55f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFFDEDEDE.toInt()
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFDEDEDE.toInt() }
    private val tmpRect = RectF()
    private val tmpPath = Path()
    private var pressed = false

    init {
        contentDescription = desc
        isClickable = true
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
        setOnClickListener { onClick() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = (28f * density + 0.5f).toInt()
        setMeasuredDimension(resolveSize(s, widthMeasureSpec), resolveSize(s, heightMeasureSpec))
    }

    override fun setPressed(pressed: Boolean) {
        if (this.pressed != pressed) {
            this.pressed = pressed
            invalidate()
        }
        super.setPressed(pressed)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f
        canvas.drawCircle(cx, cy, r, if (pressed || isPressed) bgPressPaint else bgPaint)
        when (icon) {
            ICON_SMILE -> drawSmile(canvas, cx, cy)
            ICON_CLIPBOARD -> drawClipboard(canvas, cx, cy)
            ICON_GEAR -> drawGear(canvas, cx, cy)
        }
    }

    private fun drawSmile(canvas: Canvas, cx: Float, cy: Float) {
        val r = 7.6f * density
        canvas.drawCircle(cx, cy, r, strokePaint)
        val e = 1.25f * density
        canvas.drawCircle(cx - 2.9f * density, cy - 1.8f * density, e, fillPaint)
        canvas.drawCircle(cx + 2.9f * density, cy - 1.8f * density, e, fillPaint)
        tmpRect.set(cx - 4.4f * density, cy - 1.2f * density, cx + 4.4f * density, cy + 5.2f * density)
        canvas.drawArc(tmpRect, 28f, 124f, false, strokePaint)
    }

    private fun drawClipboard(canvas: Canvas, cx: Float, cy: Float) {
        val w = 8.6f * density
        val h = 10.6f * density
        val r = 2f * density
        canvas.drawRoundRect(cx - w / 2f, cy - h / 2f + 1.3f * density, cx + w / 2f, cy + h / 2f, r, r, strokePaint)
        val cw = 4.4f * density
        val ch = 2.8f * density
        canvas.drawRoundRect(cx - cw / 2f, cy - h / 2f, cx + cw / 2f, cy - h / 2f + ch, 1f * density, 1f * density, strokePaint)
        // 里面两条短横线
        val lw = 4.2f * density
        canvas.drawLine(cx - lw / 2f, cy + 0.4f * density, cx + lw / 2f, cy + 0.4f * density, strokePaint)
        canvas.drawLine(cx - lw / 2f, cy + 3.0f * density, cx + lw / 2f, cy + 3.0f * density, strokePaint)
    }

    private fun drawGear(canvas: Canvas, cx: Float, cy: Float) {
        // 8 个齿：绕中心旋转画短圆角条
        val save = canvas.save()
        canvas.translate(cx, cy)
        val tw = 2.5f * density
        val th = 3.2f * density
        val tr = 1.1f * density
        val dist = 6.9f * density
        for (i in 0 until 8) {
            canvas.save()
            canvas.rotate(i * 45f)
            tmpRect.set(-tw / 2f, -dist - th / 2f, tw / 2f, -dist + th / 2f)
            canvas.drawRoundRect(tmpRect, tr, tr, strokePaint)
            canvas.restore()
        }
        canvas.restoreToCount(save)
        canvas.drawCircle(cx, cy, 5.3f * density, strokePaint)
        canvas.drawCircle(cx, cy, 1.9f * density, strokePaint)
    }
}