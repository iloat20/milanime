package com.example.miniime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View

/**
 * 液态玻璃风格的极简全拼键盘：单 Canvas 自绘，不依赖布局 XML 与第三方库。
 *
 * 布局参考主流手机输入法的 26 键全键盘（对应参考图）：
 *  - 第 1 行：Q W E R T Y U I O P（左上角小字为数字 1~0，仅装饰）
 *  - 第 2 行：A S D F G H J K L（左上角小字为常用符号，仅装饰）
 *  - 第 3 行：Shift + Z X C V B N M + 退格
 *  - 第 4 行：123 + 逗号 + 空格（中央波形图标）+ 拼/英 + 动作键（发送/搜索/完成…）
 * 另有第二页符号键盘：数字 + 常用符号 + 中文标点。
 *
 * 视觉：深色「液态玻璃」——半透明渐变键帽 + 顶部高光 + 细白描边 + 底部投影；
 * 按下时高亮并泛蓝描边，Shift/中英切换有状态高亮。
 *
 * 回调约定（OnKeyListener.onKey）：
 *  - 小写字母 "a".."z"，Shift 生效时为大写 "A".."Z"
 *  - " "（空格）、"backspace"（退格）、"lang"（切换中英）、"action"（动作键）
 *  - 单个标点/符号/数字字符，如 "," "，" "。" "！" "1" 等
 * Shift 与 123/ABC 翻页在视图内部消化，不回调给 ImeService。
 */
class KeyboardView(context: Context) : View(context) {

    /** 按键回调：key 的取值见类注释 */
    fun interface OnKeyListener {
        fun onKey(key: String)
    }

    var onKeyListener: OnKeyListener? = null

    /** 长按空格的回调（打开关于页）；为 null 时长按不产生任何效果 */
    var onLongPressListener: (() -> Unit)? = null

    private enum class KeyStyle { LETTER, FUNCTION, SPACE, ACTION }

    /** 键上的特殊图标（用 Canvas 画的矢量图形，避免依赖 emoji 字体） */
    private enum class Icon { NONE, SHIFT, BACKSPACE, WAVE }

    /** 一个按键：label 显示文字，value 回调值，weight 占位宽度权重，sub 左上角小字 */
    private class Key(
        var label: String,
        val value: String,
        val weight: Float = 1f,
        val sub: String? = null,
        val style: KeyStyle = KeyStyle.LETTER,
        val icon: Icon = Icon.NONE,
    ) {
        val rect = RectF()
    }

    // ---------- 布局数据 ----------

    // 第 2 行字母左上角的符号小字（仅装饰，不响应点击）
    private val symbolSubs = listOf("-", "/", ":", ";", "(", ")", "~", "\"", "'")
    // 第 3 行字母左上角的符号小字（仅装饰）
    private val letterSubs = listOf("@", ".", "#", "`", "?", "!", "…")

    private val langKeys = ArrayList<Key>()
    private val actionKeys = ArrayList<Key>()

    /** 字母键盘（默认页） */
    private val letterRows: List<List<Key>> = listOf(
        "qwertyuiop".mapIndexed { i, c ->
            Key(c.uppercaseChar().toString(), c.toString(), 1f, ((i + 1) % 10).toString())
        },
        "asdfghjkl".mapIndexed { i, c ->
            Key(c.uppercaseChar().toString(), c.toString(), 1f, symbolSubs[i])
        },
        listOf(Key("", KEY_SHIFT, 1.5f, style = KeyStyle.FUNCTION, icon = Icon.SHIFT)) +
            "zxcvbnm".mapIndexed { i, c ->
                Key(c.uppercaseChar().toString(), c.toString(), 1f, letterSubs[i])
            } +
            listOf(Key("", KEY_BACKSPACE, 1.5f, style = KeyStyle.FUNCTION, icon = Icon.BACKSPACE)),
        buildBottomRow(firstLabel = "123", firstValue = KEY_SYM),
    )

    /** 符号键盘（点 123 进入） */
    private val symbolRows: List<List<Key>> = listOf(
        "1234567890".map { Key(it.toString(), it.toString(), 1f, style = KeyStyle.FUNCTION) },
        listOf("-", "/", ":", ";", "(", ")", "¥", "&", "@", "\"").map {
            Key(it, it, 1f, style = KeyStyle.FUNCTION)
        },
        listOf(Key("ABC", KEY_LETTERS, 1.5f, style = KeyStyle.FUNCTION)) +
            listOf("，", "。", "？", "！", "、", "：", "；").map {
                Key(it, it, 1f, style = KeyStyle.FUNCTION)
            } +
            listOf(Key("", KEY_BACKSPACE, 1.5f, style = KeyStyle.FUNCTION, icon = Icon.BACKSPACE)),
        buildBottomRow(firstLabel = "ABC", firstValue = KEY_LETTERS),
    )

    /** 底部功能行：123/ABC + 逗号 + 空格 + 拼/英 + 动作键（两页共用同一套键位比例） */
    private fun buildBottomRow(firstLabel: String, firstValue: String): List<Key> {
        val lang = Key("拼/英", KEY_LANG, 1.3f, style = KeyStyle.FUNCTION)
        val action = Key("完成", KEY_ACTION, 1.95f, style = KeyStyle.ACTION)
        langKeys += lang
        actionKeys += action
        return listOf(
            Key(firstLabel, firstValue, 1.45f, style = KeyStyle.FUNCTION),
            Key("，", ",", 1.0f, style = KeyStyle.FUNCTION),
            Key("", KEY_SPACE, 4.3f, style = KeyStyle.SPACE, icon = Icon.WAVE),
            lang,
            action,
        )
    }

    /** 当前显示的是否为符号页 */
    private var symbolPage = false

    /** 当前页的行集合 */
    private val rows: List<List<Key>>
        get() = if (symbolPage) symbolRows else letterRows

    // ---------- 输入状态（只影响显示） ----------

    /** Shift 是否生效（一次性：按下一个字母后自动复位） */
    private var shifted = false

    /** 是否中文模式（仅用于底部「拼/英」键的高亮显示） */
    private var chineseMode = true

    // ---------- 尺寸与画笔 ----------

    private val density = resources.displayMetrics.density
    private val sidePad = 5f * density
    private val topPad = 8f * density
    private val bottomPad = 10f * density
    private val gap = 6f * density
    private val keyRadius = 9f * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keyFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keySheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keyStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2EFFFFFF }
    private val accentOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x3D4C8DFF }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF5F6F8.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val boldTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x8CFFFFFF.toInt()
        textAlign = Paint.Align.LEFT
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE9ECF3.toInt()
        style = Paint.Style.FILL
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE9ECF3.toInt()
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val shiftAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8FB4FF.toInt()
        style = Paint.Style.FILL
    }

    // 当前被按下的键，用于绘制高亮和抬手时判定
    private var pressedKey: Key? = null

    // ---------- 长按（空格 → 关于页）与连删（退格） ----------

    /** 长按判定阈值（毫秒）：只对空格键生效，用于打开关于页 */
    private val longPressDelay = 450L

    /** 退格连删：按住多久后开始连删、连删间隔 */
    private val repeatStartDelay = 420L
    private val repeatInterval = 55L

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

    /** 退格连删任务：第一次触发后按固定间隔重复发送 backspace */
    private val backspaceRepeatRunnable = object : Runnable {
        override fun run() {
            if (pressedKey?.value != KEY_BACKSPACE) return
            onKeyListener?.onKey(KEY_BACKSPACE)
            postDelayed(this, repeatInterval)
        }
    }

    init {
        isClickable = true
        setBackgroundColor(Color.TRANSPARENT)
        // 明确关闭系统按键音与触感反馈：本输入法不发声、不震动
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
    }

    // ---------- 对外状态 API ----------

    /** 同步中/英模式，仅影响「拼/英」键的高亮 */
    fun setChineseMode(chinese: Boolean) {
        if (chineseMode == chinese) return
        chineseMode = chinese
        invalidate()
    }

    /** 同步右下角动作键的文字（发送 / 搜索 / 前往 / 完成…） */
    fun setActionLabel(label: String) {
        var changed = false
        for (k in actionKeys) {
            if (k.label != label) {
                k.label = label
                changed = true
            }
        }
        if (changed) invalidate()
    }

    // ---------- 测量与布局 ----------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 默认高度：4 行键 × 46dp + 3 个行间距 + 上下内边距
        val keyH = 46f * density
        val desiredHeight = (keyH * 4 + gap * 3 + topPad + bottomPad).toInt()
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutKeys(w.toFloat(), h.toFloat())
    }

    /** 按当前视图尺寸重新计算当前页每个键的矩形 */
    private fun layoutKeys(w: Float, h: Float) {
        if (w <= 0f || h <= 0f) return
        val pageRows = rows
        val usableW = w - sidePad * 2
        val usableH = h - topPad - bottomPad
        val keyH = (usableH - gap * (pageRows.size - 1)) / pageRows.size

        // 以 10 个单位为基准计算单个单位的宽度
        val unitW = (usableW - gap * 9) / 10f

        pageRows.forEachIndexed { rowIndex, row ->
            val totalWeight = row.sumOf { it.weight.toDouble() }.toFloat()
            val rowW = totalWeight * unitW + gap * (row.size - 1)
            var x = sidePad + (usableW - rowW) / 2f
            val y = topPad + rowIndex * (keyH + gap)
            row.forEach { key ->
                val kw = key.weight * unitW
                key.rect.set(x, y, x + kw, y + keyH)
                x += kw + gap
            }
        }
    }

    // ---------- 绘制 ----------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // 键盘底板：深色渐变，顶部两个大圆角（液态玻璃面板感）
        val r = 22f * density
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, height.toFloat(),
            0xFF16181D.toInt(), 0xFF0C0D10.toInt(), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(-r, -r, width + r, height + r, r, r, bgPaint)
        // 顶部细高光描边，像玻璃边缘的反光
        keyStrokePaint.shader = LinearGradient(
            0f, 0f, width.toFloat(), 0f,
            0x00FFFFFF, 0x40FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawLine(r, 0.5f * density, width - r, 0.5f * density, keyStrokePaint)
        keyStrokePaint.shader = null

        rows.forEach { row ->
            row.forEach { key -> drawKey(canvas, key, key == pressedKey) }
        }
    }

    /** 画一个键：投影 → 玻璃渐变 → 按压/激活遮罩 → 顶部反光 → 描边 → 内容 */
    private fun drawKey(canvas: Canvas, key: Key, pressed: Boolean) {
        val rect = key.rect
        val radius = keyRadius
        val active = (key.value == KEY_SHIFT && shifted)

        // 1) 底部投影：让键帽浮在底板上
        shadowPaint.color = 0x59000000
        canvas.drawRoundRect(rect.left, rect.top + 1.6f * density, rect.right, rect.bottom + 2f * density, radius, radius, shadowPaint)

        // 2) 玻璃本体：上亮下暗的垂直渐变
        val (top, bottom) = when {
            active -> 0xFF3B63B8.toInt() to 0xFF27417C.toInt()
            key.style == KeyStyle.ACTION -> 0xFF4C8DFF.toInt() to 0xFF2A63E0.toInt()
            key.style == KeyStyle.SPACE -> 0xFF3C414B.toInt() to 0xFF252930.toInt()
            key.style == KeyStyle.FUNCTION -> 0xFF464C58.toInt() to 0xFF2B2F37.toInt()
            else -> 0xFF373C46.toInt() to 0xFF21242B.toInt()
        }
        keyFillPaint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.bottom, top, bottom, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, keyFillPaint)

        // 3) 激活/按压遮罩
        if (active) canvas.drawRoundRect(rect, radius, radius, accentOverlayPaint)
        if (pressed) canvas.drawRoundRect(rect, radius, radius, pressOverlayPaint)

        // 4) 顶部反光：从白色 18% 渐变到透明，只覆盖键帽上半部
        keySheenPaint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.top + rect.height() * 0.55f,
            0x30FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, keySheenPaint)

        // 5) 细描边：普通键白色 16%，按下或激活时泛蓝
        keyStrokePaint.shader = null
        keyStrokePaint.color = when {
            pressed -> 0x73A9C7FF.toInt()
            active -> 0x99A9C7FF.toInt()
            key.style == KeyStyle.ACTION -> 0x59FFFFFF
            else -> 0x29FFFFFF
        }
        canvas.drawRoundRect(rect, radius, radius, keyStrokePaint)

        // 6) 内容
        val cx = rect.centerX()
        val cy = rect.centerY()
        val keyH = rect.height()

        when {
            key.icon == Icon.SHIFT -> drawShiftIcon(canvas, cx, cy, keyH, active)
            key.icon == Icon.BACKSPACE -> {
                textPaint.color = 0xFFE9ECF3.toInt()
                textPaint.textSize = keyH * 0.40f
                drawCentered(canvas, "⌫", cx, cy, textPaint)
            }
            key.icon == Icon.WAVE -> drawWaveIcon(canvas, cx, cy, keyH)
            key.value == KEY_LANG -> drawLangKey(canvas, cx, cy, keyH)
            key.style == KeyStyle.ACTION -> {
                boldTextPaint.textSize = keyH * 0.32f
                drawCentered(canvas, key.label, cx, cy, boldTextPaint)
            }
            else -> {
                // 字母/符号文字：带角标小字时整体略下移，和小字错开
                val sub = key.sub
                textPaint.color = 0xFFF5F6F8.toInt()
                textPaint.textSize = keyH * 0.37f
                drawCentered(canvas, key.label, cx, if (sub != null) cy + keyH * 0.07f else cy, textPaint)
                // 左上角装饰小字（数字/符号）
                if (sub != null) {
                    subTextPaint.textSize = keyH * 0.21f
                    canvas.drawText(sub, rect.left + 7f * density, rect.top + 4f * density + subTextPaint.textSize, subTextPaint)
                }
            }
        }
    }

    /** 文本以 (cx, cy) 为中心垂直水平居中 */
    private fun drawCentered(canvas: Canvas, text: String, cx: Float, cy: Float, paint: Paint) {
        val baseline = cy - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(text, cx, baseline, paint)
    }

    /** Shift 图标：向上的实心箭头 */
    private fun drawShiftIcon(canvas: Canvas, cx: Float, cy: Float, keyH: Float, active: Boolean) {
        val h = keyH * 0.17f
        val path = Path().apply {
            moveTo(cx, cy - h)                              // 顶点
            lineTo(cx - h, cy + h * 0.08f)                  // 左下
            lineTo(cx - h * 0.42f, cy + h * 0.08f)          // 左肩
            lineTo(cx - h * 0.42f, cy + h)                  // 左下角
            lineTo(cx + h * 0.42f, cy + h)                  // 右下角
            lineTo(cx + h * 0.42f, cy + h * 0.08f)          // 右肩
            lineTo(cx + h, cy + h * 0.08f)                  // 右下
            close()
        }
        val paint = if (active) shiftAccentPaint else iconPaint
        canvas.drawPath(path, paint)
    }

    /** 空格中央的波形图标（参考图里的语音波形样式，仅装饰；空格键本身仍是空格） */
    private fun drawWaveIcon(canvas: Canvas, cx: Float, cy: Float, keyH: Float) {
        val heights = floatArrayOf(0.10f, 0.20f, 0.13f, 0.30f, 0.42f, 0.30f, 0.13f, 0.20f, 0.10f, 0.15f)
        val step = 5.4f * density
        val halfW = step * (heights.size - 1) / 2f
        wavePaint.strokeWidth = 2.6f * density
        heights.forEachIndexed { i, ratio ->
            val x = cx - halfW + i * step
            val hh = keyH * ratio * 0.5f
            canvas.drawLine(x, cy - hh, x, cy + hh, wavePaint)
        }
    }

    /** 拼/英切换键：大字显示当前语言，小字显示另一种 */
    private fun drawLangKey(canvas: Canvas, cx: Float, cy: Float, keyH: Float) {
        val activeChar = if (chineseMode) "拼" else "英"
        val otherChar = if (chineseMode) "英" else "拼"
        boldTextPaint.textSize = keyH * 0.32f
        boldTextPaint.color = 0xFF9DBBFF.toInt()
        drawCentered(canvas, activeChar, cx, cy - keyH * 0.16f, boldTextPaint)
        textPaint.textSize = keyH * 0.22f
        textPaint.color = 0xFFAAB1BD.toInt()
        drawCentered(canvas, otherChar, cx, cy + keyH * 0.26f, textPaint)
        boldTextPaint.color = Color.WHITE
    }

    // ---------- 触摸处理 ----------

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(longPressRunnable)
                removeCallbacks(backspaceRepeatRunnable)
                pressedKey = findKey(event.x, event.y)
                longPressConsumed = false
                val key = pressedKey
                // 空格：挂长按计时打开关于页；退格：挂连删计时
                if (key?.value == KEY_SPACE && onLongPressListener != null) {
                    postDelayed(longPressRunnable, longPressDelay)
                } else if (key?.value == KEY_BACKSPACE) {
                    postDelayed(backspaceRepeatRunnable, repeatStartDelay)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val current = findKey(event.x, event.y)
                if (current !== pressedKey) {
                    // 手指滑出原键：取消长按/连删计时，避免“滑走后还在删”
                    removeCallbacks(longPressRunnable)
                    removeCallbacks(backspaceRepeatRunnable)
                    pressedKey = current
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                removeCallbacks(backspaceRepeatRunnable)
                val key = pressedKey
                val wasLongPress = longPressConsumed
                pressedKey = null
                longPressConsumed = false
                invalidate()
                if (wasLongPress) return true
                // 手指抬起时仍落在按下时那个键内，才触发（滑出再滑回也算）
                if (key != null && key.rect.contains(event.x, event.y)) {
                    dispatchKey(key)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                removeCallbacks(backspaceRepeatRunnable)
                pressedKey = null
                longPressConsumed = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** 按键抬起后的分发：Shift / 翻页在内部消化，其余交给 ImeService */
    private fun dispatchKey(key: Key) {
        when (key.value) {
            KEY_SHIFT -> {
                shifted = !shifted
                invalidate()
            }
            KEY_SYM -> {
                symbolPage = true
                shifted = false
                layoutKeys(width.toFloat(), height.toFloat())
                invalidate()
            }
            KEY_LETTERS -> {
                symbolPage = false
                shifted = false
                layoutKeys(width.toFloat(), height.toFloat())
                invalidate()
            }
            else -> {
                var value = key.value
                // Shift 只对字母键生效，且是一次性的
                if (!symbolPage && shifted && value.length == 1 && value[0] in 'a'..'z') {
                    value = value.uppercase()
                    shifted = false
                    invalidate()
                }
                onKeyListener?.onKey(value)
            }
        }
    }

    /** 根据坐标找当前页命中的键，没命中返回 null */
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
        const val KEY_LANG = "lang"
        const val KEY_ACTION = "action"
        const val KEY_SHIFT = "shift"

        /** 内部翻页指令：切到符号页 / 切回字母页（不会传给 ImeService） */
        private const val KEY_SYM = "sym"
        private const val KEY_LETTERS = "letters"
    }
}