package com.example.miniime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * 最小键盘视图：只用一块 Canvas 自绘，26 个字母键 + 空格 + 退格。
 * 不依赖任何布局 XML 或第三方库，按键事件通过 OnKeyListener 回调给 ImeService。
 */
class KeyboardView(context: Context) : View(context) {

    /** 按键回调：key 为小写字母 "a".."z"、" "（空格）或 "backspace"（退格） */
    fun interface OnKeyListener {
        fun onKey(key: String)
    }

    var onKeyListener: OnKeyListener? = null

    /** 长按空格的回调（用于打开设置页）；为 null 时长按不产生任何效果 */
    var onLongPressListener: (() -> Unit)? = null

    /** 一个按键：label 为显示文字，value 为回调值，weight 为占位宽度权重，rect 为当前布局矩形 */
    private class Key(val label: String, val value: String, val weight: Float = 1f) {
        val rect = RectF()
    }

    // 四行键位：字母区固定 10 个单位宽，短行水平居中，空格占满整行
    private val rows: List<List<Key>> = listOf(
        "qwertyuiop".map { Key(it.toString(), it.toString()) },
        "asdfghjkl".map { Key(it.toString(), it.toString()) },
        "zxcvbnm".map { Key(it.toString(), it.toString()) } + Key("⌫", KEY_BACKSPACE, 1.5f),
        listOf(Key("空格", KEY_SPACE, 10f))
    )

    private val density = resources.displayMetrics.density
    private val padding = 4f * density
    private val gap = 4f * density

    private val bgPaint = Paint().apply { color = Color.parseColor("#FF2B2B2B") }
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF4A4A4A") }
    private val pressedKeyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF7A7A7A") }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }

    // 当前被按下的键，用于绘制高亮和抬手时判定
    private var pressedKey: Key? = null

    /** 长按判定阈值（毫秒）：只对空格键生效，用于打开设置页 */
    private val longPressDelay = 450L

    /** 本次按压是否已经触发过长按；触发后抬手不再上报按键 */
    private var longPressConsumed = false

    /** 长按计时任务：到时仍按在空格上就触发 onLongPressListener */
    private val longPressRunnable = Runnable {
        if (pressedKey?.value == KEY_SPACE) {
            longPressConsumed = true
            pressedKey = null
            invalidate()
            onLongPressListener?.invoke()
        }
    }

    init {
        // 让 View 可以接收触摸事件并自行重绘
        isClickable = true
        setBackgroundColor(Color.TRANSPARENT)
        // 明确关闭系统按键音与触感反馈：本输入法不发声、不震动
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 默认高度：4 行键 × 52dp，加上内边距和行间距
        val desiredHeight = (4 * 52f * density + padding * 2 + gap * 3).toInt()
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutKeys(w.toFloat(), h.toFloat())
    }

    /** 按当前视图尺寸计算每个键的矩形 */
    private fun layoutKeys(w: Float, h: Float) {
        val usableW = w - padding * 2
        val usableH = h - padding * 2
        val rowCount = rows.size
        val keyH = (usableH - gap * (rowCount - 1)) / rowCount

        // 以 10 个单位为基准计算单个单位的宽度
        val unitW = (usableW - gap * 9) / 10f

        rows.forEachIndexed { rowIndex, row ->
            val totalWeight = row.sumOf { it.weight.toDouble() }.toFloat()
            val rowW = totalWeight * unitW + gap * (row.size - 1)
            var x = padding + (usableW - rowW) / 2f
            val y = padding + rowIndex * (keyH + gap)
            row.forEach { key ->
                val kw = key.weight * unitW
                key.rect.set(x, y, x + kw, y + keyH)
                x += kw + gap
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val radius = 6f * density
        val keyH = rows.firstOrNull()?.firstOrNull()?.rect?.height() ?: 0f
        textPaint.textSize = keyH * 0.38f
        // 文本垂直居中：以基线为基准偏移半个字高
        val textOffset = (textPaint.descent() + textPaint.ascent()) / 2f

        rows.forEach { row ->
            row.forEach { key ->
                val paint = if (key == pressedKey) pressedKeyPaint else keyPaint
                canvas.drawRoundRect(key.rect, radius, radius, paint)
                val cx = key.rect.centerX()
                val cy = key.rect.centerY() - textOffset
                canvas.drawText(key.label, cx, cy, textPaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedKey = findKey(event.x, event.y)
                longPressConsumed = false
                removeCallbacks(longPressRunnable)
                // 只有空格键支持长按（打开设置页），字母键不挂计时器
                if (pressedKey?.value == KEY_SPACE && onLongPressListener != null) {
                    postDelayed(longPressRunnable, longPressDelay)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val current = findKey(event.x, event.y)
                if (current !== pressedKey) {
                    // 手指滑出原键：取消长按计时，避免“滑走后仍然弹出设置”
                    removeCallbacks(longPressRunnable)
                    pressedKey = current
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                val key = pressedKey
                val wasLongPress = longPressConsumed
                pressedKey = null
                longPressConsumed = false
                invalidate()
                // 长按已经处理过的按压，抬手不再当作普通按键
                if (wasLongPress) return true
                // 手指抬起时仍落在按下时那个键内，才触发回调（滑出再滑回也算）
                if (key != null && key.rect.contains(event.x, event.y)) {
                    onKeyListener?.onKey(key.value)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                pressedKey = null
                longPressConsumed = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** 根据坐标找命中的键，没命中返回 null */
    private fun findKey(x: Float, y: Float): Key? {
        rows.forEach { row ->
            row.forEach { key ->
                if (key.rect.contains(x, y)) return key
            }
        }
        return null
    }

    companion object {
        const val KEY_SPACE = " "
        const val KEY_BACKSPACE = "backspace"
    }
}