package com.milanime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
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
 *  - 第 4 行：123(2.02) + ，(1.21) + 空格(4.40/波形图标) + 拼/英(1.21) + 动作键(2.02)
 * 另有九宫格数字页（输入框为纯数字/电话时自动进入，也可由 123 进入）与符号页。
 *
 * 视觉：底板/键帽/按下态/候选文字/分隔线/动作蓝统一取 iOS 27 实测色板（见 [KeyboardPalette]）；
 * 圆角 7.5dp、无渐变无描边无投影；字母 #E9E9E9、角标 #7F7F7F；键高 = 键宽的 1.41 倍。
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

    /**
     * 触点预解码回调（可选）：在字母键 onKey 之前上报落点相对键心的归一化偏移 dx/dy。
     * 仅用于拼音纠错时的邻键偏好，不改变实际输入字母；非字母键不回调。
     */
    var onKeyTouchListener: ((key: String, dx: Float, dy: Float) -> Unit)? = null
    private var pendingTouchDx = Float.NaN
    private var pendingTouchDy = Float.NaN

    /** 长按空格的回调（打开关于页）；为 null 时长按不产生任何效果 */
    var onLongPressListener: (() -> Unit)? = null

    private enum class KeyStyle { LETTER, FUNCTION, SPACE, ACTION }

    /** 键上的特殊图标（Canvas 矢量绘制，不依赖 emoji 字体） */
    private enum class Icon { NONE, SHIFT, BACKSPACE }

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
        val gapBefore: Float = 5.5f,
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

    /** 两侧功能键相对标准键的宽度倍数（参考截图 165px / 104px） */
    private val fnWeight = 1.585f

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
                    gapBefore = if (i == 0) 5.5f else 5.5f,
                )
            } +
            listOf(
                Key(
                    "", KEY_BACKSPACE, fnWeight,
                    style = KeyStyle.FUNCTION, icon = Icon.BACKSPACE, gapBefore = 5.5f,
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

    /** 符号页的底行：ABC + 123 + 空格 + 退格 */
    private fun funcBottomRow(firstLabel: String, firstValue: String): List<Key> = listOf(
        Key(firstLabel, firstValue, fnWeight, style = KeyStyle.FUNCTION, gapBefore = 0f),
        Key("123", KEY_NUM, fnWeight, style = KeyStyle.FUNCTION, gapBefore = 5f),
        Key("空格", KEY_SPACE, 3.2f, style = KeyStyle.SPACE, gapBefore = 5f),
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

    /** 底部功能行：123/ABC + 逗号 + 空格 + 拼/英 + 动作键（两页共用同一套键位比例） */
    private fun buildBottomRow(firstLabel: String, firstValue: String): List<Key> {
        val lang = Key("拼/英", KEY_LANG, LangKeyPolicy.LANG_WEIGHT, style = KeyStyle.FUNCTION, gapBefore = 5.5f)
        val action = Key("完成", KEY_ACTION, 2.02f, style = KeyStyle.ACTION, gapBefore = 5.5f)
        langKeys += lang
        actionKeys += action
        return listOf(
            Key(firstLabel, firstValue, 2.02f, style = KeyStyle.FUNCTION, gapBefore = 0f),
            Key("，", ",", 1.21f, sub = "。", longSub = "。", style = KeyStyle.FUNCTION, gapBefore = 5.5f),
            Key("空格", KEY_SPACE, LangKeyPolicy.SPACE_WEIGHT, style = KeyStyle.SPACE, gapBefore = 5.5f),
            lang,
            action,
        )
    }

    /** 当前页面：字母 26 键 / 九宫格数字 / 符号 */
    private var page = PAGE_LETTERS

    /** 当前页的行集合 */
    private val rows: List<List<Key>>
        get() = when (page) {
            PAGE_NUM -> numRows
            PAGE_SYMBOL -> symRows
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
    /** v0.9.232：退格按住上滑后松手，快速清空光标前文本（由 ImeService 执行，不读内容）。 */
    var onQuickDeleteListener: (() -> Unit)? = null

    /** 是否中文模式（仅用于底部「拼/英」键的显示） */
    private var chineseMode = true

    // ---------- 尺寸（dp） ----------

    private val density = resources.displayMetrics.density
    private val appCtx = context.applicationContext

    /** 键盘高度倍率（设置里可调）与按键放大预览开关 */
    private var heightScale = PreferenceRules.HEIGHT_DEFAULT
    private var previewEnabled = true
    /** v0.9.233：按键即时高亮 + 短涟漪动画（系统关闭动画时只保留静态高亮） */
    private var pressAnimationEnabled = true
    private var systemAnimationsAllowed = true
    /** v0.9.233：字母键上滑输入键顶符号/数字；组字中自动禁用 */
    private var swipeSymbolsEnabled = true
    private var composing = false

    /** 屏幕左右留白：7.8dp（参考图 27px @density3.5） */
    private val sidePad = SIDE_PAD_DP

    /** 键间距：5.5dp（参考截图 18px @density3.25） */
    private val gapDp = GAP_DP

    /** 行间距：竖屏 10.8dp（参考截图 35px @density3.25）；横屏紧凑 5dp */
    private var rowGapDp = ROW_GAP_DP

    /** 键盘顶部留白：竖屏 5dp；横屏紧凑 3dp */
    private var topPadDp = TOP_PAD_DP

    /** 键盘底部留白：v0.9.93 由 19.6dp 降为 13dp（整体键盘矮 6.6dp，键高/键帽比例不变）；横屏 5dp */
    private var bottomPadDp = BOTTOM_PAD_DP

    /** 键帽圆角：8dp（参考截图约 26px @density3.25） */
    private val keyRadiusDp = 8.0f

    /** 玻璃模式的键帽圆角：与实色参考样式统一 8dp */
    private val keyGlassRadiusDp = 8.0f

    /** 键高 / 键宽（参考截图 140px / 104px = 1.346） */
    private val keyAspect = KEY_ASPECT

    // ---------- 配色（取自参考图像素） ----------

    private val colorBg = KeyboardPalette.DARK_PLATTER
    private val colorKey = KeyboardPalette.DARK_KEY_FILL

    // 液态玻璃（iOS 26 Liquid Glass）：高透明、无影、统一材质——字母键/功能键/空格共用
    // 同一层半透明白玻璃（45%），背景光线与色彩直接透上来；无描边、无投影、无渐变；
    // 按下时提亮（光泽捕捉）并跟随手指位置叠加动态高光；圆角统一 6dp。
    // 参考实机截图：键帽是「柔白高光→冷灰蓝底部」的软胶玻璃块，带柔和下方阴影；
    // 仍是半透明材质（字母/功能/空格同一材质），背景色彩能透出，圆角统一 6dp。
    private val colorKeyGlass = (0xEB shl 24) or (KeyboardPalette.LIGHT_KEY_FILL and 0x00FFFFFF)        // 键帽基色（渐变在 drawGlassBody 内烘焙）
    private val colorKeyGlassFn = colorKeyGlass           // 与字母键同一材质
    private val colorKeyGlassSpace = colorKeyGlass        // 与字母键同一材质
    private val colorAction = KeyboardPalette.DARK_ACTION_BLUE   // 动作键（发送）蓝，深色截图实测 #5789DA
    private val colorActionGlass = (0xE0 shl 24) or (KeyboardPalette.SYSTEM_ACTION_BLUE and 0x00FFFFFF)     // 动作键蓝玻璃（渐变在 drawGlassBody 内）
    private val colorKeyGlassSolid = (0xE3 shl 24) or (KeyboardPalette.SYSTEM_ACTION_BLUE and 0x00FFFFFF)   // Shift 打开时蓝玻璃
    private val colorGlassText = KeyboardPalette.LIGHT_CANDIDATE_TEXT       // 玻璃上的主文字：纯中性近黑（参考图 #151515）
    private val colorSubGlass = 0xFF959595.toInt()        // 玻璃上的键顶角标：参考图实测中性灰
    /** 右下角动作键是否可用（仅 SEND 在输入框为空时禁用） */
    private var actionEnabled = true

    /** true = 整块面板透明（窗口在做背景模糊），键帽用半透明版本 */
    private var glassMode = false
    /** 当前深浅色主题：透明玻璃模式下深色走半透明暗玻璃键帽/白字，浅色走白玻璃/深字 */
    private var darkTheme = false
    private val colorText = KeyboardPalette.DARK_CANDIDATE_TEXT
    private val colorSub = 0xFFB8BABC.toInt()
    private val colorOnKeyDark = 0xFF141414.toInt()

    // ---------- 画笔 ----------

    private val bgPaint = Paint().apply { color = colorBg }
    private val previewBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val previewTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    // v0.9.236：按下只保留短涟漪，不再叠灰色按压底色（Canvas 键帽实现，不改 baked layer）
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressedClipPath = Path()
    private val commaMenuPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val commaMenuSelectedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val commaMenuTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val commaMenuSelectedTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val pressAnimRunnable = Runnable { invalidatePressedRippleAreas() }

    // ---- Liquid Glass 光照层（软件位图缓存：每颗键的投影/玻璃体/镜面边缘/斜向光泽/高光斑一次烘焙） ----
    private var glassLayer: Bitmap? = null
    private var layerFailureLogged = false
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
    private var baseSigAuto = false
    // 玻璃层缓存签名（用基础字段比较，避免 onDraw 每帧拼接字符串产生分配）
    private var glassSigW = -1
    private var glassSigH = -1
    private var glassSigPage = -1
    private var glassSigShift = false
    private var glassSigCaps = false
    private var glassSigAuto = false
    private var glassSigChinese = false
    private var glassSigDark = false
    /** 动作键（发送/换行）不烘焙进玻璃层：文字和可用态每次组字开始/结束都会变，改为按脏区动态绘制，避免整键盘重烘焙 */
    /** 玻璃透明度档位 0..1（与设置里的面板透明度联动）：决定键帽白色 alpha */
    private var glassOpacity = 0.5f
    /** 深色实色底图的透明度缓存签名（0..1，随「背景不透明度」滑杆变化） */
    private var baseSigOpacity = -1f
    private val glassShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassDetailPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** v0.9.277：交互式玻璃高光（跟随触点，只在按下时绘制；零 shader 重建） */
    private val touchGlow = GlassTouchGlow()
    /** 键帽顶光 shader 缓存（按键矩形上下沿 + 颜色复用）：静态烘焙与动作键动态绘制都零分配 */
    private val glassSheenShaders = ArrayList<GlassSheenEntry>()
    private val glassShadowFilter: BlurMaskFilter by lazy {
        BlurMaskFilter(2.2f * density, BlurMaskFilter.Blur.NORMAL)
    }
    /** 浅色玻璃键投影更轻更窄（v0.9.275）：浅底上 6% 黑 + 2.2dp 会把键缝染成灰带，参考图键缝是干净的 */
    private val glassShadowFilterLight: BlurMaskFilter by lazy {
        BlurMaskFilter(1.6f * density, BlurMaskFilter.Blur.NORMAL)
    }
    private class GlassSheenEntry(val top: Float, val bottom: Float, val color: Int, val shader: Shader)
    private val glassSrcAtop = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
    private val glassClip = Path()
    /** 激活态描边复用矩形（零分配） */
    private val strokeRect = RectF()
    private val iconPath = Path()
    private val glassTmp = RectF()
    private val glassRect = RectF()

    // 局部重绘缓冲：按下/抬起/滑键只 invalidate 涉及按键的小矩形（含放大气泡覆盖区），
    // 热路径不整键面刷新；RectF 为成员复用，触摸事件里不产生新对象。
    private val dirtyRect = RectF()
    private val commaMenuTmpRect = RectF()
    private val commaMenuCellRect = RectF()
    // v0.9.131：字母/退格抬起后先记住待清理的旧按键区域，等候选栏异步快照落到主线程时一起 invalidate；
    // 若下一帧前快照还没到，用 postOnAnimation 兜底清高亮，最多只多等一帧，不会出现按键粘住。
    private val pendingReleaseRect = RectF()
    private var pendingReleaseClear = false
    private val pendingReleaseRunnable = Runnable {
        if (pendingReleaseClear) {
            pendingReleaseClear = false
            invalidatePendingRect()
        }
    }
    // v0.9.122：onDraw 与 Canvas.getClipBounds 求交，局部脏区时跳过无关键与静态层整图拷贝。
    private val clipBounds = Rect()
    private val layerSrcRect = Rect()
    private val layerDstRect = Rect()

    /** 当前按键是否应显示按下放大气泡：非数字九宫格页的字母样式键显示。 */
    private fun shouldShowPreview(key: Key): Boolean =
        KeyPreviewPolicy.shouldShow(previewEnabled, key.style == KeyStyle.LETTER, key.label.isNotEmpty(), page)

    /** 把按键矩形（及其字母键放大气泡/逗号长按浮层可能覆盖的上方区域）并入脏矩形 r */
    private fun unionKeyArea(r: RectF, key: Key?) {
        if (key == null || key.rect.width() <= 0f) return
        r.union(key.rect)
        if (CommaLongPressPolicy.isCommaKey(key.value)) {
            commaMenuBounds(key, commaMenuTmpRect)
            r.union(commaMenuTmpRect)
        }
        if (!shouldShowPreview(key)) return
        val keyH = key.rect.height()
        val w = maxOf(key.rect.width() * 1.12f, 48f * density)
        val h = keyH * 1.16f
        var top = key.rect.top - h - 6f * density
        if (top < 2f * density) top = key.rect.top + 2f * density
        val cx = key.rect.centerX().coerceIn(w / 2f + 4f * density, width - w / 2f - 4f * density)
        r.union(cx - w / 2f, top, cx + w / 2f, top + h)
    }

    /** 逗号长按常用标点浮层的几何：水平排在逗号键上方，默认宽度足够放 6 个标点 */
    private fun commaMenuBounds(key: Key, out: RectF) {
        val cellW = 30f * density
        val w = cellW * CommaLongPressPolicy.OPTIONS.size + 10f * density
        val h = 38f * density
        val cx = key.rect.centerX().coerceIn(w / 2f + 4f * density, (width - w / 2f - 4f * density).coerceAtLeast(w / 2f + 4f * density))
        var top = key.rect.top - h - 6f * density
        if (top < 2f * density) top = key.rect.top + 2f * density
        out.set(cx - w / 2f, top, cx + w / 2f, top + h)
    }

    /** 只刷新给定按键（含气泡）所在区域；两个键都为 null 时回退整屏刷新 */
    private fun invalidateKeyArea(a: Key?, b: Key? = null) {
        if (a == null && b == null) {
            cancelPendingReleaseClear()
            invalidate()
            return
        }
        val r = dirtyRect
        r.set(0f, 0f, 0f, 0f)
        unionKeyArea(r, a)
        unionKeyArea(r, b)
        val pad = 2f * density
        r.left = (r.left - pad).coerceAtLeast(0f)
        r.top = (r.top - pad).coerceAtLeast(0f)
        r.right = (r.right + pad).coerceAtMost(width.toFloat())
        r.bottom = (r.bottom + pad).coerceAtMost(height.toFloat())
        // 新的按键/滑动重绘会重画旧按键区域，顺手带上尚未兑现的抬起清理区域，避免残留高亮
        if (pendingReleaseClear) {
            pendingReleaseClear = false
            removeCallbacks(pendingReleaseRunnable)
            r.union(pendingReleaseRect)
        }
        invalidateArea(r)
    }

    private fun invalidateArea(r: RectF) {
        if (r.right <= r.left || r.bottom <= r.top) return
        invalidate(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt())
    }

    /** 抬起后推迟清高亮：记录按键区域，等 NativeInputView.setState 回调；下一帧仍未等到则兜底刷新 */
    private fun schedulePendingReleaseClear(a: Key?, b: Key?) {
        val r = pendingReleaseRect
        r.set(0f, 0f, 0f, 0f)
        unionKeyArea(r, a)
        unionKeyArea(r, b)
        val pad = 2f * density
        r.left = (r.left - pad).coerceAtLeast(0f)
        r.top = (r.top - pad).coerceAtLeast(0f)
        r.right = (r.right + pad).coerceAtMost(width.toFloat())
        r.bottom = (r.bottom + pad).coerceAtMost(height.toFloat())
        if (r.right <= r.left || r.bottom <= r.top) return
        pendingReleaseClear = true
        removeCallbacks(pendingReleaseRunnable)
        postOnAnimation(pendingReleaseRunnable)
    }

    private fun invalidatePendingRect() {
        val r = pendingReleaseRect
        if (r.right > r.left && r.bottom > r.top) invalidateArea(r)
    }

    private fun cancelPendingReleaseClear() {
        if (!pendingReleaseClear) return
        pendingReleaseClear = false
        removeCallbacks(pendingReleaseRunnable)
    }

    /**
     * 候选状态已更新（NativeInputView.setState 同步调用）：若本帧还挂着上一次字母抬起的清理，
     * 立刻 invalidate 旧按键区域，让“高亮/气泡消失”和“候选/拼音更新”落在同一帧。
     */
    fun onCandidateStateUpdated() {
        if (!pendingReleaseClear) return
        pendingReleaseClear = false
        removeCallbacks(pendingReleaseRunnable)
        invalidatePendingRect()
    }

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
    /** v0.9.277：每指当前坐标（交互式高光跟随触点用；热路径只写不分配） */
    private val ptrX = FloatArray(MAX_POINTERS)
    private val ptrY = FloatArray(MAX_POINTERS)
    private val ptrAnchorX = FloatArray(MAX_POINTERS)
    private val ptrConsumed = BooleanArray(MAX_POINTERS)
    private val ptrSpaceMoved = BooleanArray(MAX_POINTERS)
    private val ptrBackspaceQuick = BooleanArray(MAX_POINTERS)
    /** v0.9.233：上滑命中键顶符号（抬手时输出 longSub） */
    private val ptrSwipeSymbol = BooleanArray(MAX_POINTERS)
    /** v0.9.233：逗号长按标点浮层状态；菜单打开时按水平位移切换选中项 */
    private val ptrCommaMenu = BooleanArray(MAX_POINTERS)
    private val ptrCommaIndex = IntArray(MAX_POINTERS)
    /** 每根手指按下时刻（uptimeMillis），用于按下涟漪进度；0 表示静态高亮不跑动画 */
    private val ptrPressStart = LongArray(MAX_POINTERS)
    /** 最近落下/滑动的那根手指的槽位：用于按键放大预览与弹簧提亮 */
    private var primarySlot = -1
    // 最近按下手指的当前键（绘制高亮和预览用）
    private var pressedKey: Key? = null
    // 抬手容错半径：在键内按下、抬起时指尖滑出边缘一点或落进键缝死区，仍算按到这个键
    private val tapSlop = 16f * density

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
                }
                invalidateKeyArea(key)
                onLongPressListener?.invoke()
            }
            CommaLongPressPolicy.isCommaKey(key.value) -> {
                // v0.9.233：长按逗号不立即上屏，而是打开常用标点浮层，默认「。」，右滑切换后松手上屏
                ptrConsumed[slot] = true
                ptrCommaMenu[slot] = true
                ptrCommaIndex[slot] = 0
                ptrKeys[slot] = key
                if (slot == primarySlot) pressedKey = key
                invalidateKeyArea(key)
            }
            key.longSub != null -> {
                // 长按字母出键顶的符号/数字
                ptrConsumed[slot] = true
                onKeyListener?.onKey(key.longSub)
                invalidateKeyArea(key)
            }
        }
    }

    private fun onBackspaceRepeatSlot(slot: Int) {
        if (ptrIds[slot] < 0 || ptrKeys[slot]?.value != KEY_BACKSPACE) return
        // 标记已长按：抬手时不再重复上报，修掉「松手多删一个字」
        ptrConsumed[slot] = true
        onKeyListener?.onKey(KEY_BACKSPACE)
        // v0.9.232：8×70ms → 12×45ms → 每 30ms 三段加速
        val delay = BackspacePolicy.repeatDelayMs(ptrRepeatCount[slot]++)
        postDelayed(repeatRunnables[slot], delay)
    }

    private fun scheduleKeyHold(slot: Int, key: Key) {
        cancelSlotTimers(slot)
        if (ptrIds[slot] < 0 || ptrConsumed[slot]) return
        when {
            key.value == KEY_SPACE && onLongPressListener != null ->
                postDelayed(longPressRunnables[slot], longPressDelay)
            key.value == KEY_BACKSPACE -> postDelayed(repeatRunnables[slot], BackspacePolicy.HOLD_DELAY_MS)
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
        ptrBackspaceQuick[slot] = false
        ptrSwipeSymbol[slot] = false
        ptrCommaMenu[slot] = false
        ptrCommaIndex[slot] = 0
        ptrPressStart[slot] = 0L
        ptrRepeatCount[slot] = 0
        ptrX[slot] = 0f
        ptrY[slot] = 0f
    }

    private fun cancelAllPointers() {
        var any = pressedKey != null
        for (i in 0 until MAX_POINTERS) {
            if (ptrIds[i] >= 0) any = true
            clearSlot(i)
        }
        primarySlot = -1
        pressedKey = null
        removeCallbacks(pressAnimRunnable)
        cancelPendingReleaseClear()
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
        if (pressedKey != null) any = true
        pressedKey = null
        removeCallbacks(pressAnimRunnable)
        cancelPendingReleaseClear()
        if (any) invalidate()
    }

    override fun onDetachedFromWindow() {
        cancelPendingInput()
        // 输入视图销毁时回收玻璃层整键盘位图，避免残留数 MB 显存/内存
        glassLayer?.let { if (!it.isRecycled) it.recycle() }
        glassLayer = null
        baseLayer?.let { if (!it.isRecycled) it.recycle() }
        baseLayer = null
        // 释放噪点/高光着色器引用，让其缓存位图随 GC 回收
        baseSigW = -1
        glassSigW = -1
        glassSigH = -1
        glassSigPage = -1
        super.onDetachedFromWindow()
    }

    init {
        isClickable = true
        setBackgroundColor(colorBg)
        // 明确关闭系统按键音与触感反馈：本输入法不发声、不震动
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
    }

    // ---------- 对外状态 API ----------

    /** 读取偏好（键盘高度、按键预览、按压动画、上滑符号），在创建与每次弹出键盘时调用 */
    fun applyPrefs() {
        val newScale = Prefs.heightScale(appCtx)
        val newPreview = Prefs.keyPreview(appCtx)
        val newPressAnim = Prefs.keyPressAnimation(appCtx)
        val newSwipeSymbols = Prefs.swipeSymbols(appCtx)
        val allowed = readSystemAnimationsAllowed()
        // 每次弹出键盘都会调用：参数没变就不触发整键盘重新测量/重绘，加快键盘弹出
        if (newScale == heightScale && newPreview == previewEnabled &&
            newPressAnim == pressAnimationEnabled && newSwipeSymbols == swipeSymbolsEnabled &&
            allowed == systemAnimationsAllowed) return
        heightScale = newScale
        previewEnabled = newPreview
        pressAnimationEnabled = newPressAnim
        swipeSymbolsEnabled = newSwipeSymbols
        systemAnimationsAllowed = allowed
        requestLayout()
        invalidate()
    }

    /** 系统 Animator Duration Scale 为 0 时不跑逐帧动画（Canvas 自绘不会自动跟随系统） */
    private fun readSystemAnimationsAllowed(): Boolean = try {
        KeyPressAnimationPolicy.animationsAllowed(
            android.provider.Settings.Global.getFloat(
                appCtx.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        )
    } catch (_: Throwable) {
        true
    }

    /** v0.9.233：候选栏状态变化时同步“是否正在组字”，组字中禁用字母上滑符号避免误触 */
    fun setComposing(on: Boolean) {
        if (composing == on) return
        composing = on
    }

    /** v0.9.233：上滑符号开关（立即生效，无需重建视图） */
    fun setSwipeSymbolsEnabled(on: Boolean) {
        swipeSymbolsEnabled = on
    }

    /** 切换页面：0 字母 / 1 九宫格数字 / 2 符号 */
    fun setPage(p: Int) {
        if (page == p) return
        page = p
        shifted = false
        capsLocked = false
        // 符号页与字母页行数/键宽不同，换页后需要重新测量
        requestLayout()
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
        // 玻璃模式：文字直接压在玻璃键帽上，不需要投影
        letterPaint.setShadowLayer(0f, 0f, 0f, 0)
        labelPaint.setShadowLayer(0f, 0f, 0f, 0)
        subPaint.setShadowLayer(0f, 0f, 0f, 0)
        subPaint.color = when {
            on && darkTheme -> KeyboardPalette.DARK_GLASS_SUB_TEXT
            on -> KeyboardPalette.LIGHT_GLASS_SUB_TEXT
            else -> colorSub
        }
        invalidateGlassCaches()
        invalidate()
    }

    /** 切换深/浅色主题（透明磨砂模式下由 ImeAppearanceController 同步） */
    fun setDarkTheme(dark: Boolean) {
        if (darkTheme == dark) return
        darkTheme = dark
        subPaint.color = when {
            glassMode && darkTheme -> KeyboardPalette.DARK_GLASS_SUB_TEXT
            glassMode -> KeyboardPalette.LIGHT_GLASS_SUB_TEXT
            else -> colorSub
        }
        invalidateGlassCaches()
        invalidate()
    }

    private fun invalidateGlassCaches() {
        glassLayer?.let { if (!it.isRecycled) it.recycle() }
        glassLayer = null
        glassSigW = -1
        glassSigH = -1
        glassSigPage = -1
        glassSigDark = !darkTheme
        glassSheenShaders.clear()
    }

    /** 透明键帽圆角：浅色玻璃维持 6dp，深色透明磨砂对齐参考截图的 7.5dp（与实色键一致） */
    private fun currentKeyRadiusDp(): Float =
        if (glassMode && !darkTheme) keyGlassRadiusDp else keyRadiusDp

    /** 同步设置里的透明度档位（0..100 → 0..1）：浅色玻璃键帽色为固定常量，此值只驱动实色键盘底图缓存 */
    fun setGlassOpacity(opacityPercent: Int) {
        val v = (opacityPercent / 100f).coerceIn(0f, 1f)
        if (v == glassOpacity) return
        glassOpacity = v
        baseSigOpacity = -1f // 深色实色键盘键帽也随不透明度滑杆变化，需重烘焙底图
        invalidate()
    }

    fun setChineseMode(chinese: Boolean) {
        if (chineseMode == chinese) return
        chineseMode = chinese
        // 切换中/英时清掉 Shift/Caps 残留，避免英文/中文模式带着上一次的临时大写或锁定状态；
        // 英文句首自动大写由 ImeService.updateAutoCaps 随后按当前输入框同步。
        shifted = false
        capsLocked = false
        lastShiftTap = 0L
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
            invalidateActionKeys()
        }
    }

    /** 同步动作键可用状态（发送键在空输入框呈灰色禁用态） */
    fun setActionEnabled(enabled: Boolean) {
        if (actionEnabled == enabled) return
        actionEnabled = enabled
        invalidateActionKeys()
    }

    /** 动作键状态/文字变化只刷新动作键所在小矩形；玻璃层里它不参与烘焙，无需整键盘重绘 */
    private fun invalidateActionKeys() {
        if (!KeyboardPagePolicy.showsActionKey(page)) return
        var any = false
        for (k in actionKeys) {
            if (k.rect.width() > 0f) {
                invalidateKeyArea(k)
                any = true
            }
        }
        if (!any) invalidate()
    }

    // ---------- 测量与布局 ----------

    /** 由宽度反推键宽与键高：键高 = 键宽 × 1.4118，与参考图一致 */
    /** 横屏时按屏幕高度约束键盘总面板（含候选栏）占比，避免键高随屏幕宽度拉满整屏。 */
    private fun syncOrientationMetrics() {
        val dm = resources.displayMetrics
        val landscape = dm.widthPixels > dm.heightPixels
        rowGapDp = if (landscape) LANDSCAPE_ROW_GAP_DP else ROW_GAP_DP
        topPadDp = if (landscape) LANDSCAPE_TOP_PAD_DP else TOP_PAD_DP
        bottomPadDp = if (landscape) LANDSCAPE_BOTTOM_PAD_DP else BOTTOM_PAD_DP
    }

    private fun landscapeKeyboardCapPx(): Float {
        val dm = resources.displayMetrics
        if (dm.widthPixels <= dm.heightPixels) return Float.MAX_VALUE
        return landscapeKeyboardMaxHeightPx(dm.heightPixels.toFloat(), density)
    }

    private fun currentKeyboardHeightPx(widthPx: Float, rows: Int): Float =
        keyboardHeightPx(
            widthPx = widthPx,
            density = density,
            heightScale = heightScale,
            rows = rows,
            maxHeightPx = landscapeKeyboardCapPx(),
            topPadDp = topPadDp,
            bottomPadDp = bottomPadDp,
            rowGapDp = rowGapDp,
        )

    private fun keyMetrics(w: Float): Pair<Float, Float> {
        val n = rows.size.coerceAtLeast(4)
        val cap = landscapeKeyboardCapPx()
        val fixed = (topPadDp + bottomPadDp + rowGapDp * (n - 1)) * density
        val maxKeyH = if (cap == Float.MAX_VALUE) Float.MAX_VALUE else ((cap - fixed) / n).coerceAtLeast(0f)
        val portrait = keyMetricsFor(w, density, heightScale)
        if (maxKeyH == Float.MAX_VALUE) return portrait
        return keyMetricsFor(w, density, heightScale, maxKeyH)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        syncOrientationMetrics()
        val width = MeasureSpec.getSize(widthMeasureSpec)
        // 按当前页实际行数算高（字母 4 行、数字/符号 4 行），不能写死行高否则末行被裁
        val n = rows.size.coerceAtLeast(4)
        val desired = currentKeyboardHeightPx(width.toFloat(), n).toInt()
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
        syncOrientationMetrics()
        val (unitW, keyH) = keyMetrics(w)
        val usableW = w - sidePad * 2f * density
        // v0.9.86 数字页：1-9 三列等宽网格；0 与 8 同格（同宽高同 x），删除与 9 同格，
        // ABC/符号并排占第 1 列底行做紧凑小键（符号更小），不再四键挤一行。
        if (page == PAGE_NUM) {
            layoutNumericKeys(w, keyH)
            return
        }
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

    /** 数字页按 NumericKeypadPolicy 的 3 列网格落位（纯策略与单测共享同一套几何） */
    private fun layoutNumericKeys(w: Float, keyH: Float) {
        val nl = NumericKeypadPolicy.layout(
            widthPx = w,
            density = density,
            keyH = keyH,
            sidePadDp = sidePad,
            topPadDp = topPadDp,
            rowGapDp = rowGapDp,
            colGapDp = 6f,
        )
        fun RectF.setTo(b: NumericKeypadPolicy.Box) = set(b.left, b.top, b.right, b.bottom)
        numRows.forEach { row ->
            row.forEach { key ->
                when {
                    key.value.length == 1 && key.value[0] in '1'..'9' -> {
                        val idx = key.value[0] - '1'
                        key.rect.setTo(nl.digits[idx])
                    }
                    key.value == "0" -> key.rect.setTo(nl.zero)
                    key.value == KEY_BACKSPACE -> key.rect.setTo(nl.backspace)
                    key.value == KEY_LETTERS -> key.rect.setTo(nl.abc)
                    key.value == KEY_SYMBOL -> key.rect.setTo(nl.symbol)
                }
            }
        }
    }

    // ---------- 绘制 ----------

    override fun onDraw(canvas: Canvas) {
        val clip = clipBounds
        canvas.getClipBounds(clip)
        if (!DrawCullingPolicy.isValidClip(clip.left, clip.top, clip.right, clip.bottom)) return
        // 液态玻璃模式下面板底色是全透明的，跳过整块空底色绘制（少一条无意义的混合绘制指令）
        if ((bgPaint.color ushr 24) != 0) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        if (glassMode) {
            // 静态玻璃层已烘焙字母/Shift/中英等稳定键；动作键（发送/换行）的文字与可用态会随
            // 组字开始/结束变化，不参与烘焙，按当前脏区动态补画，避免每次组字切换整键盘重烘焙。
            ensureGlassLayer()?.let { drawLayerClipped(canvas, it, clip) }
            // 动作键只属于字母主键盘底行；数字/符号页没有它的槽位，不能把残留矩形叠画在退格键上。
            if (KeyboardPagePolicy.showsActionKey(page)) {
                for (i in actionKeys.indices) {
                    val key = actionKeys[i]
                    if (key.rect.width() > 0f && intersectsClip(key.rect, clip)) drawKey(canvas, key, staticBake = true)
                }
            }
            // v0.9.236：静态键帽不改色，按下反馈只叠画短涟漪，不再出现灰色底色。
        } else {
            val base = ensureBaseLayer()
            if (base != null) {
                // 静态键帽/文字直接复用底图；按下反馈由 drawPressedFeedback 叠画在脏区内。
                drawLayerClipped(canvas, base, clip)
            } else {
                rows.forEach { row -> row.forEach { key ->
                    if (key.rect.width() > 0f && intersectsClip(key.rect, clip)) drawKey(canvas, key)
                } }
            }
        }
        drawPressedFeedback(canvas, clip)
        if (commaMenuActiveSlot() >= 0) drawCommaMenu(canvas) else drawPressedPreview(canvas)
    }

    private fun intersectsClip(rect: RectF, clip: Rect): Boolean = DrawCullingPolicy.intersects(
        rect.left, rect.top, rect.right, rect.bottom,
        clip.left, clip.top, clip.right, clip.bottom
    )

    /** 静态键面层只拷贝当前脏区对应的源/目标矩形，避免局部重绘时触发整张 Bitmap 采样。 */
    private fun drawLayerClipped(canvas: Canvas, layer: Bitmap, clip: Rect) {
        val l = clip.left.coerceIn(0, width)
        val t = clip.top.coerceIn(0, height)
        val r = clip.right.coerceIn(0, width)
        val b = clip.bottom.coerceIn(0, height)
        if (r <= l || b <= t) return
        if (l == 0 && t == 0 && r == width && b == height) {
            canvas.drawBitmap(layer, 0f, 0f, null)
            return
        }
        layerSrcRect.set(l, t, r, b)
        layerDstRect.set(l, t, r, b)
        canvas.drawBitmap(layer, layerSrcRect, layerDstRect, null)
    }

    /** 实色键盘静态底图：尺寸/页面/Shift/Caps/动作键/配色变化才重烘焙，普通按键不重画整键盘 */
    private fun ensureBaseLayer(): Bitmap? {
        if (glassMode || width <= 0 || height <= 0) return null
        val cached = baseLayer
        val same = cached != null && !cached.isRecycled &&
            baseSigW == width && baseSigH == height && baseSigPage == page &&
            baseSigBg == bgPaint.color && baseSigShift == effectiveShift &&
            baseSigCaps == capsLocked && baseSigAction == actionEnabled &&
            baseSigChinese == chineseMode && baseSigAuto == autoCaps &&
            baseSigOpacity == glassOpacity
        if (same) return cached
        if (glassSigW != width || glassSigH != height) glassSheenShaders.clear()
        val bmp = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            // 旧位图可能已 recycled 或尺寸/状态已过期，不能回退返回它，否则 drawBitmap 会崩溃
            if (cached != null && !cached.isRecycled) cached.recycle()
            baseLayer = null
            if (!layerFailureLogged) {
                layerFailureLogged = true
                Log.w("milanime", "键盘基础层位图分配失败（${width}x${height}），跳过该层绘制", t)
            }
            return null
        }
        layerFailureLogged = false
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
        baseSigAuto = autoCaps
        baseSigOpacity = glassOpacity
        return bmp
    }

    /** 当前是否有手指打开逗号长按标点浮层；返回对应槽位，没有则 -1 */
    private fun commaMenuActiveSlot(): Int {
        for (i in 0 until MAX_POINTERS) {
            if (ptrIds[i] >= 0 && ptrCommaMenu[i]) return i
        }
        return -1
    }

    /**
     * v0.9.236：所有按下的按键不再叠灰色按压底色，仅在按住前 140ms 画一次中心扩散涟漪
     * （多指各自独立，只重绘按键脏区）；系统关闭动画或设置关闭时不画任何底色。
     */
    private fun drawPressedFeedback(canvas: Canvas, clip: Rect) {
        val now = android.os.SystemClock.uptimeMillis()
        val radius = currentKeyRadiusDp() * density
        var animating = false
        for (row in rows) {
            for (key in row) {
                val r = key.rect
                if (r.width() <= 0f || !isKeyPressed(key) || !intersectsClip(r, clip)) continue
                var start = 0L
                var touchX = Float.NaN
                var touchY = Float.NaN
                for (i in 0 until MAX_POINTERS) {
                    if (ptrIds[i] >= 0 && ptrKeys[i] === key) {
                        val s = ptrPressStart[i]
                        if (s > 0L && (start == 0L || s < start)) start = s
                        touchX = ptrX[i]
                        touchY = ptrY[i]
                    }
                }
                // v0.9.277：交互式玻璃高光跟随触点，裁剪在键帽圆角内；与按压动画开关无关
                val drawGlow = glassMode && !touchX.isNaN()
                val progress = if (start > 0L && pressAnimationEnabled && systemAnimationsAllowed) {
                    KeyPressAnimationPolicy.progress(start, now)
                } else {
                    1f
                }
                val drawRipple = start > 0L && pressAnimationEnabled && systemAnimationsAllowed &&
                    progress < 1f
                if (!drawRipple && !drawGlow) continue
                canvas.save()
                pressedClipPath.reset()
                pressedClipPath.addRoundRect(r, radius, radius, Path.Direction.CW)
                canvas.clipPath(pressedClipPath)
                if (drawGlow) {
                    touchGlow.draw(
                        canvas, touchX, touchY,
                        GlassTouchGlowPolicy.radiusPx(density),
                        GlassTouchGlowPolicy.alpha(darkTheme),
                    )
                }
                if (drawRipple) {
                    animating = true
                    ripplePaint.color = KeyPressAnimationPolicy.rippleColor(progress, glassMode)
                    val rippleRadius = KeyPressAnimationPolicy.rippleRadius(r.width(), r.height(), progress)
                    canvas.drawCircle(r.centerX(), r.centerY(), rippleRadius, ripplePaint)
                }
                canvas.restore()
            }
        }
        if (animating) postOnAnimation(pressAnimRunnable)
    }

    /** 涟漪动画每帧只重绘仍在按下的按键脏区，避免整键盘刷新 */
    private fun invalidatePressedRippleAreas() {
        for (i in 0 until MAX_POINTERS) {
            val key = ptrKeys[i]
            if (ptrIds[i] >= 0 && key != null) invalidateKeyArea(key)
        }
    }

    /** v0.9.233：逗号长按标点浮层（默认「。」，手指右滑切换，松手上屏） */
    private fun drawCommaMenu(canvas: Canvas) {
        val slot = commaMenuActiveSlot()
        if (slot < 0) return
        val key = ptrKeys[slot] ?: ptrDownKeys[slot] ?: return
        commaMenuBounds(key, commaMenuTmpRect)
        val menu = commaMenuTmpRect
        val radius = 10f * density
        val darkGlass = glassMode && darkTheme
        commaMenuPaint.color = when {
            darkGlass -> 0xF21B1D20.toInt()
            glassMode -> 0xF2FFFFFF.toInt()
            else -> 0xFF3A3A3A.toInt()
        }
        canvas.drawRoundRect(menu, radius, radius, commaMenuPaint)
        val pad = 5f * density
        val cellW = (menu.width() - pad * 2f) / CommaLongPressPolicy.OPTIONS.size
        val selected = ptrCommaIndex[slot].coerceIn(0, CommaLongPressPolicy.OPTIONS.lastIndex)
        val textSize = minOf(key.rect.height() * 0.46f, 22f * density).coerceAtLeast(12f * density)
        val normalText = when {
            darkGlass -> 0xFFECECEC.toInt()
            glassMode -> colorGlassText
            else -> 0xFFECECEC.toInt()
        }
        val selectedBg = when {
            darkGlass -> 0x4D5789DA
            glassMode -> 0xFFDCE8FF.toInt()
            else -> 0xFF4A6585.toInt()
        }
        val selectedText = when {
            darkGlass -> 0xFFFFFFFF.toInt()
            glassMode -> 0xFF10284A.toInt()
            else -> 0xFF10284A.toInt()
        }
        commaMenuTextPaint.textSize = textSize
        commaMenuTextPaint.color = normalText
        commaMenuSelectedTextPaint.textSize = textSize
        commaMenuSelectedTextPaint.color = selectedText
        val cellH = menu.height() - pad * 2f
        val baseline = menu.centerY() - (commaMenuTextPaint.descent() + commaMenuTextPaint.ascent()) / 2f
        for (i in CommaLongPressPolicy.OPTIONS.indices) {
            val left = menu.left + pad + i * cellW
            val right = left + cellW
            if (i == selected) {
                commaMenuSelectedPaint.color = selectedBg
                commaMenuCellRect.set(left + 2f * density, menu.top + pad, right - 2f * density, menu.top + pad + cellH)
                canvas.drawRoundRect(commaMenuCellRect, 7f * density, 7f * density, commaMenuSelectedPaint)
            }
            val paint = if (i == selected) commaMenuSelectedTextPaint else commaMenuTextPaint
            canvas.drawText(CommaLongPressPolicy.OPTIONS[i], (left + right) / 2f, baseline, paint)
        }
    }

    /**
     * 按下按键时的放大预览（浮在键上方的小圆角气泡，可在设置里关闭）。
     * v0.9.130：按键预览直接按成品尺寸出现，不再逐帧做 80ms 缩放/位移动画——
     * 常规点按 30~50ms 内肉眼几乎看不到那几帧缩放，却会在每次按键都额外拉起 3~6 帧
     * 120Hz 重绘，把 RenderThread/GPU 管线顶满并抬高尾帧；改成静态气泡后按键帧只保留
     * 「按下高亮 + 气泡」和「抬手高亮消失 + 候选更新」两帧，跟手且不再自己制造排队。
     */
    private fun drawPressedPreview(canvas: Canvas) {
        val pk = pressedKey ?: return
        if (!shouldShowPreview(pk)) return
        if (primarySlot >= 0 && ptrConsumed[primarySlot]) return
        if (pk.label.isEmpty()) return
        val rect = pk.rect
        val keyH = rect.height()
        val w = maxOf(rect.width() * 1.12f, 48f * density)
        val h = keyH * 1.16f
        val cx = rect.centerX().coerceIn(w / 2f + 4f * density, width - w / 2f - 4f * density)
        var top = rect.top - h - 6f * density
        if (top < 2f * density) top = rect.top + 2f * density
        val swipeArmed = primarySlot >= 0 && ptrSwipeSymbol[primarySlot]
        val previewLabel = if (swipeArmed) pk.longSub ?: pk.label else pk.label
        val darkGlass = glassMode && darkTheme
        previewBgPaint.color = when {
            darkGlass -> 0xE61B1D20.toInt()
            glassMode -> 0xF2FFFFFF.toInt()
            else -> 0xFF3A3A3A.toInt()
        }
        previewTextPaint.color = if (glassMode && !darkTheme) colorGlassText else 0xFFECECEC.toInt()
        previewTextPaint.textSize = keyH * 0.52f
        canvas.save()
        canvas.translate(cx, top + h / 2f)
        canvas.drawRoundRect(-w / 2f, -h / 2f, w / 2f, h / 2f, 9f * density, 9f * density, previewBgPaint)
        val baseline = -(previewTextPaint.descent() + previewTextPaint.ascent()) / 2f
        canvas.drawText(previewLabel, 0f, baseline, previewTextPaint)
        canvas.restore()
    }

    /** 玻璃层签名：尺寸 / 页面 / 透明度 / Shift·Caps·自动大写·中英 变化时重新烘焙 */
    private fun ensureGlassLayer(): Bitmap? {
        if (width <= 0 || height <= 0) return null
        val cached = glassLayer
        // v0.9.274：玻璃层内容只由尺寸/页面/Shift/Caps/自动大写/中英/深浅色决定，不再把
        // glassOpacity 放进签名 —— 拖动背景不透明度滑杆时键帽色不变，避免整键盘位图无谓重烘焙。
        val same = cached != null && !cached.isRecycled &&
            glassSigW == width && glassSigH == height &&
            glassSigPage == page &&
            glassSigShift == effectiveShift && glassSigCaps == capsLocked &&
            glassSigAuto == autoCaps && glassSigChinese == chineseMode &&
            glassSigDark == darkTheme
        if (same) return cached
        val bmp = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            if (cached != null && !cached.isRecycled) cached.recycle()
            glassLayer = null
            if (!layerFailureLogged) {
                layerFailureLogged = true
                Log.w("milanime", "键盘玻璃层位图分配失败（${width}x${height}），跳过该层绘制", t)
            }
            return null
        }
        layerFailureLogged = false
        val c = Canvas(bmp)
        rows.forEach { row ->
            row.forEach { key ->
                if (key.rect.width() > 0f) {
                    drawGlassBody(c, key)
                    // 稳定键全部烘焙；动作键只保留投影底，前景与可用态在 onDraw 里按脏区动态补画
                    if (key.style != KeyStyle.ACTION) drawKey(c, key, staticBake = true)
                }
            }
        }
        if (cached != null && cached !== bmp) cached.recycle()
        glassLayer = bmp
        glassSigW = width
        glassSigH = height
        glassSigPage = page
        glassSigShift = effectiveShift
        glassSigCaps = capsLocked
        glassSigAuto = autoCaps
        glassSigChinese = chineseMode
        glassSigDark = darkTheme
        return bmp
    }

    /**
     * 单颗键的液态玻璃材质（静态烘焙层），对齐参考实机截图的键帽：
     * 柔和下方投影 + 顶部纯白提亮 → 中段柔和过渡 → 底部冷灰蓝渐变（软胶/玻璃厚度感），
     * 圆角统一 6dp；无描边、无噪点，整体仍是半透明材质让背景色彩透出。
     * 全部在页面/尺寸/Shift 变化时烘焙到一张位图，按键绘制不再重复计算。
     */
    /**
     * 深色（非玻璃）键帽色：固定实色输出。
     * v0.9.249：暗色键盘需与参考图实色一致；此前乘以默认 50% 的 glassOpacity 会把
     * #5C5E5F 字母键叠成 #434645，导致「键帽比参考图暗一截」。不透明度滑杆仅作用于浅色玻璃主题。
     */
    private fun darkTint(base: Int): Int = base or 0xFF000000.toInt()

    /** 白天玻璃键帽（v0.9.273）：半透明白，背景经模糊后淡淡透出，与深色 15% 白同一套结构 */
    private fun glassWhiteColor(): Int = KeyboardPalette.LIGHT_GLASS_KEY_FILL

    /** 启用态动作键与 Shift：使用不透明系统动作蓝，与参考图实色键帽一致 */
    private fun glassBlueColor(): Int = KeyboardPalette.SYSTEM_ACTION_BLUE

    /** 参考截图深色键盘中比字母键深一级的功能键：Shift / 退格 / 123 或 ABC 切换 / 动作键（逗号、拼英保持字母键色） */
    private fun isDarkFunctionKey(key: Key): Boolean =
        key.icon == Icon.SHIFT || key.icon == Icon.BACKSPACE ||
            key.value == KEY_SYM || key.value == KEY_NUM || key.value == KEY_LETTERS || key.value == KEY_SYMBOL ||
            key.style == KeyStyle.ACTION

    private fun drawGlassBody(canvas: Canvas, key: Key) {
        val r = key.rect
        val radius = currentKeyRadiusDp() * density
        // 1) 中性灰柔和投影（静态烘焙，热路径零开销）
        // 参考图键帽投影更轻更窄：6% 黑、2.2dp 模糊，只留贴边柔和轮廓
        val lightGlass = !darkTheme
        glassShadowPaint.color = if (lightGlass) 0x0B000000 else 0x10000000
        glassShadowPaint.style = Paint.Style.FILL
        glassShadowPaint.setMaskFilter(if (lightGlass) glassShadowFilterLight else glassShadowFilter)
        glassTmp.set(
            r.left + 0.4f * density,
            r.top + (if (lightGlass) 0.6f else 0.8f) * density,
            r.right - 0.4f * density,
            r.bottom + (if (lightGlass) 1.0f else 1.4f) * density,
        )
        canvas.drawRoundRect(glassTmp, radius, radius, glassShadowPaint)
        glassShadowPaint.setMaskFilter(null)

        // 2) 普通键的静态玻璃底；深色透明主题用 15% 白半透明，背景色可透出；
        //    Shift / 动作键随状态变色，改为每次绘制时动态填色
        if (key.value == KEY_SHIFT || key.style == KeyStyle.ACTION) return
        glassDetailPaint.style = Paint.Style.FILL
        glassDetailPaint.shader = null
        glassDetailPaint.color = when {
            darkTheme && isDarkFunctionKey(key) -> KeyboardPalette.DARK_GLASS_KEY_FUNCTION
            darkTheme -> KeyboardPalette.DARK_GLASS_KEY_FILL
            else -> glassWhiteColor()
        }
        canvas.drawRoundRect(r, radius, radius, glassDetailPaint)
        // 3) v0.9.274 键帽顶部镜面高光：自上沿向下渐隐，半透明键帽不再是一块平涂，有受光/厚度感
        drawGlassKeySheen(canvas, r, radius)
    }

    /**
     * 键帽顶部镜面高光（v0.9.274）：自上沿向下 55% 键高渐隐到透明，裁剪在键帽圆角内。
     * shader 按 (键上下沿, 颜色) 缓存复用：静态烘焙一次生成，动作键/Shift 动态绘制命中缓存零分配。
     */
    private fun drawGlassKeySheen(canvas: Canvas, rect: RectF, radius: Float) {
        val h = rect.height()
        if (h <= 0f) return
        val color = if (darkTheme) KeyboardPalette.DARK_GLASS_KEY_SHEEN_TOP else KeyboardPalette.LIGHT_GLASS_KEY_SHEEN_TOP
        val bottom = rect.top + h * 0.55f
        var shader: Shader? = null
        for (i in glassSheenShaders.indices) {
            val e = glassSheenShaders[i]
            if (e.top == rect.top && e.bottom == bottom && e.color == color) {
                shader = e.shader
                break
            }
        }
        if (shader == null) {
            shader = LinearGradient(
                0f, rect.top, 0f, bottom,
                color, color and 0x00FFFFFF, Shader.TileMode.CLAMP
            )
            if (glassSheenShaders.size > 64) glassSheenShaders.clear()
            glassSheenShaders.add(GlassSheenEntry(rect.top, bottom, color, shader))
        }
        glassSheenPaint.shader = shader
        canvas.drawRoundRect(rect, radius, radius, glassSheenPaint)
    }

    private fun drawKey(canvas: Canvas, key: Key, staticBake: Boolean = false) {
        val rect = key.rect
        if (rect.width() <= 0f) return
        val radius = currentKeyRadiusDp() * density
        // v0.9.152 真机反馈「不要加亮」：Shift / Caps / 数字·符号页 / 语言键等激活态
        // 不再加蓝色底、描边或亮色前景，所有键帽保持统一中性外观。
        val softActive = false

        val darkGlass = glassMode && darkTheme
        if (glassMode) {
            // 静态烘焙时 Shift / 动作键按当前状态绘制底色；实时绘制（非烘焙）时也会覆盖刷新
            if (key.value == KEY_SHIFT || key.style == KeyStyle.ACTION) {
                keyPaint.color = when {
                    softActive -> KeyHighlightPolicy.activeFill(glassMode = true)
                    darkGlass && key.style == KeyStyle.ACTION && !actionEnabled -> KeyboardPalette.DARK_GLASS_ACTION_DISABLED
                    darkGlass && key.style == KeyStyle.ACTION -> KeyboardPalette.DARK_ACTION_BLUE
                    darkGlass -> KeyboardPalette.DARK_GLASS_KEY_FUNCTION
                    key.style == KeyStyle.ACTION && !actionEnabled -> KeyboardPalette.LIGHT_GLASS_ACTION_DISABLED
                    key.style == KeyStyle.ACTION -> glassBlueColor()
                    else -> glassWhiteColor()
                }
                canvas.drawRoundRect(rect, radius, radius, keyPaint)
                // 启用态 Shift / 动作键同样叠顶部镜面高光；禁用态动作键保持低对比不加高光
                val sheenDisabled = key.style == KeyStyle.ACTION && !actionEnabled
                if (!sheenDisabled) drawGlassKeySheen(canvas, rect, radius)
                if (softActive) drawActiveStroke(canvas, rect, radius)
            }
            drawGlassKeyBorder(
                canvas, rect, radius,
                if (darkGlass) KeyboardPalette.DARK_GLASS_KEY_STROKE else KeyboardPalette.LIGHT_GLASS_KEY_STROKE
            )
        } else {
            // 键帽：圆角矩形；激活态用半透明蓝灰玻璃 tint + 细描边；按下不改键帽底色/不叠灰罩
            keyPaint.color = when {
                softActive -> KeyHighlightPolicy.activeFill(glassMode = false)
                key.style == KeyStyle.ACTION -> when {
                    !actionEnabled -> darkTint(KeyboardPalette.DARK_ACTION_DISABLED)
                    else -> darkTint(colorAction)
                }
                key.style == KeyStyle.FUNCTION && isDarkFunctionKey(key) -> darkTint(KeyboardPalette.DARK_KEY_FUNCTION)
                else -> darkTint(colorKey)
            }
            canvas.drawRoundRect(rect, radius, radius, keyPaint)
            if (softActive) drawActiveStroke(canvas, rect, radius)
        }

        val fg = when {
            softActive -> KeyHighlightPolicy.activeForeground(glassMode && !darkTheme)
            key.style == KeyStyle.ACTION && !actionEnabled -> when {
                darkGlass -> KeyboardPalette.DARK_GLASS_ACTION_DISABLED_TEXT
                glassMode -> KeyboardPalette.LIGHT_GLASS_ACTION_DISABLED_TEXT
                else -> KeyboardPalette.DARK_ACTION_DISABLED_TEXT
            }
            glassMode && darkTheme -> colorText
            glassMode -> colorGlassText
            else -> colorText
        }
        val keyH = rect.height()

        when {
            key.icon == Icon.SHIFT -> drawShiftIcon(
                canvas, rect, fg, keyH,
                filled = effectiveShift || capsLocked
            )
            key.icon == Icon.BACKSPACE -> drawBackspaceIcon(canvas, rect, fg, keyH)
            key.value == KEY_LANG -> drawLangKey(canvas, rect, keyH)
            key.value == KEY_SPACE -> drawSpaceWave(canvas, rect, fg)
            key.style == KeyStyle.ACTION -> drawLabel(canvas, rect, key.label, fg, keyH)
            key.sub != null -> {
                // 字母 + 键顶小字：字母基线固定在 0.7167 键高处，与参考图字形位置一致
                letterPaint.color = fg
                letterPaint.textAlign = Paint.Align.CENTER
                letterPaint.textSize = keyH * 0.45f
                val baseline = rect.top + keyH * 0.735f
                canvas.drawText(
                    key.label,
                    KeyTextGeometry.labelCenterX(rect.left, rect.right, key.label),
                    baseline,
                    letterPaint
                )
                subPaint.textAlign = Paint.Align.CENTER
                subPaint.textSize = keyH * 0.16f
                val subCy = rect.top + keyH * 0.182f
                val subBaseline = subCy - (subPaint.descent() + subPaint.ascent()) / 2f
                canvas.drawText(
                    key.sub,
                    KeyTextGeometry.hintCenterX(rect.left, rect.right, key.sub),
                    subBaseline,
                    subPaint
                )
            }
            else -> {
                // 数字页底行：ABC 与「符号」同高；「符号」按收窄后的键宽适配字号，两字不截断
                drawLabel(canvas, rect, key.label, fg, keyH, compact = key.value == KEY_SYMBOL)
            }
        }
        if (key.value == KEY_SHIFT && capsLocked) {
            // Caps 锁定：Shift 键底部一个小圆点提示（与激活态前景同色，保持可读）
            keyPaint.color = when {
                softActive -> KeyHighlightPolicy.activeForeground(glassMode && !darkTheme)
                glassMode && !darkTheme -> colorGlassText
                else -> colorText
            }
            canvas.drawCircle(rect.centerX(), rect.bottom - 9f * density, 1.8f * density, keyPaint)
        }
    }

    /** 透明磨砂键帽细边：0.8dp 细线勾出键帽轮廓而不变成实色描边（深色半透明白 / 浅色半透明黑） */
    private fun drawGlassKeyBorder(canvas: Canvas, rect: RectF, radius: Float, color: Int) {
        keyPaint.style = Paint.Style.STROKE
        keyPaint.strokeWidth = 0.8f * density
        keyPaint.color = color
        val inset = 0.4f * density
        strokeRect.set(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
        canvas.drawRoundRect(strokeRect, radius, radius, keyPaint)
        keyPaint.style = Paint.Style.FILL
    }

    /** 激活态细描边（顶部高光感的柔和描边，不刺眼） */
    private fun drawActiveStroke(canvas: Canvas, rect: RectF, radius: Float) {
        keyPaint.style = Paint.Style.STROKE
        keyPaint.strokeWidth = 1.2f * density
        keyPaint.color = KeyHighlightPolicy.activeStroke()
        val inset = 0.6f * density
        strokeRect.set(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
        canvas.drawRoundRect(strokeRect, radius, radius, keyPaint)
        keyPaint.style = Paint.Style.FILL
    }

    /** 普通文字标签（123 / ABC / 符号 / 动作键文字），在键内垂直居中 */
    private fun drawLabel(canvas: Canvas, rect: RectF, text: String, color: Int, keyH: Float, compact: Boolean = false) {
        labelPaint.color = color
        labelPaint.textAlign = Paint.Align.CENTER
        labelPaint.textSize = when {
            // 「符号」键窄而小：字号同时受整行键高与自身宽度约束，保证 2 个字放得下
            compact -> NumericKeypadPolicy.symbolLabelSizePx(rect.width(), keyH, density)
            page == PAGE_NUM && text.length == 1 && text[0] in '0'..'9' -> keyH * 0.50f
            else -> keyH * 0.46f
        }
        val baseline = rect.centerY() - (labelPaint.descent() + labelPaint.ascent()) / 2f
        canvas.drawText(
            text,
            KeyTextGeometry.labelCenterX(rect.left, rect.right, text),
            baseline,
            labelPaint
        )
    }

    /** 空格键中央波形图标（对齐参考截图；仅装饰，点击仍输入空格、左右滑动移光标、长按打开设置） */
    private fun drawSpaceWave(canvas: Canvas, rect: RectF, color: Int) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = 2.5f * density
        iconStrokePaint.strokeCap = Paint.Cap.ROUND
        val cx = rect.centerX()
        val cy = rect.centerY()
        val spacing = 4.85f * density
        val half = floatArrayOf(1.8f, 4.2f, 9.1f, 4.2f, 1.8f)
        for (i in half.indices) {
            val x = cx + (i - 2) * spacing
            val hh = half[i] * density
            canvas.drawLine(x, cy - hh, x, cy + hh, iconStrokePaint)
        }
    }

    /** Shift 图标：未激活为描边向上箭头，大写生效（Shift/Caps/句首自动大写）时为实心箭头。 */
    private fun drawShiftIcon(canvas: Canvas, rect: RectF, color: Int, keyH: Float, filled: Boolean = false) {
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
        if (filled) {
            iconFillPaint.color = color
            canvas.drawPath(iconPath, iconFillPaint)
        } else {
            iconStrokePaint.color = color
            iconStrokePaint.strokeWidth = 1.6f * density
            canvas.drawPath(iconPath, iconStrokePaint)
        }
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

    /** 拼/英 切换键：当前语言亮、另一语言暗，中间一道很淡的弧线 */
    private fun drawLangKey(canvas: Canvas, rect: RectF, keyH: Float) {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val activeChar = if (chineseMode) "拼" else "英"
        val otherChar = if (chineseMode) "英" else "拼"

        // 主题化的文字/图标颜色：浅色玻璃=深灰/深蓝黑，深色=浅色；只看主题和当前中/英模式，
        // 不受 Shift/Caps 激活影响，绝不再把浅底文字画成近白色。
        // 深色透明玻璃仍用深色主题的浅色文字；只有浅色玻璃才切深色文字
        val palette = KeyHighlightPolicy.languageKeyColors(glassMode && !darkTheme, chineseMode)
        // 很淡的换向弧线（跟随主题明暗）
        iconStrokePaint.color = palette.arc
        iconStrokePaint.strokeWidth = 1.3f * density
        val arcR = LangKeyPolicy.arcRadiusPx(keyH)
        val arcCx = cx + rect.width() * 0.14f
        val arcCy = cy - keyH * 0.14f
        canvas.drawArc(
            arcCx - arcR, arcCy - arcR, arcCx + arcR, arcCy + arcR,
            -80f, 95f, false, iconStrokePaint
        )

        // 当前模式主字：浅色玻璃深色、深色浅色；副字与主字同主题（略淡）
        // 注意：labelPaint 是全键盘共享画笔，只能保持 CENTER；此前在这里结尾改回 LEFT 会让下一帧所有键帽文字左对齐于 centerX（整体偏右）。
        labelPaint.textAlign = Paint.Align.CENTER
        labelPaint.color = palette.primary
        labelPaint.textSize = LangKeyPolicy.activeFontPx(keyH)
        canvas.drawText(activeChar, LangKeyPolicy.activeCenterX(cx, rect.width()),
            LangKeyPolicy.activeBaselineY(cy, keyH), labelPaint)

        labelPaint.color = palette.secondary
        labelPaint.textSize = LangKeyPolicy.otherFontPx(keyH)
        canvas.drawText(otherChar, LangKeyPolicy.otherCenterX(cx, rect.width()),
            LangKeyPolicy.otherBaselineY(cy, keyH), labelPaint)
        // 始终保持 CENTER，不得重置为 LEFT（共享画笔会污染后续/下一帧全部键帽标签）
    }

    // ---------- 触摸处理 ----------

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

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
            MotionEvent.ACTION_UP -> {
                handlePointerUp(event, event.actionIndex)
                performClick()
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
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
        ptrX[slot] = x
        ptrY[slot] = y
        ptrAnchorX[slot] = x
        ptrConsumed[slot] = false
        ptrSpaceMoved[slot] = false
        ptrBackspaceQuick[slot] = false
        ptrSwipeSymbol[slot] = false
        ptrCommaMenu[slot] = false
        ptrCommaIndex[slot] = 0
        ptrPressStart[slot] = if (pressAnimationEnabled && systemAnimationsAllowed) {
            android.os.SystemClock.uptimeMillis()
        } else 0L
        // 只有按到键的手指才接管高亮/预览；第二根手指落在空白处时不抢走正在按的键
        val oldPrimary = pressedKey
        if (key != null || primarySlot < 0 || ptrIds[primarySlot] < 0) {
            primarySlot = slot
            pressedKey = key
        }
        if (key != null) scheduleKeyHold(slot, key)
        invalidateKeyArea(oldPrimary, key)
    }

    private fun handlePointerMove(event: MotionEvent) {
        val count = event.pointerCount
        for (pi in 0 until count) {
            val id = event.getPointerId(pi)
            val slot = findSlot(id)
            if (slot < 0) continue
            val x = event.getX(pi)
            val y = event.getY(pi)
            // v0.9.277：记录触点并让按下键的交互高光跟手（仅玻璃模式，只刷新该键脏区）
            val oldX = ptrX[slot]
            val oldY = ptrY[slot]
            ptrX[slot] = x
            ptrY[slot] = y
            if (glassMode && (x != oldX || y != oldY)) {
                ptrKeys[slot]?.let { invalidateKeyArea(it) }
            }
            // 热路径：指尖仍在当前键帽内就不必遍历整页键位做命中测试
            val heldKey = ptrKeys[slot]
            val current = if (heldKey != null && heldKey.rect.contains(x, y)) heldKey else findKey(x, y)
            // 退格键手势：上滑 8dp 进入快删待命（松手清空光标前），左滑每 14dp 删一个字符
            val downKey = ptrDownKeys[slot]
            // v0.9.233：逗号长按标点浮层打开时，按住手指左右滑动切换选中项，不让邻键抢走
            if (downKey != null && ptrCommaMenu[slot]) {
                val idx = CommaLongPressPolicy.indexForDxPx(x - ptrDownX[slot], density)
                if (idx != ptrCommaIndex[slot]) {
                    ptrCommaIndex[slot] = idx
                    invalidateKeyArea(downKey)
                }
                continue
            }
            // v0.9.233：字母键上滑过阈值后锁定原键，抬手输出键顶符号/数字；组字中不触发
            if (downKey != null && downKey.style == KeyStyle.LETTER && downKey.longSub != null &&
                !ptrConsumed[slot]
            ) {
                val armed = SwipeSymbolPolicy.shouldArm(
                    swipeEnabled = swipeSymbolsEnabled,
                    composing = composing,
                    isLetterKey = true,
                    longSub = downKey.longSub,
                    downYDp = ptrDownY[slot] / density,
                    currentYDp = y / density,
                )
                if (armed != ptrSwipeSymbol[slot]) {
                    ptrSwipeSymbol[slot] = armed
                    if (armed) {
                        removeCallbacks(longPressRunnables[slot])
                        ptrKeys[slot] = downKey
                        if (slot == primarySlot) pressedKey = downKey
                    } else {
                        scheduleKeyHold(slot, downKey)
                    }
                    invalidateKeyArea(downKey)
                }
                if (armed) continue
            }
            if (downKey?.value == KEY_BACKSPACE) {
                val dyDp = (y - ptrDownY[slot]) / density
                if (ptrBackspaceQuick[slot]) {
                    if (BackspacePolicy.shouldCancelQuickDelete(dyDp)) {
                        // 滑回原处：取消快删，避免误删整段（本次抬手不再触发普通退格）
                        ptrBackspaceQuick[slot] = false
                        ptrConsumed[slot] = true
                        invalidateKeyArea(downKey)
                    }
                    continue
                }
                if (!ptrConsumed[slot] && BackspacePolicy.shouldArmQuickDelete(dyDp)) {
                    cancelSlotTimers(slot)
                    ptrConsumed[slot] = true
                    ptrBackspaceQuick[slot] = true
                    ptrKeys[slot] = downKey
                    if (slot == primarySlot) pressedKey = downKey
                    invalidateKeyArea(downKey)
                    continue
                }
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
                        invalidateKeyArea(downKey)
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
                    if (changed) invalidateKeyArea(downKey)
                    continue
                }
            }
            if (current !== ptrKeys[slot]) {
                val oldKey = ptrKeys[slot]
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
                }
                invalidateKeyArea(oldKey, current)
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
        val downKey = ptrDownKeys[slot]
        val downX = ptrDownX[slot]
        val downY = ptrDownY[slot]
        val dx = x - downX
        val dy = y - downY
        val nearDown = dx * dx + dy * dy <= tapSlop * tapSlop
        val quickDelete = ptrBackspaceQuick[slot]
        val commaMenu = ptrCommaMenu[slot]
        val commaOption = if (commaMenu) CommaLongPressPolicy.optionAt(ptrCommaIndex[slot]) else null
        val swipeArmed = ptrSwipeSymbol[slot]
        val swipeText = if (swipeArmed) downKey?.longSub else null
        var toDispatch: Key? = null
        if (!consumed && !swipeArmed) {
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
        val releasedKey = ptrKeys[slot]
        val oldPrimary = pressedKey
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
        }
        if (commaMenu) {
            // 逗号长按标点浮层：松手上屏当前选中项（默认「。」）
            invalidateKeyArea(releasedKey, oldPrimary)
            if (commaOption != null) onKeyListener?.onKey(commaOption)
            return
        }
        if (swipeArmed) {
            // 字母上滑符号：抬手输出键顶提示字符/数字
            invalidateKeyArea(releasedKey, oldPrimary)
            if (swipeText != null) onKeyListener?.onKey(swipeText)
            return
        }
        if (quickDelete) {
            // 上滑快删：手势已消费，不额外触发普通退格
            invalidateKeyArea(releasedKey, oldPrimary)
            onQuickDeleteListener?.invoke()
            return
        }
        if (toDispatch != null && KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate(toDispatch.value)) {
            // v0.9.131：字母/退格先不单独刷一帧去高亮，等异步候选快照回来一起重绘（最多延迟一帧兜底）
            schedulePendingReleaseClear(releasedKey, oldPrimary)
        } else {
            invalidateKeyArea(releasedKey, oldPrimary)
        }
        if (toDispatch != null) {
            pendingTouchDx = Float.NaN
            pendingTouchDy = Float.NaN
            val kw = toDispatch.rect.width()
            val kh = toDispatch.rect.height()
            if (downKey != null && downKey === toDispatch && kw > 0f && kh > 0f &&
                toDispatch.value.length == 1 && toDispatch.value[0] in 'a'..'z'
            ) {
                // 使用按下点相对键心的偏移（归一化到键宽/键高），供触点预解码器判断偏向哪个邻键
                pendingTouchDx = (downX - toDispatch.rect.centerX()) / kw
                pendingTouchDy = (downY - toDispatch.rect.centerY()) / kh
            }
            dispatchKey(toDispatch)
            pendingTouchDx = Float.NaN
            pendingTouchDy = Float.NaN
        }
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
                if (value.length == 1 && value[0] in 'a'..'z' && !pendingTouchDx.isNaN()) {
                    onKeyTouchListener?.invoke(value, pendingTouchDx, pendingTouchDy)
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
            KEY_SPACE -> when {
                onLongPressListener != null && onCursorMoveListener != null -> "空格，左右滑动移动光标，长按打开设置"
                onLongPressListener != null -> "空格，长按打开设置"
                onCursorMoveListener != null -> "空格，左右滑动移动光标"
                else -> "空格"
            }
            KEY_BACKSPACE -> "删除，按住连删，向左滑删除，上滑快速删除"
            KEY_SHIFT -> if (capsLocked) "大写锁定已开启" else "大写"
            KEY_LANG -> if (chineseMode) "切换英文" else "切换中文"
            KEY_ACTION -> key.label.ifEmpty { "完成" }
            KEY_SYM -> "数字和符号"
            KEY_NUM -> "数字键盘"
            KEY_SYMBOL -> "符号键盘"
            KEY_LETTERS -> "返回字母键盘"
            "," -> "逗号，长按选择常用标点"
            else -> {
                val base = when {
                    key.label.isNotEmpty() -> key.label
                    else -> key.value
                }
                val extra = when {
                    key.longSub == null -> ""
                    key.style == KeyStyle.LETTER -> "，长按或上滑输入${key.longSub}"
                    else -> "，长按输入${key.longSub}"
                }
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
        const val KEY_SPACE = " "
        const val KEY_BACKSPACE = "backspace"
        const val KEY_LANG = "lang"
        const val KEY_ACTION = "action"
        const val KEY_SHIFT = "shift"

        /** 内部翻页指令：切到符号页 / 切回字母页（不会传给 ImeService） */
        private const val KEY_SYM = "sym"
        private const val KEY_LETTERS = "letters"
        private const val KEY_NUM = "num"
        private const val KEY_SYMBOL = "symbolpage"
        const val PAGE_LETTERS = KeyboardPagePolicy.PAGE_LETTERS
        const val PAGE_NUM = KeyboardPagePolicy.PAGE_NUM
        const val PAGE_SYMBOL = KeyboardPagePolicy.PAGE_SYMBOL

        // v0.9.93 键盘纵向几何（纯常量 + 纯函数，方便 JVM 单测锁定；键宽/键高比例不变）
        const val SIDE_PAD_DP = 8.3f
        const val GAP_DP = 5.5f
        const val ROW_GAP_DP = 10.8f
        const val TOP_PAD_DP = 5f
        const val BOTTOM_PAD_DP = 13f
        const val KEY_ASPECT = 1.346f

        /** 横屏紧凑纵向留白：保证候选栏 + 键盘总高不超过屏幕 58%，同时尽量保住键高。 */
        const val LANDSCAPE_TOP_PAD_DP = 3f
        const val LANDSCAPE_BOTTOM_PAD_DP = 5f
        const val LANDSCAPE_ROW_GAP_DP = 5f
        const val LANDSCAPE_PANEL_MAX_FRACTION = 0.58f
        const val LANDSCAPE_MIN_KEY_HEIGHT_DP = 36f

        /** 横屏键盘可用最大高度（px）：屏高 58% - 折叠候选栏高度。 */
        fun landscapeKeyboardMaxHeightPx(screenHeightPx: Float, density: Float): Float =
            (screenHeightPx * LANDSCAPE_PANEL_MAX_FRACTION - CandidateSpacing.foldedBarHeightDp() * density)
                .coerceAtLeast(0f)

        /**
         * 键宽/键高计算：键高 = 键宽 × 1.346 × 高度倍率，对齐参考截图键帽比例。
         * [maxKeyHeightPx] 用于横屏/全屏时按屏幕高度封顶，避免宽屏下键高把键盘撑成整屏。
         */
        fun keyMetricsFor(
            widthPx: Float,
            density: Float,
            heightScale: Float,
            maxKeyHeightPx: Float = Float.MAX_VALUE,
        ): Pair<Float, Float> {
            val usableW = widthPx - SIDE_PAD_DP * 2f * density
            val unitW = (usableW - GAP_DP * density * 9f) / 10f
            val baseKeyH = (unitW * KEY_ASPECT * heightScale).coerceIn(40f * density, 84f * density)
            if (maxKeyHeightPx == Float.MAX_VALUE) return unitW to baseKeyH
            val floor = LANDSCAPE_MIN_KEY_HEIGHT_DP * density
            val keyH = baseKeyH.coerceAtMost(maxKeyHeightPx.coerceAtLeast(floor)).coerceAtLeast(floor)
            return unitW to keyH
        }

        /** 键盘总高：顶部留白 + rows 行键高 + 行间距 + 底部留白；键位 y 坐标保持从顶部起排，只压缩底部空白。 */
        fun keyboardHeightPx(
            widthPx: Float,
            density: Float,
            heightScale: Float,
            rows: Int,
            maxHeightPx: Float = Float.MAX_VALUE,
            topPadDp: Float = TOP_PAD_DP,
            bottomPadDp: Float = BOTTOM_PAD_DP,
            rowGapDp: Float = ROW_GAP_DP,
        ): Float {
            val n = rows.coerceAtLeast(1)
            val fixed = (topPadDp + bottomPadDp + rowGapDp * (n - 1)) * density
            val maxKeyH = if (maxHeightPx == Float.MAX_VALUE) Float.MAX_VALUE
                else ((maxHeightPx - fixed) / n).coerceAtLeast(0f)
            val (_, keyH) = keyMetricsFor(widthPx, density, heightScale, maxKeyH)
            return fixed + keyH * n
        }
    }
}
