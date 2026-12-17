package com.example.miniime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider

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
        /** 长按输出的字符（字母键长按出键顶符号/数字，逗号键长按出句号） */
        val longSub: String? = null,
        val style: KeyStyle = KeyStyle.LETTER,
        val icon: Icon = Icon.NONE,
        val gapBefore: Float = 5f,
    ) {
        val rect = RectF()
        /** 大写输出缓存（Shift 上屏用），避免每次按下 Shift+字母都 uppercase() 分配 */
        val upperValue: String? =
            if (value.length == 1 && value[0] in 'a'..'z') value[0].uppercaseChar().toString() else null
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
            Key(c.uppercaseChar().toString(), c.toString(), 1f, ((i + 1) % 10).toString(), longSub = ((i + 1) % 10).toString())
        },
        "asdfghjkl".mapIndexed { i, c ->
            Key(c.uppercaseChar().toString(), c.toString(), 1f, symbolSubs[i], longSub = symbolSubs[i])
        },
        listOf(Key("", KEY_SHIFT, fnWeight, style = KeyStyle.FUNCTION, icon = Icon.SHIFT, gapBefore = 0f)) +
            "zxcvbnm".mapIndexed { i, c ->
                Key(
                    c.uppercaseChar().toString(), c.toString(), 1f, letterSubs[i], longSub = letterSubs[i],
                    gapBefore = if (i == 0) 10.3f else 5f,
                )
            } +
            listOf(
                Key(
                    "", KEY_BACKSPACE, fnWeight,
                    style = KeyStyle.FUNCTION, icon = Icon.BACKSPACE, gapBefore = 10.3f,
                )
            ),
        buildBottomRow(firstLabel = "123", firstValue = KEY_SYM),
    )

    private fun numBottomRow(): List<Key> = listOf(
        Key("ABC", KEY_LETTERS, 1.25f, style = KeyStyle.FUNCTION, gapBefore = 0f),
        Key("符号", KEY_SYMBOL, 1.25f, style = KeyStyle.FUNCTION, gapBefore = 5f),
        Key("0", "0", 1f, gapBefore = 5f),
        Key("", KEY_BACKSPACE, 1.25f, style = KeyStyle.FUNCTION, icon = Icon.BACKSPACE, gapBefore = 5f),
    )

    /** 符号页 / 表情页的底行：ABC + 123 + 空格 + 退格 */
    private fun funcBottomRow(firstLabel: String, firstValue: String): List<Key> = listOf(
        Key(firstLabel, firstValue, fnWeight, style = KeyStyle.FUNCTION, gapBefore = 0f),
        Key("123", KEY_NUM, fnWeight, style = KeyStyle.FUNCTION, gapBefore = 5f),
        Key("", KEY_SPACE, 3.2f, style = KeyStyle.SPACE, icon = Icon.WAVE, gapBefore = 5f),
        Key("", KEY_BACKSPACE, fnWeight, style = KeyStyle.FUNCTION, icon = Icon.BACKSPACE, gapBefore = 5f),
    )

    /** 九宫格数字键盘（点 123 进入；中英文主键盘都是 26 键）：1 2 3 / 4 5 6 / 7 8 9 / ABC 符号 0 ⌫ */
    private val numRows: List<List<Key>> = listOf(
        listOf("1", "2", "3").mapIndexed { i, s -> Key(s, s, 1f, gapBefore = if (i == 0) 0f else 6f) },
        listOf("4", "5", "6").mapIndexed { i, s -> Key(s, s, 1f, gapBefore = if (i == 0) 0f else 6f) },
        listOf("7", "8", "9").mapIndexed { i, s -> Key(s, s, 1f, gapBefore = if (i == 0) 0f else 6f) },
        numBottomRow(),
    )

    /** 符号页：7 列中文标点 + 常用符号，底行 ABC / 123 / 空格 / 退格 */
    private val symRows: List<List<Key>> = listOf(
        listOf("，", "。", "？", "！", "、", "：", "；").mapIndexed { i, s -> Key(s, s, 1f, gapBefore = if (i == 0) 0f else 6f) },
        listOf("“", "”", "‘", "’", "（", "）", "《").mapIndexed { i, s -> Key(s, s, 1f, gapBefore = if (i == 0) 0f else 6f) },
        listOf("》", "@", "#", "￥", "%", "&", "-").mapIndexed { i, s -> Key(s, s, 1f, gapBefore = if (i == 0) 0f else 6f) },
        funcBottomRow("ABC", KEY_LETTERS),
    )

    /** 表情页：8 列常用 emoji，点一下直接上屏 */
    private val emojiList = listOf(
        "😀", "😁", "😂", "🤣", "😊", "😍", "😘", "😜",
        "🤔", "😎", "😭", "😡", "👍", "👎", "👌", "🙏",
        "👏", "💪", "❤️", "💔", "🎉", "🔥", "✨", "🌹",
        "🍎", "☕", "⚽", "🚗", "🐶", "🐱", "🌙", "🍺"
    )
    private val emojiRows: List<List<Key>> = emojiList.chunked(8).map { chunk ->
        chunk.mapIndexed { i, e -> Key(e, "emoji:$e", 1f, gapBefore = if (i == 0) 0f else 4f) }
    } + listOf(funcBottomRow("ABC", KEY_LETTERS))

    /** 底部功能行：123/ABC + 逗号 + 空格 + 拼/英 + 动作键（两页共用同一套键位比例） */
    private fun buildBottomRow(firstLabel: String, firstValue: String): List<Key> {
        val lang = Key("拼/英", KEY_LANG, 1.21f, style = KeyStyle.FUNCTION, gapBefore = 5f)
        val action = Key("完成", KEY_ACTION, 2.02f, style = KeyStyle.ACTION, gapBefore = 5f)
        langKeys += lang
        actionKeys += action
        return listOf(
            Key(firstLabel, firstValue, 2.02f, style = KeyStyle.FUNCTION, gapBefore = 0f),
            Key("，", ",", 1.21f, sub = "。", longSub = "。", style = KeyStyle.FUNCTION, gapBefore = 5f),
            Key("", KEY_SPACE, 4.43f, style = KeyStyle.SPACE, icon = Icon.WAVE, gapBefore = 5f),
            lang,
            action,
        )
    }

    /** 当前页面：字母 26 键 / 九宫格数字 / 符号 / 表情 */
    private var page = PAGE_LETTERS

    /** 当前页的行集合 */
    private val rows: List<List<Key>>
        get() = when (page) {
            PAGE_NUM -> numRows
            PAGE_SYMBOL -> symRows
            PAGE_EMOJI -> emojiRows
            else -> letterRows
        }

    // ---------- 输入状态（只影响显示） ----------

    /** Shift 是否生效（一次性：按下一个字母后自动复位） */
    private var shifted = false

    /** 双击 Shift 锁定的 Caps（英文连续大写） */
    private var capsLocked = false

    /** 英文句首自动大写（由 ImeService 根据光标前文本同步） */
    private var autoCaps = false

    /** 上次抬起 Shift 的时间，用于判定双击 */
    private var lastShiftTap = 0L

    /** 有效大写状态：Shift / Caps / 句首自动大写任一成立 */
    private val effectiveShift: Boolean
        get() = shifted || capsLocked || autoCaps

    /** 空格左右滑动移光标 */
    var onCursorMoveListener: ((Int) -> Unit)? = null

    /** 字母区滑行输入：一次连续划过多个字母键，抬手时回传按顺序记录的字母串 */
    var onSwipeListener: ((String) -> Unit)? = null

    /** 是否中文模式（仅用于底部「拼/英」键的显示） */
    private var chineseMode = true

    // ---------- 尺寸（dp） ----------

    private val density = resources.displayMetrics.density
    private val appCtx = context.applicationContext

    /** 键盘高度倍率（设置里可调）与按键放大预览开关 */
    private var heightScale = 1.18f
    private var previewEnabled = true

    /** 屏幕左右留白：7.8dp（参考图 27px @density3.5） */
    private val sidePad = 7.8f

    /** 键间距：5dp（参考图 17.5px） */
    private val gapDp = 4f

    /** 行间距：9.8dp（参考图 34.3px） */
    private val rowGapDp = 9f

    /** 键盘顶部留白：5dp */
    private val topPadDp = 5f

    /** 键盘底部留白：19.6dp（对齐参考图底缘留白） */
    private val bottomPadDp = 19.6f

    /** 键帽圆角：7.5dp（参考图 22px） */
    private val keyRadiusDp = 7.5f

    /** 玻璃模式的键帽圆角：对齐 iOS 26 Liquid Glass 的 6pt 统一圆角 */
    private val keyGlassRadiusDp = 6f

    /** 键高 / 键宽（参考图 147px / 104px） */
    private val keyAspect = 1.4118f

    // ---------- 配色（取自参考图像素） ----------

    private val colorBg = 0xFF050505.toInt()
    private val colorKey = 0xFF2A2A2A.toInt()
    private val colorKeyDown = 0xFF3C3C3C.toInt()

    // 液态玻璃（iOS 26 Liquid Glass）：高透明、无影、统一材质——字母键/功能键/空格共用
    // 同一层半透明白玻璃（45%），背景光线与色彩直接透上来；无描边、无投影、无渐变；
    // 按下时提亮（光泽捕捉）并跟随手指位置叠加动态高光；圆角统一 6dp。
    // 参考实机截图：键帽是「柔白高光→冷灰蓝底部」的软胶玻璃块，带柔和下方阴影；
    // 仍是半透明材质（字母/功能/空格同一材质），背景色彩能透出，圆角统一 6dp。
    private val colorKeyGlass = 0xEBFFFFFF.toInt()        // 键帽基色（渐变在 drawGlassBody 内烘焙）
    private val colorKeyGlassFn = colorKeyGlass           // 与字母键同一材质
    private val colorKeyGlassSpace = colorKeyGlass        // 与字母键同一材质
    private val colorKeyDownGlass = 0x40FFFFFF.toInt()    // 按下：玻璃捕捉光线后的提亮
    private val colorAction = 0xFF5789DA.toInt()   // 动作键（发送）蓝，取自参考截图
    private val colorActionGlass = 0xE0729FE8.toInt()     // 动作键蓝玻璃（渐变在 drawGlassBody 内）
    private val colorKeyGlassSolid = 0xE35586D8.toInt()   // Shift 打开时蓝玻璃
    private val colorGlassText = 0xFF151515.toInt()       // 玻璃上的主文字：纯中性近黑（参考图 #151515）
    private val colorSubGlass = 0xFF8A8A8A.toInt()        // 玻璃上的键顶角标：中性灰
    private val colorGlassActionDisabled = 0xFFC7CBCF.toInt() // 发送键空输入禁用态底色（参考图 #C7CBCF）
    private val colorGlassActionDisabledText = 0xFF8C9093.toInt() // 禁用态文字（参考图 #8C9093）
    /** 右下角动作键是否可用（仅 SEND 在输入框为空时禁用） */
    private var actionEnabled = true

    /** true = 整块面板透明（窗口在做背景模糊），键帽用半透明版本 */
    private var glassMode = false
    private val colorText = 0xFFE9E9E9.toInt()
    private val colorSub = 0xFF7F7F7F.toInt()
    private val colorOnKeyDark = 0xFF141414.toInt()

    // ---------- 画笔 ----------

    private val bgPaint = Paint().apply { color = colorBg }
    private val previewBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val previewTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    // ---- Liquid Glass 光照层（软件位图缓存：每颗键的投影/玻璃体/镜面边缘/斜向光泽/高光斑一次烘焙） ----
    private var glassLayer: Bitmap? = null
    // 非玻璃（深色/实色）键盘静态底图缓存：按键抬起只重绘按下键与预览，跟手更稳、单帧 draw 调用更少
    private var baseLayer: Bitmap? = null
    private var baseSigW = -1
    private var baseSigH = -1
    private var baseSigPage = -1
    private var baseSigBg = 0
    private var baseSigShift = false
    private var baseSigCaps = false
    private var baseSigAction = false
    private var baseSigChinese = false
    // 玻璃层缓存签名（用基础字段比较，避免 onDraw 每帧拼接字符串产生分配）
    private var glassSigW = -1
    private var glassSigH = -1
    private var glassSigPage = -1
    private var glassSigShift = false
    private var glassSigCaps = false
    private var glassSigAuto = false
    private var glassSigOpacity = -1f
    private var glassSigAction = false
    private var glassSigChinese = false
    private var glassSigLabel = ""
    /** 玻璃透明度档位 0..1（与设置里的面板透明度联动）：决定键帽白色 alpha */
    private var glassOpacity = 0.5f
    private val glassShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glassDetailPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassNoisePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var noiseShader: BitmapShader? = null
    private val glassSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassHotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassSrcAtop = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
    // 实时高光（模拟玻璃表面捕捉光线）：触摸时跟随指尖；静止时随设备倾斜移动。
    // 加速度计不需要任何权限、只读取重力方向用于光影位置，不存储/不上传；键盘隐藏即注销。
    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var specActive = false
    private var specX = 0f
    private var specY = 0f
    private var specLastX = -999f
    private var specLastY = -999f
    private val specRadius = 150f * density
    private var sensorManager: SensorManager? = null
    private var tiltRegistered = false
    private var tiltFirst = true
    private var tiltX = 0f
    private var tiltY = 0f
    private val tiltListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val v = event?.values ?: return
            if (v.size < 2 || width <= 0 || height <= 0) return
            val g = SensorManager.GRAVITY_EARTH
            // 竖持时 y≈+g、平放时 z≈+g；把倾斜量映射为玻璃表面的反光位置
            val ax = (-v[0] / g).coerceIn(-1f, 1f)
            val ay = ((v[1] - g) / g).coerceIn(-1f, 1f)
            val targetX = width * (0.5f + ax * 0.42f)
            val targetY = height * (0.5f + ay * 0.34f)
            if (tiltFirst) {
                tiltFirst = false
                tiltX = targetX
                tiltY = targetY
            } else {
                tiltX += (targetX - tiltX) * 0.35f
                tiltY += (targetY - tiltY) * 0.35f
            }
            // 触摸期间由指尖高光接管；静止时不触发重绘（只有光斑位置明显变化才更新）
            if (!specActive && glassMode) {
                val dx = tiltX - specX
                val dy = tiltY - specY
                if (specPaint.shader == null || dx * dx + dy * dy > 9f * density * density) {
                    updateSpecular(tiltX, tiltY, false)
                    invalidate()
                }
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }
    private val glassClip = Path()
    private val iconPath = Path()
    private val waveRatios = floatArrayOf(12f, 32f, 64f, 40f, 18f, 32f, 12f)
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

    // ---------- 多点触控与按压状态 ----------
    // 每根手指独立占一个槽位：两拇指快速交替或同时落下时，各自按下、各自抬起、各自上报，
    // 不会因为第二根手指的 POINTER_DOWN / POINTER_UP 没被处理而丢键。
    private val MAX_POINTERS = 10
    private val ptrIds = IntArray(MAX_POINTERS) { -1 }
    private val ptrKeys = arrayOfNulls<Key>(MAX_POINTERS)
    private val ptrDownKeys = arrayOfNulls<Key>(MAX_POINTERS)
    private val ptrDownX = FloatArray(MAX_POINTERS)
    private val ptrDownY = FloatArray(MAX_POINTERS)
    private val ptrAnchorX = FloatArray(MAX_POINTERS)
    private val ptrConsumed = BooleanArray(MAX_POINTERS)
    private val ptrSpaceMoved = BooleanArray(MAX_POINTERS)
    private val ptrSwipeEligible = BooleanArray(MAX_POINTERS)
    private val ptrSwipeText = arrayOfNulls<StringBuilder>(MAX_POINTERS)
    private val ptrSwipeDist = FloatArray(MAX_POINTERS)
    private val ptrSwipeLastX = FloatArray(MAX_POINTERS)
    private val ptrSwipeLastY = FloatArray(MAX_POINTERS)
    /** 最近落下/滑动的那根手指的槽位：用于按键放大预览与弹簧提亮 */
    private var primarySlot = -1
    // 最近按下手指的当前键（绘制高亮和预览用）
    private var pressedKey: Key? = null
    // 按键预览浮现：按下 80ms 内从 0.92 倍缓动到 1 倍并轻微上移，松手不拖尾
    private var previewPopKey: Key? = null
    private var previewPopStartNs = 0L
    private val previewPopRunnable = object : Runnable {
        override fun run() {
            val k = previewPopKey ?: return
            if (!previewEnabled || pressedKey !== k) return
            val ms = (System.nanoTime() - previewPopStartNs) / 1_000_000f
            invalidate()
            if (ms < PREVIEW_POP_MS) postOnAnimation(this)
        }
    }
    private fun startPreviewPop(key: Key?) {
        if (!previewEnabled || key == null || key.style != KeyStyle.LETTER || page == PAGE_EMOJI) return
        if (primarySlot >= 0 && ptrConsumed[primarySlot]) return
        previewPopKey = key
        previewPopStartNs = System.nanoTime()
        removeCallbacks(previewPopRunnable)
        postOnAnimation(previewPopRunnable)
    }
    // 抬手容错半径：在键内按下、抬起时指尖滑出边缘一点或落进键缝死区，仍算按到这个键
    private val tapSlop = 16f * density
    // 按压弹簧：0 = 完全抬起，1 = 按下峰值（允许轻微过冲）；pressGlowKey 让松手后的回落也有动画
    private var pressGlowKey: Key? = null
    private var pressLift = 0f
    private var pressLiftVel = 0f
    private var pressAnimating = false
    private var pressLastNs = 0L

    // ---------- 长按（空格 → 关于页）与连删（退格） ----------

    /** 长按判定阈值（毫秒）：只对空格键生效，用于打开关于页 */
    private val longPressDelay = 450L

    /** 退格连删：按住多久后开始连删、连删间隔 */
    private val repeatStartDelay = 420L
    private val repeatInterval = 55L
    // 连删加速：按住越久删得越快，长按删除更顺手（从 52ms 平滑加速到 26ms）
    private val ptrRepeatCount = IntArray(MAX_POINTERS)

    private val longPressRunnables = Array(MAX_POINTERS) { slot -> Runnable { onLongPressSlot(slot) } }
    private val repeatRunnables = Array(MAX_POINTERS) { slot ->
        object : Runnable {
            override fun run() {
                onBackspaceRepeatSlot(slot)
            }
        }
    }

    private fun cancelSlotTimers(slot: Int) {
        removeCallbacks(longPressRunnables[slot])
        removeCallbacks(repeatRunnables[slot])
    }

    private fun onLongPressSlot(slot: Int) {
        if (ptrIds[slot] < 0 || ptrConsumed[slot]) return
        val key = ptrKeys[slot] ?: return
        when {
            key.value == KEY_SPACE -> {
                ptrConsumed[slot] = true
                ptrKeys[slot] = null
                if (slot == primarySlot) {
                    pressedKey = null
                    startPressSpring()
                }
                invalidate()
                onLongPressListener?.invoke()
            }
            key.longSub != null -> {
                // 长按字母出键顶的符号/数字，长按逗号出句号
                ptrConsumed[slot] = true
                onKeyListener?.onKey(key.longSub)
                invalidate()
            }
        }
    }

    private fun onBackspaceRepeatSlot(slot: Int) {
        if (ptrIds[slot] < 0 || ptrKeys[slot]?.value != KEY_BACKSPACE) return
        // 标记已长按：抬手时不再重复上报，修掉「松手多删一个字」
        ptrConsumed[slot] = true
        onKeyListener?.onKey(KEY_BACKSPACE)
        val step = ptrRepeatCount[slot]++
        val delay = (repeatInterval - step * 2L).coerceAtLeast(26L)
        postDelayed(repeatRunnables[slot], delay)
    }

    private fun scheduleKeyHold(slot: Int, key: Key) {
        cancelSlotTimers(slot)
        if (ptrIds[slot] < 0 || ptrConsumed[slot]) return
        when {
            key.value == KEY_SPACE && onLongPressListener != null ->
                postDelayed(longPressRunnables[slot], longPressDelay)
            key.value == KEY_BACKSPACE -> postDelayed(repeatRunnables[slot], repeatStartDelay)
            key.longSub != null -> postDelayed(longPressRunnables[slot], longPressDelay)
        }
    }

    private fun hasActivePressedKey(): Boolean {
        for (i in 0 until MAX_POINTERS) {
            if (ptrIds[i] >= 0 && !ptrConsumed[i] && ptrKeys[i] != null) return true
        }
        return false
    }

    private fun isKeyPressed(key: Key): Boolean {
        for (i in 0 until MAX_POINTERS) {
            if (ptrIds[i] >= 0 && ptrKeys[i] === key) return true
        }
        return false
    }

    private fun findSlot(id: Int): Int {
        for (i in 0 until MAX_POINTERS) if (ptrIds[i] == id) return i
        return -1
    }

    private fun allocateSlot(id: Int): Int {
        for (i in 0 until MAX_POINTERS) if (ptrIds[i] == id) return i
        for (i in 0 until MAX_POINTERS) if (ptrIds[i] < 0) return i
        return -1
    }

    private fun clearSlot(slot: Int) {
        cancelSlotTimers(slot)
        ptrIds[slot] = -1
        ptrKeys[slot] = null
        ptrDownKeys[slot] = null
        ptrConsumed[slot] = false
        ptrSpaceMoved[slot] = false
        ptrSwipeEligible[slot] = false
        ptrSwipeText[slot] = null
        ptrSwipeDist[slot] = 0f
        ptrRepeatCount[slot] = 0
    }

    private fun cancelAllPointers() {
        var any = pressedKey != null
        for (i in 0 until MAX_POINTERS) {
            if (ptrIds[i] >= 0) any = true
            clearSlot(i)
        }
        primarySlot = -1
        pressedKey = null
        if (glassMode) startPressSpring()
        if (any) invalidate()
    }

    /** 取消所有按压相关定时器与状态（键盘隐藏/视图移除时调用，防止后台误触发长按或连删） */
    fun cancelPendingInput() {
        var any = pressedKey != null
        for (i in 0 until MAX_POINTERS) {
            if (ptrIds[i] >= 0) any = true
            clearSlot(i)
        }
        primarySlot = -1
        pressAnimating = false
        pressLift = 0f
        pressLiftVel = 0f
        pressGlowKey = null
        removeCallbacks(previewPopRunnable)
        previewPopKey = null
        if (pressedKey != null) any = true
        pressedKey = null
        if (any) invalidate()
    }

    private fun startPressSpring() {
        if (!glassMode) return
        if (!pressAnimating) {
            pressAnimating = true
            pressLastNs = 0L
        }
        postInvalidateOnAnimation()
    }

    /** 轻量弹簧积分：仅在按压/回落约 0.2 秒内按帧推进，无对象分配，稳定后停止重绘 */
    private fun stepPressSpring() {
        val now = System.nanoTime()
        if (pressLastNs == 0L) {
            pressLastNs = now
            postInvalidateOnAnimation()
            return
        }
        val dt = ((now - pressLastNs) / 1_000_000_000f).coerceIn(0.001f, 0.032f)
        pressLastNs = now
        val target = if (hasActivePressedKey()) 1f else 0f
        val acc = (target - pressLift) * 320f - pressLiftVel * 26f
        pressLiftVel += acc * dt
        pressLift += pressLiftVel * dt
        if (pressLift < 0f) {
            pressLift = 0f
            pressLiftVel = 0f
        }
        val settled = (target - pressLift) > -0.002f && (target - pressLift) < 0.002f &&
            pressLiftVel > -0.02f && pressLiftVel < 0.02f
        if (settled) {
            pressLift = target
            pressLiftVel = 0f
            pressAnimating = false
            if (target == 0f) pressGlowKey = null
        } else {
            postInvalidateOnAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        cancelPendingInput()
        // 输入视图销毁时回收玻璃层整键盘位图，避免残留数 MB 显存/内存
        glassLayer?.let { if (!it.isRecycled) it.recycle() }
        glassLayer = null
        baseLayer?.let { if (!it.isRecycled) it.recycle() }
        baseLayer = null
        baseSigW = -1
        glassSigW = -1
        glassSigH = -1
        glassSigPage = -1
        specActive = false
        specPaint.shader = null
        setTiltActive(false)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // 不再启用倾斜反光：减少传感器唤醒与额外重绘，保证输入流畅
        setTiltActive(false)
    }

    private fun setTiltActive(active: Boolean) {
        if (active == tiltRegistered) return
        if (active) {
            val sm = sensorManager ?: (context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
                .also { sensorManager = it }
            val sensor = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (sm != null && sensor != null) {
                tiltFirst = true
                tiltRegistered = sm.registerListener(tiltListener, sensor, SensorManager.SENSOR_DELAY_UI)
                if (tiltRegistered) return
            }
        } else {
            if (tiltRegistered) sensorManager?.unregisterListener(tiltListener)
            tiltRegistered = false
            if (!specActive && specPaint.shader != null) {
                specPaint.shader = null
                invalidate()
            }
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

    /** 读取偏好（键盘高度、按键预览），在创建与每次弹出键盘时调用 */
    fun applyPrefs() {
        val newScale = Prefs.heightScale(appCtx)
        val newPreview = Prefs.keyPreview(appCtx)
        // 每次弹出键盘都会调用：参数没变就不触发整键盘重新测量/重绘，加快键盘弹出
        if (newScale == heightScale && newPreview == previewEnabled) return
        heightScale = newScale
        previewEnabled = newPreview
        requestLayout()
        invalidate()
    }

    /** 切换页面：0 字母 / 1 九宫格数字 / 2 符号 / 3 表情 */
    fun setPage(p: Int) {
        if (page == p) return
        page = p
        shifted = false
        capsLocked = false
        if (width > 0) layoutKeys(width.toFloat())
        notifyAccessibilityChanged()
        invalidate()
    }

    fun currentPage(): Int = page

    /** 英文句首自动大写 */
    fun setAutoCaps(on: Boolean) {
        if (autoCaps == on) return
        autoCaps = on
        invalidate()
    }

    /** 同步中/英模式，仅影响「拼/英」键的显示 */
    /** 面板背景色（透明度/圆角由外层容器绘制时传透明，让容器背景透出） */
    fun setPanelBg(color: Int) {
        if (glassMode) return
        if (bgPaint.color == color) return
        bgPaint.color = color
        setBackgroundColor(color)
        invalidate()
    }

    /** 切换液态玻璃：面板不自己画底（交给做模糊的窗口），键帽换成半透明色 */
    fun setGlassMode(on: Boolean) {
        if (glassMode == on) return
        glassMode = on
        val bg = if (on) 0x00000000 else colorBg
        bgPaint.color = bg
        setBackgroundColor(bg)
        // 浅色液态玻璃：深色文字直接压在浅色磨砂键帽上，不需要投影
        letterPaint.setShadowLayer(0f, 0f, 0f, 0)
        labelPaint.setShadowLayer(0f, 0f, 0f, 0)
        subPaint.setShadowLayer(0f, 0f, 0f, 0)
        subPaint.color = if (on) colorSubGlass else colorSub
        glossShader = null
        if (on) {
            // 目标样式是纯平涂键帽，不启动倾斜反光
            specActive = false
            specPaint.shader = null
            setTiltActive(false)
        } else {
            specActive = false
            specPaint.shader = null
            pressAnimating = false
            pressLift = 0f
            pressLiftVel = 0f
            pressGlowKey = null
            setTiltActive(false)
        }
        invalidate()
    }

    /** 同步设置里的透明度档位（0..100 → 0..1）：同时作用于键帽半透明程度 */
    fun setGlassOpacity(opacityPercent: Int) {
        val v = (opacityPercent / 100f).coerceIn(0f, 1f)
        if (v == glassOpacity) return
        glassOpacity = v
        if (glassMode) invalidate()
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
        if (changed) {
            baseLayer?.let { if (!it.isRecycled) it.recycle() }
            baseLayer = null
            invalidate()
        }
    }

    /** 同步动作键可用状态（发送键在空输入框呈灰色禁用态） */
    fun setActionEnabled(enabled: Boolean) {
        if (actionEnabled == enabled) return
        actionEnabled = enabled
        invalidate()
    }

    // ---------- 测量与布局 ----------

    /** 由宽度反推键宽与键高：键高 = 键宽 × 1.4118，与参考图一致 */
    private fun keyMetrics(w: Float): Pair<Float, Float> {
        val usableW = w - sidePad * 2f * density
        val unitW = (usableW - gapDp * density * 9f) / 10f
        // 参考图里键高 = 键宽 × 1.4118。显示大小被调大的机型上宽度换算出的键高会偏矮，
        // 所以像 HeliBoard 那样给键盘高度设上下限（42dp..56dp），而不是纯按比例走。
        val keyH = (unitW * keyAspect * heightScale).coerceIn(40f * density, 84f * density)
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
        if (w != oldw || h != oldh) notifyAccessibilityChanged()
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
            // 九宫格数字页只有 3 列：按权重铺满整行（其余页面按 10 列的 unitW 走）
            val stretch = page != PAGE_LETTERS && totalWeight > 0f
            val rowW = if (stretch) usableW else totalWeight * unitW + totalGap
            var x = sidePad * density + (usableW - rowW) / 2f
            val y = topPad + rowIndex * (keyH + rowGapDp * density)
            row.forEachIndexed { i, key ->
                if (i > 0) x += key.gapBefore * density
                val kw = if (stretch) (usableW - totalGap) * key.weight / totalWeight else key.weight * unitW
                key.rect.set(x, y, x + kw, y + keyH)
                x += kw
            }
        }
    }

    // ---------- 绘制 ----------

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        if (glassMode) {
            // 静态玻璃层已烘焙全部键（含 Shift/动作/中英键随状态变化的底色与文字），
            // 按键帧只做 1 次底图拷贝 + 按下键的半透明反馈，不再逐帧重画动态键。
            ensureGlassLayer()?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            val radius = keyGlassRadiusDp * density
            val pk = pressedKey
            if (pk != null && pk.rect.width() > 0f) {
                if (!(pk.value == KEY_SHIFT && effectiveShift)) {
                    keyPaint.color = 0x24000000
                    canvas.drawRoundRect(pk.rect, radius, radius, keyPaint)
                }
            }
            rows.forEach { row ->
                row.forEach { key ->
                    if (key.rect.width() <= 0f) return@forEach
                    if (key !== pk && isKeyPressed(key) && !(key.value == KEY_SHIFT && effectiveShift)) {
                        keyPaint.color = 0x24000000
                        canvas.drawRoundRect(key.rect, radius, radius, keyPaint)
                    }
                }
            }
        } else {
            val base = ensureBaseLayer()
            if (base != null) {
                canvas.drawBitmap(base, 0f, 0f, null)
                // 只补画当前按下的键，静态键帽/文字直接复用底图
                val pk = pressedKey
                if (pk != null && pk.rect.width() > 0f) {
                    drawKey(canvas, pk)
                } else {
                    rows.forEach { row -> row.forEach { key ->
                        if (key.rect.width() > 0f && isKeyPressed(key)) drawKey(canvas, key)
                    } }
                }
            } else {
                rows.forEach { row -> row.forEach { key -> drawKey(canvas, key) } }
            }
        }
        drawPressedPreview(canvas)
    }

    /** 实色键盘静态底图：尺寸/页面/Shift/Caps/动作键/配色变化才重烘焙，普通按键不重画整键盘 */
    private fun ensureBaseLayer(): Bitmap? {
        if (glassMode || width <= 0 || height <= 0) return null
        val cached = baseLayer
        val same = cached != null && !cached.isRecycled &&
            baseSigW == width && baseSigH == height && baseSigPage == page &&
            baseSigBg == bgPaint.color && baseSigShift == effectiveShift &&
            baseSigCaps == capsLocked && baseSigAction == actionEnabled &&
            baseSigChinese == chineseMode
        if (same) return cached
        val bmp = try { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) } catch (t: Throwable) { return cached }
        val c = Canvas(bmp)
        rows.forEach { row -> row.forEach { key -> if (key.rect.width() > 0f) drawKey(c, key, staticBake = true) } }
        if (cached != null && cached !== bmp) cached.recycle()
        baseLayer = bmp
        baseSigW = width
        baseSigH = height
        baseSigPage = page
        baseSigBg = bgPaint.color
        baseSigShift = effectiveShift
        baseSigCaps = capsLocked
        baseSigAction = actionEnabled
        baseSigChinese = chineseMode
        return bmp
    }

    /** 按下按键时的放大预览（浮在键上方的小圆角气泡，可在设置里关闭） */
    private fun drawPressedPreview(canvas: Canvas) {
        val pk = pressedKey ?: return
        if (!previewEnabled || pk.style != KeyStyle.LETTER) return
        if (primarySlot >= 0 && ptrConsumed[primarySlot]) return
        if (pk.label.isEmpty() || page == PAGE_EMOJI) return
        val rect = pk.rect
        val keyH = rect.height()
        val w = maxOf(rect.width() * 1.12f, 48f * density)
        val h = keyH * 1.16f
        val cx = rect.centerX().coerceIn(w / 2f + 4f * density, width - w / 2f - 4f * density)
        var top = rect.top - h - 6f * density
        if (top < 2f * density) top = rect.top + 2f * density
        var scale = 1f
        if (previewPopKey === pk) {
            val t = ((System.nanoTime() - previewPopStartNs) / 1_000_000f / PREVIEW_POP_MS).coerceIn(0f, 1f)
            if (t < 1f) {
                val inv = 1f - t
                val ease = 1f - inv * inv * inv
                scale = 0.92f + 0.08f * ease
                top += inv * 4f * density
            }
        }
        previewBgPaint.color = if (glassMode) 0xF2FFFFFF.toInt() else 0xFF3A3A3A.toInt()
        previewTextPaint.color = if (glassMode) colorGlassText else 0xFFECECEC.toInt()
        previewTextPaint.textSize = keyH * 0.52f
        canvas.save()
        canvas.translate(cx, top + h / 2f)
        canvas.scale(scale, scale)
        canvas.drawRoundRect(-w / 2f, -h / 2f, w / 2f, h / 2f, 9f * density, 9f * density, previewBgPaint)
        val baseline = -(previewTextPaint.descent() + previewTextPaint.ascent()) / 2f
        canvas.drawText(pk.label, 0f, baseline, previewTextPaint)
        canvas.restore()
    }

    /** 指尖附近的柔和光斑：随触点移动实时重绘，模拟玻璃表面的动态反光 */
    private fun drawSpecular(canvas: Canvas) {
        val p = specPaint
        if (p.shader == null) return
        canvas.drawCircle(specX, specY, specRadius, p)
    }

    private fun updateSpecular(x: Float, y: Float, strong: Boolean) {
        val dx = x - specLastX
        val dy = y - specLastY
        if (specPaint.shader != null && dx * dx + dy * dy < 25f * density * density) return
        specX = x
        specY = y
        specLastX = x
        specLastY = y
        val c0 = if (strong) 0x30FFFFFF else 0x22FFFFFF
        val c1 = if (strong) 0x14FFFFFF else 0x0EFFFFFF
        specPaint.shader = RadialGradient(
            x, y, specRadius,
            intArrayOf(c0, c1, 0x00FFFFFF),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    /** 玻璃层签名：尺寸 / 页面 / 透明度 / Shift·Caps·中英·动作键状态 变化时重新烘焙 */
    private fun ensureGlassLayer(): Bitmap? {
        if (width <= 0 || height <= 0) return null
        val cached = glassLayer
        val label = actionKeys.firstOrNull()?.label ?: ""
        val same = cached != null && !cached.isRecycled &&
            glassSigW == width && glassSigH == height &&
            glassSigPage == page && glassSigOpacity == glassOpacity &&
            glassSigShift == effectiveShift && glassSigCaps == capsLocked &&
            glassSigAuto == autoCaps && glassSigAction == actionEnabled &&
            glassSigChinese == chineseMode && glassSigLabel == label
        if (same) return cached
        val bmp = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            return cached
        }
        val c = Canvas(bmp)
        rows.forEach { row ->
            row.forEach { key ->
                if (key.rect.width() > 0f) {
                    drawGlassBody(c, key)
                    // 全部键（含 Shift / 动作 / 中英）一起烘焙，按键帧不再重画任一键帽或文字
                    drawKey(c, key, staticBake = true)
                }
            }
        }
        if (cached != null && cached !== bmp) cached.recycle()
        glassLayer = bmp
        glassSigW = width
        glassSigH = height
        glassSigPage = page
        glassSigOpacity = glassOpacity
        glassSigShift = effectiveShift
        glassSigCaps = capsLocked
        glassSigAuto = autoCaps
        glassSigAction = actionEnabled
        glassSigChinese = chineseMode
        glassSigLabel = label
        return bmp
    }

    private fun ensureNoiseShader(): BitmapShader {
        noiseShader?.let { return it }
        val n = 64
        val px = IntArray(n * n)
        var seed = 0x9E3779B9.toInt()
        for (i in px.indices) {
            seed = seed * 1664525 + 1013904223
            val r = (seed ushr 24) and 0xFF
            px[i] = if (r < 136) ((3 + (r and 7)) shl 24) or 0x00FFFFFF
            else (((r and 3) + 1) shl 24)
        }
        val tile = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        tile.setPixels(px, 0, n, 0, 0, n, n)
        val sh = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        noiseShader = sh
        return sh
    }

    /**
     * 单颗键的液态玻璃材质（静态烘焙层），对齐参考实机截图的键帽：
     * 柔和下方投影 + 顶部纯白提亮 → 中段柔和过渡 → 底部冷灰蓝渐变（软胶/玻璃厚度感），
     * 圆角统一 6dp；无描边、无噪点，整体仍是半透明材质让背景色彩透出。
     * 全部在页面/尺寸/Shift 变化时烘焙到一张位图，按键绘制不再重复计算。
     */
    /** 键帽玻璃白：随透明度档位变化（默认 50 档约 57% 白，透出背后内容） */
    private fun glassWhiteColor(): Int {
        val a = ((0.30f + 0.55f * glassOpacity) * 255f).toInt().coerceIn(60, 235)
        return (a shl 24) or 0x00FFFFFF
    }

    /** 启用态动作键与 Shift 的半透明蓝（保持玻璃透感） */
    private fun glassBlueColor(): Int {
        val a = ((0.58f + 0.32f * glassOpacity) * 255f).toInt().coerceIn(150, 240)
        return (a shl 24) or 0x007DA2E0
    }

    private fun drawGlassBody(canvas: Canvas, key: Key) {
        val r = key.rect
        val radius = keyGlassRadiusDp * density
        // 1) 中性灰柔和投影（静态烘焙，热路径零开销）
        glassShadowPaint.color = 0x18000000
        glassShadowPaint.style = Paint.Style.FILL
        glassShadowPaint.setMaskFilter(BlurMaskFilter(3.0f * density, BlurMaskFilter.Blur.NORMAL))
        glassTmp.set(
            r.left + 0.6f * density,
            r.top + 1.0f * density,
            r.right - 0.6f * density,
            r.bottom + 1.9f * density,
        )
        canvas.drawRoundRect(glassTmp, radius, radius, glassShadowPaint)
        glassShadowPaint.setMaskFilter(null)

        // 2) 普通键的静态半透明玻璃底；Shift / 动作键随状态变色，改为每次绘制时动态填色
        if (key.value == KEY_SHIFT || key.style == KeyStyle.ACTION) return
        glassDetailPaint.style = Paint.Style.FILL
        glassDetailPaint.shader = null
        glassDetailPaint.color = glassWhiteColor()
        canvas.drawRoundRect(r, radius, radius, glassDetailPaint)
    }

    private fun drawKey(canvas: Canvas, key: Key, staticBake: Boolean = false) {
        val rect = key.rect
        if (rect.width() <= 0f) return
        val pressed = !staticBake && isKeyPressed(key)
        val radius = (if (glassMode) keyGlassRadiusDp else keyRadiusDp) * density
        val shiftOn = key.value == KEY_SHIFT && effectiveShift

        if (glassMode) {
            // 静态烘焙时 Shift / 动作键按当前状态绘制底色；实时绘制（非烘焙）时也会覆盖刷新
            if (key.value == KEY_SHIFT || key.style == KeyStyle.ACTION) {
                keyPaint.color = when {
                    shiftOn -> glassBlueColor()
                    key.style == KeyStyle.ACTION && !actionEnabled -> 0xD9C7CBCF.toInt()
                    key.style == KeyStyle.ACTION -> glassBlueColor()
                    else -> glassWhiteColor()
                }
                canvas.drawRoundRect(rect, radius, radius, keyPaint)
            }
            // 按下反馈：直接画在键帽上（无逐帧弹簧动画，输入更跟手）
            if (pressed && !shiftOn) {
                keyPaint.color = 0x24000000
                canvas.drawRoundRect(rect, radius, radius, keyPaint)
            }
        } else {
            // 键帽：纯色圆角矩形，没有渐变/描边/投影
            keyPaint.color = when {
                shiftOn -> colorText
                key.style == KeyStyle.ACTION -> when {
                    !actionEnabled -> colorKey
                    pressed -> 0xFF4B7BCC.toInt()
                    else -> colorAction
                }
                pressed -> colorKeyDown
                else -> colorKey
            }
            canvas.drawRoundRect(rect, radius, radius, keyPaint)
            if (pressed && !shiftOn && key.style != KeyStyle.ACTION) canvas.drawRoundRect(rect, radius, radius, pressPaint)
        }

        val fg = when {
            shiftOn -> 0xFFFFFFFF.toInt()
            key.style == KeyStyle.ACTION && !actionEnabled ->
                if (glassMode) colorGlassActionDisabledText else 0xFFA8A8A8.toInt()
            glassMode -> colorGlassText
            else -> colorText
        }
        val keyH = rect.height()

        when {
            key.icon == Icon.SHIFT -> drawShiftIcon(canvas, rect, fg, keyH)
            key.icon == Icon.BACKSPACE -> drawBackspaceIcon(canvas, rect, fg, keyH)
            key.icon == Icon.WAVE -> drawWaveIcon(canvas, rect, fg, keyH)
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
        if (key.value == KEY_SHIFT && capsLocked) {
            // Caps 锁定：Shift 键底部一个小圆点提示
            keyPaint.color = if (shiftOn) 0xFFFFFFFF.toInt() else if (glassMode) colorGlassText else colorText
            canvas.drawCircle(rect.centerX(), rect.bottom - 9f * density, 1.8f * density, keyPaint)
        }
    }

    /** 普通文字标签（123 / ABC / 符号 / 动作键文字），在键内垂直居中 */
    private fun drawLabel(canvas: Canvas, rect: RectF, text: String, color: Int, keyH: Float) {
        labelPaint.color = color
        labelPaint.textSize = if (page == PAGE_NUM && text.length == 1 && text[0] in '0'..'9') keyH * 0.50f else keyH * 0.355f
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
        iconPath.reset()
        iconPath.moveTo(cx, top)
        iconPath.lineTo(cx - head, shoulder)
        iconPath.lineTo(cx - stem, shoulder)
        iconPath.lineTo(cx - stem, bottom)
        iconPath.lineTo(cx + stem, bottom)
        iconPath.lineTo(cx + stem, shoulder)
        iconPath.lineTo(cx + head, shoulder)
        iconPath.close()
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = 1.6f * density
        canvas.drawPath(iconPath, iconStrokePaint)
    }

    /** 退格图标：描边的左向标签形状 + 内部叉（参考图线宽约 1.6dp） */
    private fun drawBackspaceIcon(canvas: Canvas, rect: RectF, color: Int, keyH: Float) {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val s = keyH
        val w = s * 0.185f          // 半宽
        val h = s * 0.130f          // 半高
        val tip = s * 0.062f        // 左侧尖角宽度
        iconPath.reset()
        iconPath.moveTo(cx - w, cy)
        iconPath.lineTo(cx - w + tip, cy - h)
        iconPath.lineTo(cx + w, cy - h)
        iconPath.lineTo(cx + w, cy + h)
        iconPath.lineTo(cx - w + tip, cy + h)
        iconPath.close()
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = 1.6f * density
        canvas.drawPath(iconPath, iconStrokePaint)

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
    private fun drawWaveIcon(canvas: Canvas, rect: RectF, color: Int, keyH: Float) {
        val ratios = waveRatios
        val step = 3.9f * density
        val maxH = keyH * 0.4375f      // 最高一根 64px ≈ 21dp
        val cx = rect.centerX()
        val cy = rect.centerY()
        val halfW = step * (ratios.size - 1) / 2f
        iconStrokePaint.color = color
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
        iconStrokePaint.color = if (glassMode) 0x33000000 else 0xFF3A3A3A.toInt()
        iconStrokePaint.strokeWidth = 1.3f * density
        val arcR = keyH * 0.150f
        val arcCx = cx + keyH * 0.030f
        val arcCy = cy - keyH * 0.030f
        canvas.drawArc(
            arcCx - arcR, arcCy - arcR, arcCx + arcR, arcCy + arcR,
            -80f, 95f, false, iconStrokePaint
        )

        labelPaint.color = if (glassMode) colorGlassText else colorText
        labelPaint.textSize = keyH * 0.320f
        canvas.drawText(activeChar, cx - keyH * 0.119f, cy - keyH * 0.098f, labelPaint)

        labelPaint.color = if (glassMode) 0xCC666666.toInt() else 0xFF8C8C8C.toInt()
        labelPaint.textSize = keyH * 0.225f
        canvas.drawText(otherChar, cx + keyH * 0.069f, cy + keyH * 0.144f, labelPaint)
    }

    // ---------- 触摸处理 ----------

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 首指落下：清掉可能残留的旧触点状态，保证每次输入都从干净状态开始
                cancelAllPointers()
                handlePointerDown(event, event.actionIndex)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                handlePointerDown(event, event.actionIndex)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                handlePointerMove(event)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                handlePointerUp(event, event.actionIndex)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelAllPointers()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handlePointerDown(event: MotionEvent, index: Int) {
        val id = event.getPointerId(index)
        val x = event.getX(index)
        val y = event.getY(index)
        val slot = allocateSlot(id)
        if (slot < 0) return
        val key = findKey(x, y)
        ptrIds[slot] = id
        ptrKeys[slot] = key
        ptrDownKeys[slot] = key
        ptrDownX[slot] = x
        ptrDownY[slot] = y
        ptrAnchorX[slot] = x
        ptrConsumed[slot] = false
        ptrSpaceMoved[slot] = false
        // 字母键落下时可进入滑行输入跟踪：连续滑过多个字母键即识别为滑行
        ptrSwipeEligible[slot] = page == PAGE_LETTERS && key != null &&
            key.value.length == 1 && key.value[0] in 'a'..'z'
        ptrSwipeText[slot] = if (ptrSwipeEligible[slot]) StringBuilder().append(key!!.value) else null
        ptrSwipeDist[slot] = 0f
        ptrSwipeLastX[slot] = x
        ptrSwipeLastY[slot] = y
        // 只有按到键的手指才接管高亮/预览；第二根手指落在空白处时不抢走正在按的键
        if (key != null || primarySlot < 0 || ptrIds[primarySlot] < 0) {
            primarySlot = slot
            pressedKey = key
        }
        if (key != null) scheduleKeyHold(slot, key)
        if (slot == primarySlot) startPreviewPop(pressedKey)
        invalidate()
    }

    private fun handlePointerMove(event: MotionEvent) {
        val count = event.pointerCount
        for (pi in 0 until count) {
            val id = event.getPointerId(pi)
            val slot = findSlot(id)
            if (slot < 0) continue
            val x = event.getX(pi)
            val y = event.getY(pi)
            // 热路径：指尖仍在当前键帽内就不必遍历整页键位做命中测试
            val heldKey = ptrKeys[slot]
            val current = if (heldKey != null && heldKey.rect.contains(x, y)) heldKey else findKey(x, y)
            // 退格键左滑删除：按住退格向左滑，每 14dp 删一个字符（组字时删一个拼音字母）
            val downKey = ptrDownKeys[slot]
            if (downKey?.value == KEY_BACKSPACE) {
                val step = 14f * density
                var dx = x - ptrAnchorX[slot]
                if (!ptrConsumed[slot]) {
                    if (dx <= -step) {
                        cancelSlotTimers(slot)
                        ptrConsumed[slot] = true
                        ptrKeys[slot] = downKey
                        if (slot == primarySlot) pressedKey = downKey
                        while (dx <= -step) {
                            onKeyListener?.onKey(KEY_BACKSPACE)
                            ptrAnchorX[slot] -= step
                            dx += step
                        }
                        invalidate()
                        continue
                    } else if (dx < 0f && current !== downKey) {
                        // 已向左滑出退格键但还没到删除步长：保持退格键，不被邻键抢走
                        continue
                    }
                } else {
                    var changed = false
                    while (dx <= -step) {
                        onKeyListener?.onKey(KEY_BACKSPACE)
                        ptrAnchorX[slot] -= step
                        dx += step
                        changed = true
                    }
                    if (changed) invalidate()
                    continue
                }
            }
            // 滑行输入：累计轨迹长度并记录依次划过的字母键；超过阈值后不再当作普通按键
            if (ptrSwipeEligible[slot] && ptrSwipeText[slot] != null) {
                val sdx = x - ptrSwipeLastX[slot]
                val sdy = y - ptrSwipeLastY[slot]
                ptrSwipeDist[slot] += kotlin.math.sqrt(sdx * sdx + sdy * sdy)
                ptrSwipeLastX[slot] = x
                ptrSwipeLastY[slot] = y
                val ch = current?.value
                if (ch != null && ch.length == 1 && ch[0] in 'a'..'z') {
                    val sb = ptrSwipeText[slot]!!
                    if (sb.isEmpty() || sb[sb.length - 1] != ch[0]) sb.append(ch[0])
                }
                if (ptrSwipeDist[slot] >= 42f * density && (ptrSwipeText[slot]?.length ?: 0) >= 2) {
                    if (!ptrConsumed[slot]) {
                        ptrConsumed[slot] = true
                        cancelSlotTimers(slot)
                    }
                    ptrKeys[slot] = current
                    if (slot == primarySlot) pressedKey = current
                    invalidate()
                    continue
                }
            }
            if (current !== ptrKeys[slot]) {
                cancelSlotTimers(slot)
                ptrKeys[slot] = current
                ptrSpaceMoved[slot] = false
                if (current != null && !ptrConsumed[slot]) {
                    // 滑到新键：只更新当前键与长按计时；按下基准保持不动，抬手按位移是否超过 tapSlop 决定
                    ptrAnchorX[slot] = x
                    scheduleKeyHold(slot, current)
                }
                if (slot == primarySlot) {
                    pressedKey = current
                    startPreviewPop(current)
                }
                invalidate()
            } else if (current != null && current.value == KEY_SPACE && !ptrConsumed[slot] &&
                !ptrSpaceMoved[slot] && onCursorMoveListener != null
            ) {
                // 按住空格左右滑动：一格一格移动光标
                val step = 18f * density
                var dx = x - ptrAnchorX[slot]
                var moved = false
                while (dx > step) {
                    onCursorMoveListener?.invoke(1)
                    ptrAnchorX[slot] += step
                    dx -= step
                    moved = true
                }
                while (dx < -step) {
                    onCursorMoveListener?.invoke(-1)
                    ptrAnchorX[slot] -= step
                    dx += step
                    moved = true
                }
                if (moved) {
                    ptrSpaceMoved[slot] = true
                    cancelSlotTimers(slot)
                }
            }
        }
    }

    private fun handlePointerUp(event: MotionEvent, index: Int) {
        val id = event.getPointerId(index)
        val slot = findSlot(id)
        if (slot < 0) return
        val x = event.getX(index)
        val y = event.getY(index)
        cancelSlotTimers(slot)
        val consumed = ptrConsumed[slot]
        val spaceMoved = ptrSpaceMoved[slot]
        val swipeTrace = if (consumed && ptrSwipeEligible[slot]) ptrSwipeText[slot]?.toString() else null
        val downKey = ptrDownKeys[slot]
        val dx = x - ptrDownX[slot]
        val dy = y - ptrDownY[slot]
        val nearDown = dx * dx + dy * dy <= tapSlop * tapSlop
        var toDispatch: Key? = null
        if (!consumed) {
            val chosen = when {
                // 从退格键向左滑（未达到删除步长）：仍按退格处理，避免落到左侧邻键
                downKey != null && downKey.value == KEY_BACKSPACE && dx < 0f -> downKey
                // 指尖位移在容错半径内：始终按最开始的按下键生效，防止快速点击时指腹轻微滚到邻键导致错键/漏键
                downKey != null && nearDown -> downKey
                // 只有滑出容错半径才做整页命中测试（绝大多数点击路径省掉 40 个矩形的遍历）
                else -> findKey(x, y)
            }
            if (chosen != null && !(chosen.value == KEY_SPACE && spaceMoved)) toDispatch = chosen
        }
        clearSlot(slot)
        if (slot == primarySlot) {
            primarySlot = -1
            for (i in MAX_POINTERS - 1 downTo 0) {
                if (ptrIds[i] >= 0 && ptrKeys[i] != null) {
                    primarySlot = i
                    break
                }
            }
            if (primarySlot < 0) {
                for (i in MAX_POINTERS - 1 downTo 0) {
                    if (ptrIds[i] >= 0) {
                        primarySlot = i
                        break
                    }
                }
            }
            pressedKey = if (primarySlot >= 0) ptrKeys[primarySlot] else null
            if (pressedKey != null) startPreviewPop(pressedKey)
        }
        invalidate()
        if (swipeTrace != null && swipeTrace.length >= 3) {
            dispatchSwipe(swipeTrace)
            return
        }
        if (toDispatch != null) dispatchKey(toDispatch)
    }

    /** 滑行抬手：仅在字母区且轨迹足够长、至少划过 3 个不同字母时触发 */
    private fun dispatchSwipe(trace: String) {
        val listener = onSwipeListener ?: return
        listener(trace)
    }

    /** 按键抬起后的分发：Shift / 翻页在内部消化，其余交给 ImeService */
    private fun dispatchKey(key: Key) {
        when (key.value) {
            KEY_SHIFT -> {
                // 单击：一次性大写；320ms 内双击：锁定 Caps
                val now = android.os.SystemClock.uptimeMillis()
                if (lastShiftTap != 0L && now - lastShiftTap < 320L) {
                    capsLocked = !capsLocked
                    shifted = false
                    lastShiftTap = 0L
                } else if (capsLocked) {
                    capsLocked = false
                    shifted = false
                } else {
                    shifted = !shifted
                    lastShiftTap = now
                }
                invalidate()
            }
            KEY_SYM, KEY_NUM -> setPage(PAGE_NUM)
            KEY_SYMBOL -> setPage(PAGE_SYMBOL)
            KEY_LETTERS -> setPage(PAGE_LETTERS)
            else -> {
                var value = key.value
                if (page == PAGE_LETTERS && effectiveShift && key.upperValue != null) {
                    value = key.upperValue
                    if (!capsLocked) {
                        shifted = false
                        autoCaps = false
                    }
                    invalidate()
                }
                onKeyListener?.onKey(value)
            }
        }
    }

    // ---------- 无障碍（TalkBack / Switch Access 虚拟按键） ----------

    private var a11yFocusedId = Int.MIN_VALUE

    private fun keyCount(): Int {
        var n = 0
        for (row in rows) n += row.size
        return n
    }

    private fun keyForVirtualId(id: Int): Key? {
        if (id <= 0) return null
        var n = id - 1
        for (row in rows) {
            for (key in row) {
                if (n == 0) return key
                n--
            }
        }
        return null
    }

    private fun keyLabelForAccessibility(key: Key): String {
        return when (key.value) {
            KEY_SPACE -> if (onLongPressListener != null) "空格，长按打开设置" else "空格"
            KEY_BACKSPACE -> "删除"
            KEY_SHIFT -> if (capsLocked) "大写锁定已开启" else "大写"
            KEY_LANG -> if (chineseMode) "切换英文" else "切换中文"
            KEY_ACTION -> "完成"
            KEY_SYM -> "数字和符号"
            KEY_NUM -> "数字键盘"
            KEY_SYMBOL -> "符号键盘"
            KEY_LETTERS -> "返回字母键盘"
            else -> {
                val base = when {
                    key.label.isNotEmpty() -> key.label
                    else -> key.value
                }
                val extra = key.longSub?.let { "，长按输入$it" } ?: ""
                base + extra
            }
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

    private fun dispatchAccessibilityLongClick(key: Key): Boolean {
        return when {
            key.value == KEY_SPACE && onLongPressListener != null -> { onLongPressListener?.invoke(); true }
            key.longSub != null -> { onKeyListener?.onKey(key.longSub); true }
            else -> false
        }
    }

    private val a11yNodeProvider = object : AccessibilityNodeProvider() {
        override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
            if (virtualViewId == View.NO_ID) {
                val info = AccessibilityNodeInfo.obtain(this@KeyboardView)
                info.packageName = context.packageName
                info.className = KeyboardView::class.java.name
                info.contentDescription = "键盘"
                info.setParent(null)
                for (i in 1..keyCount()) info.addChild(this@KeyboardView, i)
                return info
            }
            val key = keyForVirtualId(virtualViewId) ?: return null
            val info = AccessibilityNodeInfo.obtain()
            info.setSource(this@KeyboardView, virtualViewId)
            info.setParent(this@KeyboardView)
            info.packageName = context.packageName
            info.className = "android.widget.Button"
            val label = keyLabelForAccessibility(key)
            info.contentDescription = label
            info.text = key.label.ifEmpty { null }
            info.isEnabled = true
            info.isClickable = true
            info.isFocusable = true
            info.isSelected = isKeyPressed(key)
            val longClickable = key.longSub != null || (key.value == KEY_SPACE && onLongPressListener != null)
            info.isLongClickable = longClickable
            info.addAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (longClickable) info.addAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            info.isAccessibilityFocused = a11yFocusedId == virtualViewId
            if (a11yFocusedId == virtualViewId) info.addAction(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS)
            else info.addAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            val bounds = Rect()
            key.rect.round(bounds)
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
            val key = keyForVirtualId(virtualViewId) ?: return false
            return when (action) {
                AccessibilityNodeInfo.ACTION_CLICK -> {
                    dispatchKey(key)
                    sendVirtualAccessibilityEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED,
                        keyLabelForAccessibility(key))
                    true
                }
                AccessibilityNodeInfo.ACTION_LONG_CLICK -> {
                    val ok = dispatchAccessibilityLongClick(key)
                    if (ok) sendVirtualAccessibilityEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
                        keyLabelForAccessibility(key))
                    ok
                }
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                    if (a11yFocusedId != virtualViewId) {
                        a11yFocusedId = virtualViewId
                        invalidate()
                        sendVirtualAccessibilityEvent(virtualViewId,
                            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED, keyLabelForAccessibility(key))
                    }
                    true
                }
                AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                    if (a11yFocusedId == virtualViewId) {
                        a11yFocusedId = Int.MIN_VALUE
                        invalidate()
                        sendVirtualAccessibilityEvent(virtualViewId,
                            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED, keyLabelForAccessibility(key))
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

    /**
     * 命中测试：先精确命中键矩形；落在键缝、行缝、左右边距里时，按「最近邻 + 容错半径」归给最近的键，
     * 整块键区没有死区，不再出现按空/边角按不到。
     */
    private fun findKey(x: Float, y: Float): Key? {
        val pageRows = rows
        for (row in pageRows) {
            for (key in row) {
                if (key.rect.contains(x, y)) return key
            }
        }
        val reach = tapSlop
        var best: Key? = null
        var bestD = Float.MAX_VALUE
        for (row in pageRows) {
            for (key in row) {
                val r = key.rect
                if (r.width() <= 0f) continue
                val cx = x.coerceIn(r.left, r.right)
                val cy = y.coerceIn(r.top, r.bottom)
                val dx = x - cx
                val dy = y - cy
                val d = dx * dx + dy * dy
                if (d < bestD) {
                    bestD = d
                    best = key
                }
            }
        }
        return if (bestD <= reach * reach) best else null
    }

    companion object {
        private const val PREVIEW_POP_MS = 80f
        const val KEY_SPACE = " "
        const val KEY_BACKSPACE = "backspace"
        const val KEY_LANG = "lang"
        const val KEY_ACTION = "action"
        const val KEY_NUM_DOT = "numdot"
        const val KEY_SHIFT = "shift"

        /** 内部翻页指令：切到符号页 / 切回字母页（不会传给 ImeService） */
        private const val KEY_SYM = "sym"
        private const val KEY_LETTERS = "letters"
        private const val KEY_NUM = "num"
        private const val KEY_SYMBOL = "symbolpage"
        const val PAGE_LETTERS = 0
        const val PAGE_NUM = 1
        const val PAGE_SYMBOL = 2
        const val PAGE_EMOJI = 3
    }
}
