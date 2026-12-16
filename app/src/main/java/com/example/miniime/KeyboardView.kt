package com.example.miniime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

/**
 * 微信输入法「深色 26 键」一比一复刻键盘：单 Canvas 自绘，不依赖 XML 与第三方库。
 *
 * 版式（照着参考图量出来的比例，全部以屏幕宽度的 1/10 为一个单位）：
 *  - 第 1 行：Q W E R T Y U I O P（键顶居中灰色小字 1~0）
 *  - 第 2 行：A S D F G H J K L（键顶居中灰色符号 - / : ; ( ) ~ " '）
 *  - 第 3 行：Shift + Z X C V B N M + 退格（两侧功能键 1.41 单位宽，左右留 12dp 间距）
 *  - 第 4 行：123(2.02) + ，(1.21) + 空格(4.43) + 拼/英(1.21) + 动作键(2.02)
 * 另有第二页符号键盘：数字 + 常用符号 + 中文标点。
 *
 * 视觉（全部取自参考图像素）：底板 #050505、键帽 #2A2A2A、圆角 7.5dp、无渐变无描边无投影；
 * 字母 #E9E9E9、角标 #7F7F7F；键高 = 键宽的 1.41 倍，键间距 6dp，行间距 11dp。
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

    /** 键上的特殊图标（Canvas 矢量绘制，不依赖 emoji 字体） */
    private enum class Icon { NONE, SHIFT, BACKSPACE, WAVE }

    /**
     * 一个按键。
     * @param weight 宽度权重，1 = 一个标准字母键
     * @param sub 键顶居中的灰色小字（数字/符号），仅装饰
     * @param gapBefore 与左侧相邻键的间距（dp），第一键忽略
     */
    private class Key(
        var label: String,
        val value: String,
        val weight: Float = 1f,
        val sub: String? = null,
        val style: KeyStyle = KeyStyle.LETTER,
        val icon: Icon = Icon.NONE,
        val gapBefore: Float = 6f,
    ) {
        val rect = RectF()
    }

    // ---------- 布局数据 ----------

    /** 第 2 行字母键顶的符号小字（仅装饰，不响应点击） */
    private val symbolSubs = listOf("-", "/", ":", ";", "(", ")", "~", "\"", "'")

    /** 第 3 行字母键顶的符号小字（仅装饰） */
    private val letterSubs = listOf("@", ".", "#", "`", "?", "!", "…")

    private val langKeys = ArrayList<Key>()
    private val actionKeys = ArrayList<Key>()

    /** 两侧功能键相对标准键的宽度倍数（参考图 147px / 104px） */
    private val fnWeight = 1.41f

    /** 字母键盘（默认页） */
    private val letterRows: List<List<Key>> = listOf(
        "qwertyuiop".mapIndexed { i, c ->
            Key(c.uppercaseChar().toString(), c.toString(), 1f, ((i + 1) % 10).toString())
        },
        "asdfghjkl".mapIndexed { i, c ->
            Key(c.uppercaseChar().toString(), c.toString(), 1f, symbolSubs[i])
        },
        listOf(Key("", KEY_SHIFT, fnWeight, style = KeyStyle.FUNCTION, icon = Icon.SHIFT, gapBefore = 0f)) +
            "zxcvbnm".mapIndexed { i, c ->
                Key(
                    c.uppercaseChar().toString(), c.toString(), 1f, letterSubs[i],
                    gapBefore = if (i == 0) 12f else 6f,
                )
            } +
            listOf(
                Key(
                    "", KEY_BACKSPACE, fnWeight,
                    style = KeyStyle.FUNCTION, icon = Icon.BACKSPACE, gapBefore = 12f,
                )
            ),
        buildBottomRow(firstLabel = "123", firstValue = KEY_SYM),
    )

    /** 符号键盘（点 123 进入） */
    private val symbolRows: List<List<Key>> = listOf(
        "1234567890".map { Key(it.toString(), it.toString(), 1f, gapBefore = if (it == '1') 0f else 6f) },
        listOf("-", "/", ":", ";", "(", ")", "¥", "&", "@", "\"").mapIndexed { i, s ->
            Key(s, s, 1f, gapBefore = if (i == 0) 0f else 6f)
        },
        listOf(Key("ABC", KEY_LETTERS, fnWeight, style = KeyStyle.FUNCTION, gapBefore = 0f)) +
            listOf("，", "。", "？", "！", "、", "：", "；").mapIndexed { i, s ->
                Key(s, s, 1f, gapBefore = if (i == 0) 12f else 6f)
            } +
            listOf(
                Key(
                    "", KEY_BACKSPACE, fnWeight,
                    style = KeyStyle.FUNCTION, icon = Icon.BACKSPACE, gapBefore = 12f,
                )
            ),
        buildBottomRow(firstLabel = "ABC", firstValue = KEY_LETTERS),
    )

    /** 底部功能行：123/ABC + 逗号 + 空格 + 拼/英 + 动作键（两页共用同一套键位比例） */
    private fun buildBottomRow(firstLabel: String, firstValue: String): List<Key> {
        val lang = Key("拼/英", KEY_LANG, 1.21f, style = KeyStyle.FUNCTION, gapBefore = 6f)
        val action = Key("完成", KEY_ACTION, 2.02f, style = KeyStyle.ACTION, gapBefore = 6f)
        langKeys += lang
        actionKeys += action
        return listOf(
            Key(firstLabel, firstValue, 2.02f, style = KeyStyle.FUNCTION, gapBefore = 0f),
            Key("，", ",", 1.21f, sub = "。", style = KeyStyle.FUNCTION, gapBefore = 6f),
            Key("", KEY_SPACE, 4.43f, style = KeyStyle.SPACE, icon = Icon.WAVE, gapBefore = 6f),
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

    /** 是否中文模式（仅用于底部「拼/英」键的显示） */
    private var chineseMode = true

    // ---------- 尺寸（dp） ----------

    private val density = resources.displayMetrics.density

    /** 屏幕左右留白：9dp（参考图 27px） */
    private val sidePad = 9f

    /** 键间距：6dp（参考图 18px，在 iOS Pixel 上也是行内唯一间距） */
    private val gapDp = 6f

    /** 行间距：11dp（参考图 35px） */
    private val rowGapDp = 11.5f

    /** 键盘顶部留白：5dp */
    private val topPadDp = 5f

    /** 键盘底部留白：8dp（系统导航栏由窗口 inset 让位） */
    private val bottomPadDp = 8f

    /** 键帽圆角：7.5dp（参考图 22px） */
    private val keyRadiusDp = 7.5f

    /** 玻璃模式的键帽圆角：比微信输入法的 7.5dp 更圆，贴近 iOS 26 键盘 */
    private val keyGlassRadiusDp = 12f

    /** 键高 / 键宽（参考图 147px / 104px） */
    private val keyAspect = 1.4118f

    // ---------- 配色（取自参考图像素） ----------

    private val colorBg = 0xFF050505.toInt()
    private val colorKey = 0xFF2A2A2A.toInt()
    private val colorKeyDown = 0xFF3C3C3C.toInt()

    // 液态玻璃（对齐 iOS 的 Liquid Glass 观感）：键帽几乎全透明，只剩一层玻璃体
    // + 顶部镜面高光 + 1dp 亮边；面板本体只有极淡的压暗（由 ImeService 的容器负责）
    private val colorKeyGlass = 0x0DFFFFFF        // 5% 白，几乎全透的玻璃体，只靠亮边和高光成形
    private val colorKeyDownGlass = 0x2EFFFFFF    // 18% 白，按下略亮
    private val colorKeyGlassSolid = 0xE6FFFFFF.toInt()   // Shift 打开时实心白玻璃
    private val colorRimGlass = 0x3DFFFFFF        // 键帽 1dp 亮边
    private val colorGlassShadow = 0x99000000     // 玻璃上的文字投影，保证亮背景下可读
    private val colorSubGlass = 0xDCDCDC.toInt()  // 玻璃上的键顶角标/次要字，比纯色版更亮

    /** true = 整块面板透明（窗口在做背景模糊），键帽用半透明版本 */
    private var glassMode = false
    private val colorText = 0xFFE9E9E9.toInt()
    private val colorSub = 0xFF7F7F7F.toInt()
    private val colorOnKeyDark = 0xFF141414.toInt()

    // ---------- 画笔 ----------

    private val bgPaint = Paint().apply { color = colorBg }
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    // ---- Liquid Glass 光照层（软件位图缓存：每颗键的投影/玻璃体/镜面边缘/斜向光泽/高光斑一次烘焙） ----
    private var glassLayer: Bitmap? = null
    private var glassLayerSig: String = ""
    private val glassShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glassSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassHotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassClip = Path()
    private val glassTmp = RectF()
    private val lgSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lgRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val lgClipPath = Path()
    private val lgOval = RectF()
    private val lgPath = Path()
    private val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var glossShader: Shader? = null
    private var glossShaderHeight = 0f
    private val glassRect = RectF()
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x22FFFFFF }

    private val typefaceRegular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val typefaceMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val letterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorText
        textAlign = Paint.Align.CENTER
        typeface = typefaceMedium
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorSub
        textAlign = Paint.Align.CENTER
        typeface = typefaceRegular
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorText
        textAlign = Paint.Align.CENTER
        typeface = typefaceRegular
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorText
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorText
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

    private val longPressRunnable = Runnable {
        if (pressedKey?.value == KEY_SPACE) {
            longPressConsumed = true
            pressedKey = null
            invalidate()
            onLongPressListener?.invoke()
        }
    }

    private val backspaceRepeatRunnable = object : Runnable {
        override fun run() {
            if (pressedKey?.value != KEY_BACKSPACE) return
            onKeyListener?.onKey(KEY_BACKSPACE)
            postDelayed(this, repeatInterval)
        }
    }

    init {
        isClickable = true
        setBackgroundColor(colorBg)
        // 明确关闭系统按键音与触感反馈：本输入法不发声、不震动
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
    }

    // ---------- 对外状态 API ----------

    /** 同步中/英模式，仅影响「拼/英」键的显示 */
    /** 切换液态玻璃：面板不自己画底（交给做模糊的窗口），键帽换成半透明色 */
    fun setGlassMode(on: Boolean) {
        if (glassMode == on) return
        glassMode = on
        val bg = if (on) 0x00000000 else colorBg
        bgPaint.color = bg
        setBackgroundColor(bg)
        // 玻璃很透，白字在亮背景下会被冲掉，加一层极淡的投影托住
        val blur = if (on) 2.4f else 0f
        letterPaint.setShadowLayer(blur, 0f, 1f * density, colorGlassShadow)
        labelPaint.setShadowLayer(blur, 0f, 1f * density, colorGlassShadow)
        subPaint.setShadowLayer(if (on) 1f else 0f, 0f, 0.6f * density, colorGlassShadow)
        subPaint.color = if (on) colorSubGlass else colorSub
        glossShader = null
        invalidate()
    }

    /** 键帽顶部高光：白色渐变在 55% 键高处淡出，模拟玻璃的镜面反射 */
    private fun glossFor(keyH: Float): Shader {
        val cached = glossShader
        if (cached != null && glossShaderHeight == keyH) return cached
        val shader = LinearGradient(
            0f, 0f, 0f, keyH,
            intArrayOf(0x33FFFFFF.toInt(), 0x0AFFFFFF.toInt(), 0x00FFFFFF),
            floatArrayOf(0f, 0.3f, 0.6f),
            Shader.TileMode.CLAMP
        )
        glossShader = shader
        glossShaderHeight = keyH
        return shader
    }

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

    /** 由宽度反推键宽与键高：键高 = 键宽 × 1.4118，与参考图一致 */
    private fun keyMetrics(w: Float): Pair<Float, Float> {
        val usableW = w - sidePad * 2f * density
        val unitW = (usableW - gapDp * density * 9f) / 10f
        // 参考图里键高 = 键宽 × 1.4118。显示大小被调大的机型上宽度换算出的键高会偏矮，
        // 所以像 HeliBoard 那样给键盘高度设上下限（42dp..56dp），而不是纯按比例走。
        val keyH = (unitW * keyAspect).coerceIn(42f * density, 56f * density)
        return unitW to keyH
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val (_, keyH) = keyMetrics(width.toFloat())
        val desired = (topPadDp * density + keyH * 4f + rowGapDp * density * 3f + bottomPadDp * density).toInt()
        setMeasuredDimension(width, resolveSize(desired, heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutKeys(w.toFloat())
    }

    /** 按当前宽度重算当前页每个键的矩形：行内按权重铺开，整行居中 */
    private fun layoutKeys(w: Float) {
        if (w <= 0f) return
        val (unitW, keyH) = keyMetrics(w)
        val usableW = w - sidePad * 2f * density
        val pageRows = rows
        val topPad = topPadDp * density

        pageRows.forEachIndexed { rowIndex, row ->
            var totalWeight = 0f
            var totalGap = 0f
            row.forEachIndexed { i, key ->
                if (i > 0) totalGap += key.gapBefore * density
                totalWeight += key.weight
            }
            val rowW = totalWeight * unitW + totalGap
            var x = sidePad * density + (usableW - rowW) / 2f
            val y = topPad + rowIndex * (keyH + rowGapDp * density)
            row.forEachIndexed { i, key ->
                if (i > 0) x += key.gapBefore * density
                val kw = key.weight * unitW
                key.rect.set(x, y, x + kw, y + keyH)
                x += kw
            }
        }
    }

    // ---------- 绘制 ----------

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        if (glassMode) {
            // 玻璃键帽的光照层：投影 + 玻璃体 + 镜面边缘 + 斜向光泽 + 高光斑，整层缓存成一张位图
            ensureGlassLayer()?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        }
        rows.forEach { row -> row.forEach { key -> drawKey(canvas, key) } }
    }

    /** 玻璃层签名：尺寸 / 页面 / Shift 变了就重新烘焙 */
    private fun ensureGlassLayer(): Bitmap? {
        if (width <= 0 || height <= 0) return null
        val sig = "${width}x${height}:$symbolPage:$shifted"
        val cached = glassLayer
        if (cached != null && glassLayerSig == sig && !cached.isRecycled) return cached
        val bmp = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            return cached
        }
        val c = Canvas(bmp)
        rows.forEach { row -> row.forEach { key -> if (key.rect.width() > 0f) drawGlassBody(c, key) } }
        if (cached != null && cached !== bmp) cached.recycle()
        glassLayer = bmp
        glassLayerSig = sig
        return bmp
    }

    /**
     * 单颗键的液态玻璃材质（无硬描边，靠多层光影做出「一块厚玻璃」的立体感）：
     * 1) 柔投影把键从面板上托起来；
     * 2) 玻璃体：顶部受光最亮 → 中段通透 → 底边聚光回亮（玻璃厚度的折射感）；
     * 3) 顶部偏中的椭圆高光（sheen）：模拟光从上方穿过玻璃的亮斑；
     * 4) 内缘柔光：2.4dp 白色描边 + 模糊，裁在键内部 → 像玻璃边缘的厚度高光，不是一条生硬的亮边。
     */
    private fun drawGlassBody(canvas: Canvas, key: Key) {
        val r = key.rect
        val radius = keyGlassRadiusDp * density
        val shiftOn = key.value == KEY_SHIFT && shifted
        if (shiftOn) {
            keyPaint.color = colorKeyGlassSolid
            canvas.drawRoundRect(r, radius, radius, keyPaint)
            return
        }

        // 1) 柔投影：键下方一点点，浮起来
        glassShadowPaint.color = 0x3A000000
        glassShadowPaint.maskFilter = BlurMaskFilter(5f * density, BlurMaskFilter.Blur.NORMAL)
        glassTmp.set(r)
        glassTmp.offset(0f, 2f * density)
        canvas.drawRoundRect(glassTmp, radius, radius, glassShadowPaint)

        // 之后全部裁在键的圆角矩形内部
        lgClipPath.reset()
        lgClipPath.addRoundRect(r, radius, radius, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(lgClipPath)

        // 2) 玻璃体：上亮中透、底边回光
        glassBodyPaint.shader = LinearGradient(
            0f, r.top, 0f, r.bottom,
            intArrayOf(0x42FFFFFF, 0x24FFFFFF, 0x1AFFFFFF, 0x18FFFFFF, 0x30FFFFFF),
            floatArrayOf(0f, 0.34f, 0.62f, 0.86f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRect(r, glassBodyPaint)

        // 3) 顶部椭圆高光（sheen）：光穿过玻璃上沿聚出来的一团柔亮
        val w = r.width()
        val h = r.height()
        lgSheenPaint.shader = RadialGradient(
            r.centerX(), r.top + h * 0.14f, w * 0.86f,
            intArrayOf(0x55FFFFFF, 0x1EFFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        // 直接铺满整键（已裁在圆角内）：径向渐变自然衰减到 0，不会出现椭圆边界
        canvas.drawRect(r, lgSheenPaint)

        // 4) 内缘柔光：模糊的内描边，像玻璃边缘的厚度反光（不是硬亮边）
        lgRimPaint.style = Paint.Style.STROKE
        lgRimPaint.strokeWidth = 2.6f * density
        lgRimPaint.color = 0x3CFFFFFF
        lgRimPaint.maskFilter = BlurMaskFilter(1.6f * density, BlurMaskFilter.Blur.NORMAL)
        val inset = 1.3f * density
        glassTmp.set(r.left + inset, r.top + inset, r.right - inset, r.bottom - inset)
        lgPath.reset()
        lgPath.addRoundRect(glassTmp, (radius - inset).coerceAtLeast(0f), (radius - inset).coerceAtLeast(0f), Path.Direction.CW)
        canvas.drawPath(lgPath, lgRimPaint)

        // 底边内侧一条更窄的聚光（折射亮线，柔化）
        lgRimPaint.strokeWidth = 1.8f * density
        lgRimPaint.color = 0x2EFFFFFF
        lgRimPaint.maskFilter = BlurMaskFilter(1.2f * density, BlurMaskFilter.Blur.NORMAL)
        val bi = 1.6f * density
        lgPath.reset()
        lgPath.moveTo(r.left + radius, r.bottom - bi)
        lgPath.lineTo(r.right - radius, r.bottom - bi)
        canvas.drawPath(lgPath, lgRimPaint)

        canvas.restoreToCount(save)
    }

    private fun drawKey(canvas: Canvas, key: Key) {
        val rect = key.rect
        if (rect.width() <= 0f) return
        val pressed = key == pressedKey
        val radius = (if (glassMode) keyGlassRadiusDp else keyRadiusDp) * density
        val shiftOn = key.value == KEY_SHIFT && shifted

        if (glassMode) {
            // 玻璃键帽的材质已烘焙在 glassLayer 里；这里只叠按下时的提亮
            if (pressed && !shiftOn) {
                keyPaint.color = colorKeyDownGlass
                canvas.drawRoundRect(rect, radius, radius, keyPaint)
            }
        } else {
            // 键帽：纯色圆角矩形，没有渐变/描边/投影
            keyPaint.color = when {
                shiftOn -> colorText
                pressed -> colorKeyDown
                else -> colorKey
            }
            canvas.drawRoundRect(rect, radius, radius, keyPaint)
            if (pressed && !shiftOn) canvas.drawRoundRect(rect, radius, radius, pressPaint)
        }

        val fg = if (shiftOn) colorOnKeyDark else colorText
        val keyH = rect.height()

        when {
            key.icon == Icon.SHIFT -> drawShiftIcon(canvas, rect, fg, keyH)
            key.icon == Icon.BACKSPACE -> drawBackspaceIcon(canvas, rect, fg, keyH)
            key.icon == Icon.WAVE -> drawWaveIcon(canvas, rect, keyH)
            key.value == KEY_LANG -> drawLangKey(canvas, rect, keyH)
            key.style == KeyStyle.ACTION -> drawLabel(canvas, rect, key.label, fg, keyH)
            key.sub != null -> {
                // 字母 + 键顶小字：字母基线固定在 0.7167 键高处，与参考图字形位置一致
                letterPaint.color = fg
                letterPaint.textSize = keyH * 0.4375f
                val baseline = rect.top + keyH * 0.7167f
                canvas.drawText(key.label, rect.centerX(), baseline, letterPaint)
                subPaint.textSize = keyH * 0.2083f
                val subCy = rect.top + keyH * 0.198f
                val subBaseline = subCy - (subPaint.descent() + subPaint.ascent()) / 2f
                canvas.drawText(key.sub, rect.centerX(), subBaseline, subPaint)
            }
            else -> drawLabel(canvas, rect, key.label, fg, keyH)
        }
    }

    /** 普通文字标签（123 / ABC / 符号 / 动作键文字），在键内垂直居中 */
    private fun drawLabel(canvas: Canvas, rect: RectF, text: String, color: Int, keyH: Float) {
        labelPaint.color = color
        labelPaint.textSize = keyH * 0.355f
        val baseline = rect.centerY() - (labelPaint.descent() + labelPaint.ascent()) / 2f
        canvas.drawText(text, rect.centerX(), baseline, labelPaint)
    }

    /** Shift 图标：描边的向上箭头（参考图线宽约 1.6dp） */
    private fun drawShiftIcon(canvas: Canvas, rect: RectF, color: Int, keyH: Float) {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val s = keyH
        val head = s * 0.145f      // 箭头半宽
        val stem = s * 0.062f      // 箭杆半宽
        val top = cy - s * 0.150f
        val shoulder = cy + s * 0.020f
        val bottom = cy + s * 0.145f
        val path = Path().apply {
            moveTo(cx, top)
            lineTo(cx - head, shoulder)
            lineTo(cx - stem, shoulder)
            lineTo(cx - stem, bottom)
            lineTo(cx + stem, bottom)
            lineTo(cx + stem, shoulder)
            lineTo(cx + head, shoulder)
            close()
        }
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = 1.6f * density
        canvas.drawPath(path, iconStrokePaint)
    }

    /** 退格图标：描边的左向标签形状 + 内部叉（参考图线宽约 1.6dp） */
    private fun drawBackspaceIcon(canvas: Canvas, rect: RectF, color: Int, keyH: Float) {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val s = keyH
        val w = s * 0.185f          // 半宽
        val h = s * 0.130f          // 半高
        val tip = s * 0.062f        // 左侧尖角宽度
        val path = Path().apply {
            moveTo(cx - w, cy)
            lineTo(cx - w + tip, cy - h)
            lineTo(cx + w, cy - h)
            lineTo(cx + w, cy + h)
            lineTo(cx - w + tip, cy + h)
            close()
        }
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = 1.6f * density
        canvas.drawPath(path, iconStrokePaint)

        // 内部叉
        val xr = s * 0.058f
        val xCx = cx + s * 0.012f
        canvas.drawLine(xCx - xr, cy - xr, xCx + xr, cy + xr, iconStrokePaint)
        canvas.drawLine(xCx + xr, cy - xr, xCx - xr, cy + xr, iconStrokePaint)
    }

    /**
     * 空格中央的波形图标（参考图 7 个元素，高度比 12:32:64:40:18:32:12，间距 3.9dp）。
     * 只是装饰，空格键本身仍然上屏一个空格。
     */
    private fun drawWaveIcon(canvas: Canvas, rect: RectF, keyH: Float) {
        val ratios = floatArrayOf(12f, 32f, 64f, 40f, 18f, 32f, 12f)
        val step = 3.9f * density
        val maxH = keyH * 0.4375f      // 最高一根 64px ≈ 21dp
        val cx = rect.centerX()
        val cy = rect.centerY()
        val halfW = step * (ratios.size - 1) / 2f
        iconStrokePaint.color = colorText
        iconStrokePaint.strokeWidth = 2.2f * density
        ratios.forEachIndexed { i, r ->
            val x = cx - halfW + i * step
            val hh = maxH * (r / 64f) / 2f
            canvas.drawLine(x, cy - hh, x, cy + hh, iconStrokePaint)
        }
    }

    /** 拼/英 切换键：当前语言亮、另一语言暗，中间一道很淡的弧线 */
    private fun drawLangKey(canvas: Canvas, rect: RectF, keyH: Float) {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val activeChar = if (chineseMode) "拼" else "英"
        val otherChar = if (chineseMode) "英" else "拼"

        // 很淡的弧线（参考图里两个汉字之间的换向弧）
        iconStrokePaint.color = if (glassMode) 0x66FFFFFF else 0xFF3A3A3A.toInt()
        iconStrokePaint.strokeWidth = 1.3f * density
        val arcR = keyH * 0.150f
        val arcCx = cx + keyH * 0.030f
        val arcCy = cy - keyH * 0.030f
        canvas.drawArc(
            arcCx - arcR, arcCy - arcR, arcCx + arcR, arcCy + arcR,
            -80f, 95f, false, iconStrokePaint
        )

        labelPaint.color = colorText
        labelPaint.textSize = keyH * 0.320f
        canvas.drawText(activeChar, cx - keyH * 0.119f, cy - keyH * 0.098f, labelPaint)

        labelPaint.color = if (glassMode) 0xB0B0B0.toInt() else 0xFF8C8C8C.toInt()
        labelPaint.textSize = keyH * 0.225f
        canvas.drawText(otherChar, cx + keyH * 0.069f, cy + keyH * 0.144f, labelPaint)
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
                if (key != null && key.rect.contains(event.x, event.y)) dispatchKey(key)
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
                layoutKeys(width.toFloat())
                invalidate()
            }
            KEY_LETTERS -> {
                symbolPage = false
                shifted = false
                layoutKeys(width.toFloat())
                invalidate()
            }
            else -> {
                var value = key.value
                if (!symbolPage && shifted && value.length == 1 && value[0] in 'a'..'z') {
                    value = value.uppercase()
                    shifted = false
                    invalidate()
                }
                onKeyListener?.onKey(value)
            }
        }
    }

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
