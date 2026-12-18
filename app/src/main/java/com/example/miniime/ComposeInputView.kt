package com.example.miniime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 键盘表面 + 候选栏的 Jetpack Compose 实现。
 *
 * 自 v0.9.60 起，原先 1700 行 Canvas 自绘 KeyboardView 与 1400 行 Canvas 自绘 CandidateBar
 * 由本文件的 Compose 表面取代：键位布局、触摸/多点手势、滑行、连删、长按、候选可变槽宽、
 * 展开网格、工具栏和原生 Backdrop 均通过 Compose 状态驱动；分词/词库/整句重排仍保留离线
 * Rust msime-engine，纠错、学习与上下文编排继续在 Kotlin 层完成。
 */
class ComposeInputView(context: Context) : FrameLayout(context) {
    val state = ComposeInputState()

    var onKeyListener: ((String) -> Unit)? = null
    var onKeyTouchListener: ((key: String, dx: Float, dy: Float) -> Unit)? = null
    var onLongPressListener: (() -> Unit)? = null
    var onCursorMoveListener: ((Int) -> Unit)? = null
    var onSwipeListener: ((String) -> Unit)? = null
    var onSelectListener: ((Int) -> Unit)? = null
    var onCandidateLongPressListener: ((Int) -> Unit)? = null
    var onToolbarListener: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val foldedPx = (CandidateUi.FOLDED_HEIGHT_DP * density).toInt()

    private val lifecycleOwner = HostLifecycleOwner()
    private val savedOwner = HostSavedStateOwner(lifecycleOwner).also { it.restore() }
    private val viewModelOwner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    private val composeView = ComposeView(context).also {
        it.setViewTreeLifecycleOwner(lifecycleOwner)
        it.setViewTreeSavedStateRegistryOwner(savedOwner)
        it.setViewTreeViewModelStoreOwner(viewModelOwner)
        it.setContent {
            ComposeInputContent(
                state = state,
                callbacks = ComposeCallbacks(
                    onKey = { onKeyListener?.invoke(it) },
                    onKeyTouch = { k, dx, dy -> onKeyTouchListener?.invoke(k, dx, dy) },
                    onLongPress = { onLongPressListener?.invoke() },
                    onCursorMove = { onCursorMoveListener?.invoke(it) },
                    onSwipe = { onSwipeListener?.invoke(it) },
                    onSelect = { onSelectListener?.invoke(it) },
                    onCandidateLongPress = { onCandidateLongPressListener?.invoke(it) },
                    onToolbar = { onToolbarListener?.invoke(it) },
                    onExpandedChanged = { setExpanded(it) }
                )
            )
        }
    }

    /** Android 17 QPR2 原生 Backdrop 层：只盖展开候选网格，模糊下方键帽 */
    private val backdropView = View(context).apply { visibility = GONE }
    private val expandedComposeView = ComposeView(context).also {
        it.setViewTreeLifecycleOwner(lifecycleOwner)
        it.setViewTreeSavedStateRegistryOwner(savedOwner)
        it.setViewTreeViewModelStoreOwner(viewModelOwner)
        it.visibility = GONE
        it.setContent {
            ExpandedGridContent(
                state = state,
                callbacks = ComposeCallbacks(
                    onKey = { onKeyListener?.invoke(it) },
                    onKeyTouch = { k, dx, dy -> onKeyTouchListener?.invoke(k, dx, dy) },
                    onLongPress = { onLongPressListener?.invoke() },
                    onCursorMove = { onCursorMoveListener?.invoke(it) },
                    onSwipe = { onSwipeListener?.invoke(it) },
                    onSelect = { onSelectListener?.invoke(it) },
                    onCandidateLongPress = { onCandidateLongPressListener?.invoke(it) },
                    onToolbar = { onToolbarListener?.invoke(it) },
                    onExpandedChanged = { setExpanded(it) }
                )
            )
        }
    }

    /** 剪贴板等覆盖面板的宿主区域（候选栏下方、键盘同高） */
    val overlayContainer = FrameLayout(context).apply {
        clipChildren = true
    }

    /** 内联自动填充建议条：覆盖在折叠候选栏位置，不改变键盘高度 */
    private val inlineRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding((10f * density).toInt(), 0, (10f * density).toInt(), 0)
    }
    private val inlineScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        addView(inlineRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
    }
    private val inlineContainer = FrameLayout(context).apply {
        visibility = GONE
        addView(inlineScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private val candidatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = CandidateUi.CAND_TEXT_SP * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private var backdropApplied = false
    private var currentKeyboardHeightPx = 0

    init {
        setWillNotDraw(false)
        addView(composeView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(backdropView, LayoutParams(LayoutParams.MATCH_PARENT, 0))
        addView(expandedComposeView, LayoutParams(LayoutParams.MATCH_PARENT, 0))
        addView(overlayContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply { topMargin = foldedPx })
        addView(inlineContainer, LayoutParams(LayoutParams.MATCH_PARENT, foldedPx))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    override fun onDetachedFromWindow() {
        backdropApplied = false
        NativeBackdrop.clear(backdropView)
        cancelPendingInput()
        lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val contentW = (w - paddingLeft - paddingRight).coerceAtLeast(1)
        val (_, keyH) = keyboardKeyMetrics(contentW.toFloat(), density, state.heightScale)
        val kbH = (KeyboardUi.TOP_PAD_DP * density + keyH * 4f +
            KeyboardUi.ROW_GAP_DP * density * 3f + KeyboardUi.BOTTOM_PAD_DP * density).toInt()
        currentKeyboardHeightPx = kbH
        val total = foldedPx + kbH
        setMeasuredDimension(w, resolveSize(total + paddingTop + paddingBottom, heightMeasureSpec))
        val childSpec = MeasureSpec.makeMeasureSpec(total, MeasureSpec.EXACTLY)
        val widthSpec = MeasureSpec.makeMeasureSpec(contentW, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            when (c) {
                inlineContainer -> c.measure(widthSpec, MeasureSpec.makeMeasureSpec(foldedPx, MeasureSpec.EXACTLY))
                overlayContainer -> c.measure(widthSpec, MeasureSpec.makeMeasureSpec(kbH, MeasureSpec.EXACTLY))
                backdropView, expandedComposeView -> {
                    val oh = (c.layoutParams as LayoutParams).height.coerceAtLeast(0)
                    c.measure(widthSpec, MeasureSpec.makeMeasureSpec(oh, MeasureSpec.EXACTLY))
                }
                else -> c.measure(widthSpec, childSpec)
            }
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left - paddingLeft - paddingRight
        val h = bottom - top - paddingTop - paddingBottom
        val ox = paddingLeft
        val oy = paddingTop
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            when (c) {
                inlineContainer -> c.layout(ox, oy, ox + w, oy + foldedPx)
                overlayContainer -> c.layout(ox, oy + foldedPx, ox + w, oy + foldedPx + currentKeyboardHeightPx)
                backdropView, expandedComposeView -> {
                    val oh = (c.layoutParams as LayoutParams).height.coerceAtLeast(0)
                    c.layout(ox, oy, ox + w, oy + oh)
                }
                else -> c.layout(ox, oy, ox + w, oy + h)
            }
        }
    }

    // ---------- 与旧视图对齐的公开 API ----------

    fun applyPrefs() {
        state.heightScale = Prefs.heightScale(context.applicationContext)
        state.previewEnabled = Prefs.keyPreview(context.applicationContext)
        requestLayout()
    }

    fun setPage(p: Int) {
        if (state.page == p) return
        state.page = p
        state.shifted = false
        state.capsLocked = false
    }

    fun currentPage(): Int = state.page
    fun setAutoCaps(on: Boolean) { state.autoCaps = on }
    fun setPanelBg(color: Int) { if (!state.glassMode) state.panelBg = color }
    fun setGlassMode(on: Boolean) {
        if (state.glassMode == on) return
        state.glassMode = on
        updateOverlay()
    }
    fun setGlassOpacity(opacityPercent: Int) {
        state.glassOpacity = (opacityPercent / 100f).coerceIn(0f, 1f)
    }
    fun setChineseMode(chinese: Boolean) { state.chineseMode = chinese }
    fun setActionLabel(label: String) { state.actionLabel = label }
    fun setActionEnabled(enabled: Boolean) { state.actionEnabled = enabled }
    fun setMaxVisible(n: Int) { state.maxVisible = PreferenceRules.normalizeCandMax(n) }
    fun setCandTextSize(sp: Float) {
        val v = PreferenceRules.normalizeCandFontSp(sp)
        if (state.candTextSize != v) {
            state.candTextSize = v
            candidatePaint.textSize = v * density
            updateOverlay()
        }
    }
    fun setBackdropBlur(radiusPx: Float) {
        state.backdropBlurPx = radiusPx.coerceAtLeast(0f)
        updateOverlay()
    }
    fun setWindowVisible(visible: Boolean) { state.windowVisible = visible }
    fun setState(preedit: String, candidates: List<String>, prediction: Boolean = false) {
        val shown = if (candidates.size > CandidateUi.MAX_CANDIDATES) {
            candidates.subList(0, CandidateUi.MAX_CANDIDATES).toList()
        } else candidates.toList()
        val pred = prediction && preedit.isEmpty()
        if (preedit == state.preedit && pred == state.prediction && shown == state.candidates) return
        state.preedit = preedit
        state.candidates = shown
        state.prediction = pred
        if (state.expanded) {
            state.expanded = false
            updateOverlay()
        }
    }
    fun candidateAt(index: Int): String? = state.candidates.getOrNull(index)

    fun setExpanded(expanded: Boolean) {
        val want = expanded && state.candidates.isNotEmpty()
        if (state.expanded == want) return
        state.expanded = want
        updateOverlay()
    }

    fun cancelPendingInput() {
        state.cancelToken++
        state.pressedIds = emptySet()
        state.previewKeyId = null
    }

    /** 剪贴板打开时隐藏 Compose 键盘表面（候选栏折叠区仍保留） */
    fun setKeyboardHiddenForClipboard(hidden: Boolean) {
        state.keyboardHidden = hidden
    }

    fun keyboardHeightPx(): Int = currentKeyboardHeightPx

    fun attachOverlay(v: View) {
        overlayContainer.removeAllViews()
        overlayContainer.addView(v, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    // ---------- 内联自动填充建议（Android 11+） ----------

    /** 新一轮响应开始：清掉旧芯片，先恢复原候选栏；等第一枚芯片膨胀成功再覆盖。 */
    fun beginInlineSuggestions() {
        inlineRow.removeAllViews()
        inlineContainer.visibility = GONE
        state.inlineActive = false
    }

    /** 添加一枚系统提供的 InlineContentView；最多 5 枚，超出忽略。 */
    fun addInlineSuggestionView(v: View) {
        if (inlineRow.childCount >= InlineSuggestionCompat.MAX_SUGGESTIONS) return
        (v.parent as? ViewGroup)?.removeView(v)
        val w = (InlineSuggestionCompat.CHIP_MAX_WIDTH_DP * density).toInt()
        val h = (InlineSuggestionCompat.CHIP_HEIGHT_DP * density).toInt()
        val lp = LinearLayout.LayoutParams(w, h).apply {
            marginEnd = (6f * density).toInt()
            gravity = Gravity.CENTER_VERTICAL
        }
        inlineRow.addView(v, lp)
        if (inlineContainer.visibility != VISIBLE) {
            inlineContainer.visibility = VISIBLE
            state.inlineActive = true
            requestLayout()
        }
    }

    fun clearInlineSuggestions() {
        if (inlineContainer.visibility != VISIBLE && inlineRow.childCount == 0) return
        inlineRow.removeAllViews()
        inlineContainer.visibility = GONE
        state.inlineActive = false
    }

    override fun invalidate() {
        super.invalidate()
        composeView.invalidate()
        expandedComposeView.invalidate()
    }

    private fun updateOverlay() {
        val show = state.expanded && state.candidates.isNotEmpty() && !state.keyboardHidden
        val widthPx = width.coerceAtLeast(resources.displayMetrics.widthPixels)
        if (!show || widthPx <= 0) {
            expandedComposeView.visibility = GONE
            backdropView.visibility = GONE
            if (backdropApplied || NativeBackdrop.isSupported()) NativeBackdrop.clear(backdropView)
            backdropApplied = false
            state.backdropActive = false
            return
        }
        candidatePaint.textSize = state.candTextSize * density
        val cols = CandidateUi.gridColumns(state.candidates, widthPx.toFloat(), density, candidatePaint)
        val firstRow = CandidateUi.gridFirstRow(cols, CandidateUi.usesTopChevron(
            state.candidates, widthPx.toFloat(), density, state.candTextSize, state.maxVisible, candidatePaint
        ))
        val rows = CandidateUi.gridRows(state.candidates.size, cols, firstRow)
        val gridH = (rows * CandidateUi.GRID_ROW_H_DP + (rows - 1) * CandidateUi.GRID_GAP_DP) * density
        val overlayH = ((CandidateUi.TOP_PAD_DP + CandidateUi.PRE_H_DP + CandidateUi.BOTTOM_PAD_DP) * density + gridH).toInt()
        for (v in listOf(backdropView, expandedComposeView)) {
            val lp = v.layoutParams as LayoutParams
            if (lp.height != overlayH) {
                lp.height = overlayH
                v.layoutParams = lp
            }
        }
        val wantBackdrop = state.glassMode && state.backdropBlurPx > 0f && NativeBackdrop.isSupported()
        if (wantBackdrop) {
            backdropView.setBackgroundColor(0xB8F7F7F5.toInt())
            backdropApplied = NativeBackdrop.applyLiquidGlass(backdropView, state.backdropBlurPx, 1.18f)
            if (!backdropApplied) NativeBackdrop.clear(backdropView)
        } else {
            if (backdropApplied || NativeBackdrop.isSupported()) NativeBackdrop.clear(backdropView)
            backdropApplied = false
            backdropView.visibility = GONE
        }
        state.backdropActive = backdropApplied
        if (backdropApplied) backdropView.visibility = VISIBLE
        expandedComposeView.visibility = VISIBLE
        backdropView.requestLayout()
        expandedComposeView.requestLayout()
    }

    private class HostLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        init { registry.currentState = Lifecycle.State.CREATED }
    }

    private class HostSavedStateOwner(private val lo: LifecycleOwner) : SavedStateRegistryOwner, LifecycleOwner by lo {
        private val controller = SavedStateRegistryController.create(this)
        override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry
        fun restore() { controller.performRestore(null) }
    }
}

class ComposeInputState {
    var preedit by mutableStateOf("")
    var candidates by mutableStateOf<List<String>>(emptyList())
    var prediction by mutableStateOf(false)
    var expanded by mutableStateOf(false)
    var page by mutableIntStateOf(KeyboardUi.PAGE_LETTERS)
    var shifted by mutableStateOf(false)
    var capsLocked by mutableStateOf(false)
    var autoCaps by mutableStateOf(false)
    var chineseMode by mutableStateOf(true)
    var actionLabel by mutableStateOf("完成")
    var actionEnabled by mutableStateOf(true)
    var glassMode by mutableStateOf(false)
    var glassOpacity by mutableFloatStateOf(0.5f)
    var panelBg by mutableIntStateOf(0xFF050505.toInt())
    var maxVisible by mutableIntStateOf(8)
    var candTextSize by mutableFloatStateOf(PreferenceRules.CAND_FONT_DEFAULT)
    var heightScale by mutableFloatStateOf(PreferenceRules.HEIGHT_DEFAULT)
    var previewEnabled by mutableStateOf(true)
    var backdropBlurPx by mutableFloatStateOf(0f)
    var windowVisible by mutableStateOf(true)
    var keyboardHidden by mutableStateOf(false)
    var inlineActive by mutableStateOf(false)
    var backdropActive by mutableStateOf(false)
    var pressedIds by mutableStateOf<Set<Long>>(emptySet())
    var previewKeyId by mutableStateOf<Long?>(null)
    var cancelToken by mutableIntStateOf(0)

    val effectiveShift: Boolean get() = shifted || capsLocked || autoCaps
}

private data class ComposeCallbacks(
    val onKey: (String) -> Unit,
    val onKeyTouch: (String, Float, Float) -> Unit,
    val onLongPress: () -> Unit,
    val onCursorMove: (Int) -> Unit,
    val onSwipe: (String) -> Unit,
    val onSelect: (Int) -> Unit,
    val onCandidateLongPress: (Int) -> Unit,
    val onToolbar: (Int) -> Unit,
    val onExpandedChanged: (Boolean) -> Unit,
)

// ======================================================================
// 键盘模型与几何
// ======================================================================

internal enum class CKeyStyle { LETTER, FUNCTION, SPACE, ACTION }
internal enum class CKeyIcon { NONE, SHIFT, BACKSPACE }

internal data class CKey(
    val id: Int,
    val label: String,
    val value: String,
    val weight: Float = 1f,
    val sub: String? = null,
    val longSub: String? = null,
    val style: CKeyStyle = CKeyStyle.LETTER,
    val icon: CKeyIcon = CKeyIcon.NONE,
    val gapBefore: Float = 5f,
    val upperValue: String? = if (value.length == 1 && value[0] in 'a'..'z') value.uppercase() else null,
)

internal data class PlacedKey(val key: CKey, val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val cx: Float get() = (left + right) / 2f
    val cy: Float get() = (top + bottom) / 2f
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom
}

internal object KeyboardUi {
    const val PAGE_LETTERS = 0
    const val PAGE_NUM = 1
    const val PAGE_SYMBOL = 2
    const val PAGE_EMOJI = 3
    const val KEY_SPACE = " "
    const val KEY_BACKSPACE = "backspace"
    const val KEY_SHIFT = "shift"
    const val KEY_SYM = "sym"
    const val KEY_NUM = "num"
    const val KEY_SYMBOL = "symbol"
    const val KEY_NUM_DOT = "numdot"
    const val KEY_LETTERS = "letters"
    const val KEY_LANG = "lang"
    const val KEY_ACTION = "action"

    const val SIDE_PAD_DP = 7.8f
    const val GAP_DP = 4f
    const val ROW_GAP_DP = 9f
    const val TOP_PAD_DP = 5f
    const val BOTTOM_PAD_DP = 19.6f
    const val KEY_ASPECT = 1.4118f
    const val FN_WEIGHT = 1.41f

    private val symbolSubs = listOf("-", "/", ":", ";", "(", ")", "~", "\"", "'")
    private val letterSubs = listOf("@", ".", "#", "`", "?", "!", "…")
    private val emoji = listOf(
        "😀", "😁", "😂", "🤣", "😊", "😍", "😘", "😜",
        "🤔", "😎", "😭", "😡", "👍", "👎", "👌", "🙏",
        "👏", "💪", "❤️", "💔", "🎉", "🔥", "✨", "🌹",
        "🍎", "☕", "⚽", "🚗", "🐶", "🐱", "🌙", "🍺"
    )

    fun buildRows(state: ComposeInputState): List<List<CKey>> {
        val rows = when (state.page) {
            PAGE_NUM -> listOf(
                listOf("1", "2", "3").mapIndexed { i, s -> numKey(i, s, i) },
                listOf("4", "5", "6").mapIndexed { i, s -> numKey(3 + i, s, i) },
                listOf("7", "8", "9").mapIndexed { i, s -> numKey(6 + i, s, i) },
                listOf(
                    CKey(900, "ABC", KEY_LETTERS, 1.25f, style = CKeyStyle.FUNCTION, gapBefore = 0f),
                    CKey(901, "符号", KEY_SYMBOL, 1.25f, style = CKeyStyle.FUNCTION, gapBefore = 5f),
                    CKey(902, "0", "0", 1f, gapBefore = 5f),
                    CKey(903, "", KEY_BACKSPACE, 1.25f, style = CKeyStyle.FUNCTION, icon = CKeyIcon.BACKSPACE, gapBefore = 5f),
                )
            )
            PAGE_SYMBOL -> listOf(
                listOf("，", "。", "？", "！", "、", "：", "；").mapIndexed { i, s -> CKey(1000 + i, s, s, 1f, gapBefore = if (i == 0) 0f else 6f) },
                listOf("“", "”", "‘", "’", "（", "）", "《").mapIndexed { i, s -> CKey(1010 + i, s, s, 1f, gapBefore = if (i == 0) 0f else 6f) },
                listOf("》", "@", "#", "￥", "%", "&", "-").mapIndexed { i, s -> CKey(1020 + i, s, s, 1f, gapBefore = if (i == 0) 0f else 6f) },
                listOf(
                    CKey(1030, "ABC", KEY_LETTERS, FN_WEIGHT, style = CKeyStyle.FUNCTION, gapBefore = 0f),
                    CKey(1031, "123", KEY_NUM, FN_WEIGHT, style = CKeyStyle.FUNCTION, gapBefore = 5f),
                    CKey(1032, "空格", KEY_SPACE, 3.2f, style = CKeyStyle.SPACE, gapBefore = 5f),
                    CKey(1033, "", KEY_BACKSPACE, FN_WEIGHT, style = CKeyStyle.FUNCTION, icon = CKeyIcon.BACKSPACE, gapBefore = 5f),
                )
            )
            PAGE_EMOJI -> emoji.chunked(8).mapIndexed { r, chunk ->
                chunk.mapIndexed { i, e -> CKey(1100 + r * 8 + i, e, "emoji:$e", 1f, gapBefore = if (i == 0) 0f else 4f) }
            } + listOf(
                listOf(
                    CKey(1200, "ABC", KEY_LETTERS, FN_WEIGHT, style = CKeyStyle.FUNCTION, gapBefore = 0f),
                    CKey(1201, "123", KEY_NUM, FN_WEIGHT, style = CKeyStyle.FUNCTION, gapBefore = 5f),
                    CKey(1202, "空格", KEY_SPACE, 3.2f, style = CKeyStyle.SPACE, gapBefore = 5f),
                    CKey(1203, "", KEY_BACKSPACE, FN_WEIGHT, style = CKeyStyle.FUNCTION, icon = CKeyIcon.BACKSPACE, gapBefore = 5f),
                )
            )
            else -> letterRows(state)
        }
        return rows
    }

    private fun numKey(id: Int, label: String, i: Int) =
        CKey(id, label, label, 1f, gapBefore = if (i == 0) 0f else 6f)

    private fun letterRows(state: ComposeInputState): List<List<CKey>> = listOf(
        "qwertyuiop".mapIndexed { i, c ->
            CKey(100 + i, c.uppercaseChar().toString(), c.toString(), 1f, ((i + 1) % 10).toString(), ((i + 1) % 10).toString())
        },
        "asdfghjkl".mapIndexed { i, c ->
            CKey(140 + i, c.uppercaseChar().toString(), c.toString(), 1f, symbolSubs[i], symbolSubs[i])
        },
        listOf(CKey(200, "", KEY_SHIFT, FN_WEIGHT, style = CKeyStyle.FUNCTION, icon = CKeyIcon.SHIFT, gapBefore = 0f)) +
            "zxcvbnm".mapIndexed { i, c ->
                CKey(210 + i, c.uppercaseChar().toString(), c.toString(), 1f, letterSubs[i], letterSubs[i], gapBefore = if (i == 0) 10.3f else 5f)
            } + listOf(
                CKey(230, "", KEY_BACKSPACE, FN_WEIGHT, style = CKeyStyle.FUNCTION, icon = CKeyIcon.BACKSPACE, gapBefore = 10.3f)
            ),
        listOf(
            CKey(300, "123", KEY_SYM, 2.02f, style = CKeyStyle.FUNCTION, gapBefore = 0f),
            CKey(301, "，", ",", 1.21f, sub = "。", longSub = "。", style = CKeyStyle.FUNCTION, gapBefore = 5f),
            CKey(302, "空格", KEY_SPACE, 4.43f, style = CKeyStyle.SPACE, gapBefore = 5f),
            CKey(303, "拼/英", KEY_LANG, 1.21f, style = CKeyStyle.FUNCTION, gapBefore = 5f),
            CKey(304, state.actionLabel, KEY_ACTION, 2.02f, style = CKeyStyle.ACTION, gapBefore = 5f),
        )
    )
}

private fun keyboardKeyMetrics(w: Float, density: Float, heightScale: Float): Pair<Float, Float> {
    val usableW = w - KeyboardUi.SIDE_PAD_DP * 2f * density
    val unitW = (usableW - KeyboardUi.GAP_DP * density * 9f) / 10f
    val keyH = (unitW * KeyboardUi.KEY_ASPECT * heightScale).coerceIn(40f * density, 84f * density)
    return unitW to keyH
}

private fun layoutKeyboard(widthPx: Float, density: Float, state: ComposeInputState): List<PlacedKey> {
    if (widthPx <= 0f) return emptyList()
    val (unitW, keyH) = keyboardKeyMetrics(widthPx, density, state.heightScale)
    val usableW = widthPx - KeyboardUi.SIDE_PAD_DP * 2f * density
    val rows = KeyboardUi.buildRows(state)
    val topPad = KeyboardUi.TOP_PAD_DP * density
    val out = ArrayList<PlacedKey>(40)
    rows.forEachIndexed { rowIndex, row ->
        var totalWeight = 0f
        var totalGap = 0f
        row.forEachIndexed { i, key ->
            if (i > 0) totalGap += key.gapBefore * density
            totalWeight += key.weight
        }
        val stretch = state.page != KeyboardUi.PAGE_LETTERS && totalWeight > 0f
        val rowW = if (stretch) usableW else totalWeight * unitW + totalGap
        var x = KeyboardUi.SIDE_PAD_DP * density + (usableW - rowW) / 2f
        val y = topPad + rowIndex * (keyH + KeyboardUi.ROW_GAP_DP * density)
        row.forEachIndexed { i, key ->
            if (i > 0) x += key.gapBefore * density
            val kw = if (stretch) (usableW - totalGap) * key.weight / totalWeight else key.weight * unitW
            out += PlacedKey(key, x, y, x + kw, y + keyH)
            x += kw
        }
    }
    return out
}

// ======================================================================
// 候选栏几何（与旧 CandidateBar 规则一致）
// ======================================================================

object CandidateUi {
    const val MAX_CANDIDATES = 30
    const val FOLDED_HEIGHT_DP = 56.14f
    const val TOP_PAD_DP = 4f
    const val PRE_H_DP = 18f
    const val ROW_H_DP = 32f
    const val BOTTOM_PAD_DP = 2.14f
    const val SIDE_PAD_DP = 4f
    const val DIVIDER_RIGHT_DP = 42f
    const val CHEVRON_RIGHT_DP = 20f
    const val GRID_COLS = 5
    const val GRID_ROW_H_DP = 32f
    const val GRID_GAP_DP = 6f
    const val GRID_TEXT_SP = 15.5f
    const val CAND_TEXT_SP = PreferenceRules.CAND_FONT_DEFAULT
    const val PRE_TEXT_SP = 13.5f
    const val TOOL_SIZE_DP = 31.4f
    const val TOOL_RADIUS_DP = 15.7f
    const val TOOL_EDGE_LEFT_DP = 26f
    const val TOOL_EDGE_RIGHT_DP = 26f
    const val TOOL_GAP_CLIP_HIDE_DP = 46f
    const val TOOL_CENTER_Y_DP = 31f

    const val KIND_SELECT = 1
    const val KIND_EXPAND = 2
    const val KIND_COLLAPSE = 3
    const val KIND_TOOL = 4
    const val TOOL_SETTINGS = 0
    const val TOOL_CLIPBOARD = 1
    const val TOOL_HIDE = 2

    data class Slot(val kind: Int, val index: Int, val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun contains(x: Float, y: Float) = x >= left && x <= right && y >= top && y <= bottom
    }

    fun measureWidths(candidates: List<String>, textSizePx: Float, paint: Paint): FloatArray {
        paint.textSize = textSizePx
        return FloatArray(candidates.size) { paint.measureText(candidates[it]) }
    }

    fun effectiveSlotCount(state: ComposeInputState, paint: Paint, density: Float): Int {
        val first = state.candidates.firstOrNull()
        val limit = PreferenceRules.candidateSlotLimit(state.maxVisible, first)
        if (PreferenceRules.prefersFiveSlots(first) && limit >= 5 && state.candidates.isNotEmpty()) return 5
        val widths = measureWidths(state.candidates, state.candTextSize * density, paint)
        for (slots in limit downTo 1) {
            val n = minOf(state.candidates.size, slots)
            if (n <= 0) return limit
            val usablePx = usableWidthForSlots(state, slots, paint, density) * density
            if (CandidateSpacing.fits(widths, n, usablePx, density)) return slots
        }
        return 1
    }

    fun usesTopChevron(
        candidates: List<String>, widthPx: Float, density: Float,
        candTextSp: Float, maxVisible: Int, paint: Paint
    ): Boolean {
        if (candidates.size <= 5) return false
        val first = candidates.firstOrNull() ?: return false
        if (!PreferenceRules.prefersFiveSlots(first)) return false
        if (PreferenceRules.candidateSlotLimit(maxVisible, first) < 5) return false
        val widths = measureWidths(candidates, candTextSp * density, paint)
        val normalAvailPx = ((widthPx / density - SIDE_PAD_DP - DIVIDER_RIGHT_DP).coerceAtLeast(1f)) * density
        return CandidateSpacing.needsTopChevron(widths, normalAvailPx, density)
    }

    private fun usesTopChevron(state: ComposeInputState, paint: Paint, density: Float, widthPx: Float): Boolean =
        usesTopChevron(state.candidates, widthPx, density, state.candTextSize, state.maxVisible, paint)

    fun usableWidthForSlots(state: ComposeInputState, slots: Int, paint: Paint, density: Float): Float {
        val widthDp = widthDpFallback(state)
        val reserveDivider = state.candidates.size > slots && !usesTopChevron(state, paint, density, widthDp * density)
        val rightPad = if (reserveDivider) DIVIDER_RIGHT_DP else SIDE_PAD_DP
        return (widthDp - SIDE_PAD_DP - rightPad).coerceAtLeast(80f)
    }

    private fun widthDpFallback(state: ComposeInputState): Float = lastWidthDp
    private var lastWidthDp: Float = 360f
    fun setLastWidthDp(dp: Float) { lastWidthDp = dp }

    fun collapsedSlots(
        state: ComposeInputState, widthPx: Float, density: Float, paint: Paint
    ): List<Slot> {
        val widthDp = widthPx / density
        lastWidthDp = widthDp
        val out = ArrayList<Slot>(state.candidates.size + 4)
        val contentTop = (TOP_PAD_DP + PRE_H_DP) * density
        val preedit = state.preedit
        val idle = preedit.isEmpty() && state.candidates.isEmpty()
        if (idle) {
            val cy = TOOL_CENTER_Y_DP * density
            val half = (TOOL_SIZE_DP / 2f + 4f) * density
            val settingsCx = TOOL_EDGE_LEFT_DP * density
            out += Slot(KIND_TOOL, TOOL_SETTINGS, settingsCx - half, cy - half, settingsCx + half, cy + half)
            val hideCx = widthPx - TOOL_EDGE_RIGHT_DP * density
            out += Slot(KIND_TOOL, TOOL_HIDE, hideCx - half, cy - half, hideCx + half, cy + half)
            val clipCx = hideCx - TOOL_GAP_CLIP_HIDE_DP * density
            out += Slot(KIND_TOOL, TOOL_CLIPBOARD, clipCx - half, cy - half, clipCx + half, cy + half)
            return out
        }
        val n = minOf(state.candidates.size, effectiveSlotCount(state, paint, density))
        if (n == 0) return out
        val widths = measureWidths(state.candidates, state.candTextSize * density, paint)
        val slots = effectiveSlotCount(state, paint, density)
        val availablePx = usableWidthForSlots(state, slots, paint, density) * density
        val slotWidths = CandidateSpacing.distributeWidths(widths, n, availablePx)
        var x = SIDE_PAD_DP * density
        for (i in 0 until n) {
            val sw = slotWidths[i]
            val tw = if (i < widths.size) widths[i] else sw
            val extra = sw - tw
            val inset = minOf(2f * density, maxOf(0f, extra * 0.25f))
            val cx = x + sw / 2f
            val halfW = maxOf(1f * density, sw / 2f - inset)
            out += Slot(KIND_SELECT, i, cx - halfW, contentTop, cx + halfW, contentTop + ROW_H_DP * density)
            x += sw
        }
        val showChevron = state.candidates.size > n
        if (showChevron) {
            if (usesTopChevron(state, paint, density, widthPx)) {
                out += Slot(KIND_EXPAND, -1, widthPx - 40f * density, TOP_PAD_DP * density, widthPx, contentTop)
            } else {
                val rowCenter = contentTop + ROW_H_DP * density / 2f
                val chevronCx = widthPx - CHEVRON_RIGHT_DP * density
                out += Slot(KIND_EXPAND, -1, chevronCx - 20f * density, rowCenter - ROW_H_DP * density / 2f, widthPx, rowCenter + ROW_H_DP * density / 2f)
            }
        }
        return out
    }

    fun gridColumns(candidates: List<String>, widthPx: Float, density: Float, paint: Paint): Int {
        if (candidates.isEmpty()) return GRID_COLS
        val avail = (widthPx / density - SIDE_PAD_DP * 2f).coerceAtLeast(120f)
        paint.textSize = GRID_TEXT_SP * density
        var maxW = 0f
        for (c in candidates) maxW = max(maxW, paint.measureText(c))
        val maxWdp = maxW / density
        for (cols in GRID_COLS downTo 2) {
            val cellW = (avail - GRID_GAP_DP * (cols - 1)) / cols
            if (maxWdp <= cellW + 1f) return cols
        }
        return 2
    }

    fun gridFirstRow(cols: Int, topMode: Boolean): Int = if (topMode) cols else cols - 1
    fun gridRows(n: Int, cols: Int, firstRow: Int): Int {
        if (n <= 0) return 1
        if (n <= firstRow) return 1
        return 1 + (n - firstRow + cols - 1) / cols
    }

    fun gridSlots(state: ComposeInputState, widthPx: Float, density: Float, paint: Paint): List<Slot> {
        val widthDp = widthPx / density
        lastWidthDp = widthDp
        val n = state.candidates.size
        val cols = gridColumns(state.candidates, widthPx, density, paint)
        val topMode = usesTopChevron(state, paint, density, widthPx)
        val firstRow = gridFirstRow(cols, topMode)
        val cellW = (widthPx - SIDE_PAD_DP * 2f * density - GRID_GAP_DP * density * (cols - 1)) / cols
        val top0 = (TOP_PAD_DP + PRE_H_DP) * density
        val out = ArrayList<Slot>(n + 1)
        for (i in 0 until n) {
            val r: Int
            val c: Int
            if (i < firstRow) { r = 0; c = i } else {
                val k = i - firstRow
                r = 1 + k / cols
                c = k % cols
            }
            val l = SIDE_PAD_DP * density + c * (cellW + GRID_GAP_DP * density)
            val t = top0 + r * (GRID_ROW_H_DP + GRID_GAP_DP) * density
            out += Slot(KIND_SELECT, i, l, t, l + cellW, t + GRID_ROW_H_DP * density)
        }
        if (topMode) {
            out += Slot(KIND_COLLAPSE, -1, widthPx - 40f * density, TOP_PAD_DP * density, widthPx, top0)
        } else {
            val rowCenter = top0 + ROW_H_DP * density / 2f
            val chevronCx = widthPx - CHEVRON_RIGHT_DP * density
            out += Slot(KIND_COLLAPSE, -1, chevronCx - 20f * density, rowCenter - ROW_H_DP * density / 2f, widthPx, rowCenter + ROW_H_DP * density / 2f)
        }
        return out
    }
}

// ======================================================================
// Compose 根内容
// ======================================================================

@Composable
private fun ComposeInputContent(state: ComposeInputState, callbacks: ComposeCallbacks) {
    val density = LocalDensity.current.density
    val foldedPx = (CandidateUi.FOLDED_HEIGHT_DP * density).toInt()
    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Spacer(modifier = Modifier.fillMaxWidth().height(CandidateUi.FOLDED_HEIGHT_DP.dp))
            if (!state.keyboardHidden) {
                KeyboardCanvas(
                    state = state,
                    callbacks = callbacks,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
        }
        // 折叠候选栏固定在顶部；展开网格由宿主原生层 + expandedComposeView 覆盖显示
        CandidateBarCanvas(
            state = state,
            callbacks = callbacks,
            modifier = Modifier.fillMaxWidth().height((foldedPx / density).dp).align(Alignment.TopStart)
        )
    }
}

@Composable
private fun ExpandedGridContent(state: ComposeInputState, callbacks: ComposeCallbacks) {
    val density = LocalDensity.current.density
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) } }
    val bgColor = when {
        state.glassMode && state.backdropActive -> 0x00FFFFFF
        state.glassMode -> 0xFFF6F6F3.toInt()
        (state.panelBg ushr 24) == 0xFF -> state.panelBg
        else -> 0xFF050505.toInt()
    }
    var widthPx by remember { mutableIntStateOf(0) }
    ComposeCanvas(
        modifier = Modifier.fillMaxSize().onSizeChanged { widthPx = it.width }
            .pointerInput(state.candidates, state.expanded, state.candTextSize) {
                detectTapGestures(
                    onTap = { off ->
                        val slots = CandidateUi.gridSlots(state, size.width.toFloat(), density, paint)
                        val hit = hitSlot(slots, off.x, off.y, 5f * density, 6f * density)
                        if (hit != null) {
                            when (hit.kind) {
                                CandidateUi.KIND_SELECT -> { callbacks.onExpandedChanged(false); callbacks.onSelect(hit.index) }
                                CandidateUi.KIND_COLLAPSE -> callbacks.onExpandedChanged(false)
                            }
                        }
                    },
                    onLongPress = { off ->
                        val slots = CandidateUi.gridSlots(state, size.width.toFloat(), density, paint)
                        val hit = hitSlot(slots, off.x, off.y, 5f * density, 6f * density)
                        if (hit?.kind == CandidateUi.KIND_SELECT) callbacks.onCandidateLongPress(hit.index)
                    }
                )
            }
    ) {
        val c0 = drawContext.canvas.nativeCanvas
        if (bgColor != 0) c0.drawColor(bgColor)
        val w = size.width.toFloat()
        if (state.preedit.isNotEmpty()) {
            val pp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (state.glassMode) 0xFF5E5E5E.toInt() else 0xFF9A9A9A.toInt()
                textSize = CandidateUi.PRE_TEXT_SP * density
                textAlign = Paint.Align.LEFT
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            }
            c0.drawText(state.preedit, 18f * density, (CandidateUi.TOP_PAD_DP + 10.2f) * density, pp)
        }
        val slots = CandidateUi.gridSlots(state, w, density, paint)
        val c = drawContext.canvas.nativeCanvas
        val p = paint
        for (slot in slots) {
            if (slot.kind == CandidateUi.KIND_COLLAPSE) {
                p.color = if (state.glassMode) 0xFF5C89D2.toInt() else 0xFF8FB4F0.toInt()
                p.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                p.textAlign = Paint.Align.CENTER
                p.textSize = CandidateUi.GRID_TEXT_SP * density
                val baseline = (slot.top + slot.bottom) / 2f - (p.descent() + p.ascent()) / 2f
                c.drawText("收起", (slot.left + slot.right) / 2f, baseline, p)
            } else if (slot.kind == CandidateUi.KIND_SELECT) {
                val first = slot.index == 0
                p.color = when {
                    first && state.glassMode -> 0xFF1D5FBF.toInt()
                    first -> 0xFF78A8F5.toInt()
                    state.glassMode -> 0xFF151515.toInt()
                    else -> 0xFFE9E9E9.toInt()
                }
                p.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                p.textAlign = Paint.Align.CENTER
                p.textSize = CandidateUi.GRID_TEXT_SP * density
                val baseline = (slot.top + slot.bottom) / 2f - (p.descent() + p.ascent()) / 2f
                c.drawText(state.candidates[slot.index], (slot.left + slot.right) / 2f, baseline, p)
            }
        }
    }
}

// ======================================================================
// 候选栏 Compose 画布
// ======================================================================

/** 折叠候选栏一帧的布局结果：候选槽位、是否使用顶部展开键、可见候选数。 */
private data class CollapsedLayout(
    val slots: List<CandidateUi.Slot>,
    val topMode: Boolean,
    val visibleCount: Int,
)

/**
 * 候选栏布局缓存：候选文本、宽度、字号、密度、preedit 均未变时直接复用槽位，
 * 避免光标闪烁/按压态重绘时重复 measureText 与 distributeWidths。
 */
private class CandidateLayoutCache {
    private var lastCandidates: List<String>? = null
    private var lastPreedit = ""
    private var lastWidthPx = -1f
    private var lastDensity = -1f
    private var lastTextSize = -1f
    private var lastMaxVisible = -1
    private var lastInline = false
    private var lastResult: CollapsedLayout? = null

    fun get(state: ComposeInputState, widthPx: Float, density: Float, paint: Paint): CollapsedLayout {
        val cached = lastResult
        if (cached != null && lastWidthPx == widthPx && lastDensity == density &&
            lastTextSize == state.candTextSize && lastMaxVisible == state.maxVisible &&
            lastInline == state.inlineActive && lastPreedit == state.preedit &&
            (lastCandidates === state.candidates || lastCandidates == state.candidates)) {
            return cached
        }
        val slots = CandidateUi.collapsedSlots(state, widthPx, density, paint)
        val visible = slots.count { it.kind == CandidateUi.KIND_SELECT }
        val topMode = CandidateUi.usesTopChevron(
            state.candidates, widthPx, density, state.candTextSize, state.maxVisible, paint
        )
        val result = CollapsedLayout(slots, topMode, visible)
        lastCandidates = state.candidates
        lastPreedit = state.preedit
        lastWidthPx = widthPx
        lastDensity = density
        lastTextSize = state.candTextSize
        lastMaxVisible = state.maxVisible
        lastInline = state.inlineActive
        lastResult = result
        return result
    }
}

@Composable
private fun CandidateBarCanvas(state: ComposeInputState, callbacks: ComposeCallbacks, modifier: Modifier) {
    val density = LocalDensity.current.density
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) } }
    val prePaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif", Typeface.NORMAL) } }
    val caretPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val dividerPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val textPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }
    }
    val chipPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val chevronPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
    }
    val chevronPath = remember { Path() }
    val layoutCache = remember { CandidateLayoutCache() }
    var caretOn by remember { mutableStateOf(true) }
    LaunchedEffect(state.preedit, state.windowVisible) {
        caretOn = true
        if (state.preedit.isNotEmpty() && state.windowVisible) {
            while (true) {
                delay(530)
                caretOn = !caretOn
            }
        }
    }
    // 候选栏拆成「内容层 + 光标层」两张同尺寸 Canvas：光标闪烁只让极小的光标层失效重绘，
    // 不再重画候选文字/芯片/箭头；候选更新也不会触碰光标层（配合 CandidateLayoutCache 实现局部失效）。
    Box(
        modifier = modifier
            .pointerInput(state.preedit, state.candidates, state.expanded, state.candTextSize, state.maxVisible) {
                detectTapGestures(
                    onTap = { off ->
                        val slots = CandidateUi.collapsedSlots(state, size.width.toFloat(), density, paint)
                        val hit = hitSlot(slots, off.x, off.y, 12f * density, 8f * density)
                        if (hit != null) {
                            when (hit.kind) {
                                CandidateUi.KIND_SELECT -> callbacks.onSelect(hit.index)
                                CandidateUi.KIND_EXPAND -> callbacks.onExpandedChanged(true)
                                CandidateUi.KIND_COLLAPSE -> callbacks.onExpandedChanged(false)
                                CandidateUi.KIND_TOOL -> callbacks.onToolbar(hit.index)
                            }
                        }
                    },
                    onLongPress = { off ->
                        val slots = CandidateUi.collapsedSlots(state, size.width.toFloat(), density, paint)
                        val hit = hitSlot(slots, off.x, off.y, 12f * density, 8f * density)
                        if (hit?.kind == CandidateUi.KIND_SELECT) callbacks.onCandidateLongPress(hit.index)
                    }
                )
            }
    ) {
        ComposeCanvas(Modifier.matchParentSize()) {
            if (state.inlineActive) return@ComposeCanvas
            val c = drawContext.canvas.nativeCanvas
            val w = size.width.toFloat()
            // 拼音行文本（不含光标）
            if (state.preedit.isNotEmpty()) {
                prePaint.color = if (state.glassMode) 0xFF5E5E5E.toInt() else 0xFF9A9A9A.toInt()
                prePaint.textSize = CandidateUi.PRE_TEXT_SP * density
                prePaint.textAlign = Paint.Align.LEFT
                val baseline = (CandidateUi.TOP_PAD_DP + 10.2f) * density
                val x = 18f * density
                c.drawText(state.preedit, x, baseline, prePaint)
            }
            val idle = state.preedit.isEmpty() && state.candidates.isEmpty()
            if (idle) {
                val cy = CandidateUi.TOOL_CENTER_Y_DP * density
                val hideCx = w - CandidateUi.TOOL_EDGE_RIGHT_DP * density
                drawTool(c, CandidateUi.TOOL_SETTINGS, CandidateUi.TOOL_EDGE_LEFT_DP * density, cy, state, paint, density)
                drawTool(c, CandidateUi.TOOL_CLIPBOARD, hideCx - CandidateUi.TOOL_GAP_CLIP_HIDE_DP * density, cy, state, paint, density)
                drawTool(c, CandidateUi.TOOL_HIDE, hideCx, cy, state, paint, density)
                return@ComposeCanvas
            }
            if (state.candidates.isEmpty()) return@ComposeCanvas
            val layout = layoutCache.get(state, w, density, paint)
            val slots = layout.slots
            val visibleCount = layout.visibleCount
            val topMode = layout.topMode
            if (state.candidates.size > visibleCount && !topMode) {
                dividerPaint.color = if (state.glassMode) 0x33000000 else 0x22FFFFFF
                dividerPaint.strokeWidth = 1f * density
                val dividerX = w - CandidateUi.DIVIDER_RIGHT_DP * density
                val rowCenter = (CandidateUi.TOP_PAD_DP + CandidateUi.PRE_H_DP + CandidateUi.ROW_H_DP / 2f) * density
                c.drawLine(dividerX, rowCenter - 10f * density, dividerX, rowCenter + 10f * density, dividerPaint)
            }
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textPaint.textSize = state.candTextSize * density
            for (slot in slots) {
                when (slot.kind) {
                    CandidateUi.KIND_SELECT -> {
                        val first = slot.index == 0
                        if (first && !state.glassMode) {
                            textPaint.textSize = state.candTextSize * density
                            val tw = textPaint.measureText(state.candidates[slot.index])
                            val cw = max(tw + 10f * density, 30f * density).coerceAtMost(slot.right - slot.left + 4f * density)
                            val ch = min(32f * density, slot.bottom - slot.top)
                            val cx = (slot.left + slot.right) / 2f
                            val cy = (slot.top + slot.bottom) / 2f
                            chipPaint.color = 0xFF2A2A2A.toInt()
                            c.drawRoundRect(cx - cw / 2f, cy - ch / 2f, cx + cw / 2f, cy + ch / 2f, 6f * density, 6f * density, chipPaint)
                        }
                        textPaint.color = when {
                            first && state.glassMode -> 0xFF1D5FBF.toInt()
                            first -> 0xFF78A8F5.toInt()
                            state.glassMode -> 0xFF151515.toInt()
                            else -> 0xFFE9E9E9.toInt()
                        }
                        textPaint.textSize = state.candTextSize * density
                        val baseline = (slot.top + slot.bottom) / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
                        c.drawText(state.candidates[slot.index], (slot.left + slot.right) / 2f, baseline, textPaint)
                    }
                    CandidateUi.KIND_EXPAND -> {
                        chevronPaint.color = if (state.glassMode) 0xFF6E6E6E.toInt() else 0xFFB0B0B0.toInt()
                        chevronPaint.strokeWidth = 1.15f * density
                        val cx = (slot.left + slot.right) / 2f
                        val cy = (slot.top + slot.bottom) / 2f
                        chevronPath.reset()
                        chevronPath.moveTo(cx - 8f * density, cy - 4.5f * density)
                        chevronPath.lineTo(cx, cy + 4.5f * density)
                        chevronPath.lineTo(cx + 8f * density, cy - 4.5f * density)
                        c.drawPath(chevronPath, chevronPaint)
                    }
                    CandidateUi.KIND_COLLAPSE -> {
                        textPaint.color = if (state.glassMode) 0xFF1D5FBF.toInt() else 0xFF8FB4F0.toInt()
                        textPaint.textSize = CandidateUi.GRID_TEXT_SP * density
                        val baseline = (slot.top + slot.bottom) / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
                        c.drawText("收起", (slot.left + slot.right) / 2f, baseline, textPaint)
                    }
                }
            }
        }
        ComposeCanvas(Modifier.matchParentSize()) {
            if (state.inlineActive || !caretOn || state.preedit.isEmpty()) return@ComposeCanvas
            val c = drawContext.canvas.nativeCanvas
            val w = size.width.toFloat()
            val baseline = (CandidateUi.TOP_PAD_DP + 10.2f) * density
            val x = 18f * density
            prePaint.textSize = CandidateUi.PRE_TEXT_SP * density
            prePaint.textAlign = Paint.Align.LEFT
            val pw = prePaint.measureText(state.preedit)
            val caretX = (x + pw + 2f * density).coerceAtMost(w * 0.72f)
            val cy = baseline - 3.9f * density
            val half = 8f * density
            caretPaint.color = if (state.glassMode) 0xFF2E6BD6.toInt() else 0xFF808080.toInt()
            c.drawRoundRect(caretX, cy - half, caretX + 1.5f * density, cy + half, 0.8f * density, 0.8f * density, caretPaint)
        }
    }
}

private fun hitSlot(slots: List<CandidateUi.Slot>, x: Float, y: Float, maxGapX: Float, maxGapY: Float): CandidateUi.Slot? {
    for (s in slots) if (s.contains(x, y)) return s
    var best: CandidateUi.Slot? = null
    var bestD = Float.MAX_VALUE
    for (s in slots) {
        if (s.kind != CandidateUi.KIND_SELECT) continue
        val dx = when { x < s.left -> s.left - x; x > s.right -> x - s.right; else -> 0f }
        val dy = when { y < s.top -> s.top - y; y > s.bottom -> y - s.bottom; else -> 0f }
        if (dx > maxGapX || dy > maxGapY) continue
        val d = dx * dx + dy * dy
        if (d < bestD) { bestD = d; best = s }
    }
    return best
}

private fun drawTool(c: Canvas, icon: Int, cx: Float, cy: Float, state: ComposeInputState, paint: Paint, density: Float) {
    val r = CandidateUi.TOOL_RADIUS_DP * density
    val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (state.glassMode) 0xD9FFFFFF.toInt() else 0xFF2A2A2A.toInt()
    }
    c.drawCircle(cx, cy, r, bg)
    val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (state.glassMode) 0xFF181818.toInt() else 0xFFDEDEDE.toInt()
        style = Paint.Style.STROKE
        strokeWidth = (if (state.glassMode) 2.2f else 1.55f) * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    when (icon) {
        CandidateUi.TOOL_SETTINGS -> {
            val tw = 2.5f * density
            val th = 3.2f * density
            val dist = 6.9f * density
            val rr = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = stroke.color }
            for (i in 0 until 8) {
                val a = i * Math.PI / 4.0
                val px = cx + (dist * Math.sin(a)).toFloat()
                val py = cy - (dist * Math.cos(a)).toFloat()
                c.save()
                c.rotate(i * 45f, px, py)
                c.drawRoundRect(px - tw / 2f, py - th / 2f, px + tw / 2f, py + th / 2f, 1.1f * density, 1.1f * density, rr)
                c.restore()
            }
            c.drawCircle(cx, cy, 5.3f * density, stroke)
            c.drawCircle(cx, cy, 1.9f * density, stroke)
        }
        CandidateUi.TOOL_CLIPBOARD -> {
            val w = 11.2f * density
            val h = 14.6f * density
            val top = cy - h / 2f + 0.6f * density
            c.drawRoundRect(cx - w / 2f, top, cx + w / 2f, top + h, 2.2f * density, 2.2f * density, stroke)
            c.drawRoundRect(cx - 2.6f * density, top - 1.35f * density, cx + 2.6f * density, top + 1.65f * density, 1.2f * density, 1.2f * density, stroke)
            c.drawLine(cx - 2.4f * density, top + h * 0.5f, cx + 2.4f * density, top + h * 0.5f, stroke)
            c.drawLine(cx - 2.4f * density, top + h * 0.72f, cx + 2.4f * density, top + h * 0.72f, stroke)
        }
        CandidateUi.TOOL_HIDE -> {
            val path = Path().apply {
                moveTo(cx - 5.9f * density, cy - 3.1f * density)
                lineTo(cx, cy + 3.1f * density)
                lineTo(cx + 5.9f * density, cy - 3.1f * density)
            }
            c.drawPath(path, stroke)
        }
    }
}

// ======================================================================
// 键盘 Compose 画布 + 多点触控
// ======================================================================

private class KeyboardPaints {
    val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    val pressedOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    val previewBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    val iconPath = Path()
}

@Composable
private fun KeyboardCanvas(state: ComposeInputState, callbacks: ComposeCallbacks, modifier: Modifier) {
    val density = LocalDensity.current.density
    var widthPx by remember { mutableIntStateOf(0) }
    val placed = remember(widthPx, state.page, state.heightScale, state.actionLabel) {
        layoutKeyboard(widthPx.toFloat(), density, state)
    }
    val placedRef = remember { arrayOfNulls<List<PlacedKey>>(1) }
    SideEffect { placedRef[0] = placed }
    val cbRef = remember { arrayOfNulls<ComposeCallbacks>(1) }
    SideEffect { cbRef[0] = callbacks }

    val paints = remember { KeyboardPaints() }
    val handler = remember { Handler(Looper.getMainLooper()) }
    DisposableEffect(Unit) {
        onDispose {
            handler.removeCallbacksAndMessages(null)
            state.pressedIds = emptySet()
            state.previewKeyId = null
        }
    }

    // 键盘分为「静态键面层 + 按压/预览层」两张同尺寸 Canvas：
    // 按下/抬起只让按压层失效重绘，静态键面（按键底、字母、图标、阴影）不再整屏重画。
    Box(
        modifier = modifier
            .onSizeChanged { widthPx = it.width }
            .pointerInput(state.cancelToken) {
                val presses = HashMap<Long, Press>()
                val h = handler
                val currentKeys = { placedRef[0] ?: emptyList<PlacedKey>() }
                val cb = { cbRef[0]!! }
                try {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            for (change in event.changes) {
                                val id = change.id.value
                                val pos = change.position
                                val pressed = change.pressed
                                val was = change.previousPressed
                                if (pressed && !was) {
                                    onPointerDown(id, pos.x, pos.y, presses, currentKeys(), state, cb(), density, h)
                                } else if (!pressed && was) {
                                    onPointerUp(id, pos.x, pos.y, presses, currentKeys(), state, cb(), density, h)
                                } else if (pressed) {
                                    onPointerMove(id, pos.x, pos.y, presses, currentKeys(), state, cb(), density, h)
                                }
                                change.consume()
                            }
                        }
                    }
                } finally {
                    h.removeCallbacksAndMessages(null)
                    presses.clear()
                    state.pressedIds = emptySet()
                    state.previewKeyId = null
                }
            }
    ) {
        ComposeCanvas(Modifier.matchParentSize()) {
            val w = size.width.toFloat()
            val h = size.height.toFloat()
            drawKeyboardBase(drawContext.canvas.nativeCanvas, w, h, placed, state, density, paints)
        }
        ComposeCanvas(Modifier.matchParentSize()) {
            val w = size.width.toFloat()
            val h = size.height.toFloat()
            drawKeyboardPressedLayer(drawContext.canvas.nativeCanvas, w, h, placed, state, density, paints)
        }
    }
}

private class Press(
    var key: PlacedKey?,
    val downKey: PlacedKey?,
    val downX: Float,
    val downY: Float,
    var anchorX: Float,
    /** 落点在键间空隙时，把指针平移进最近键的偏移；后续 MOVE/UP 沿用 */
    val shiftX: Float = 0f,
    val shiftY: Float = 0f,
    var consumed: Boolean = false,
    var spaceMoved: Boolean = false,
    var swipeEligible: Boolean = false,
    val swipeText: StringBuilder? = null,
    var swipeDist: Float = 0f,
    var swipeLastX: Float = 0f,
    var swipeLastY: Float = 0f,
    var repeatCount: Int = 0,
    var holdRunnable: Runnable? = null,
    var repeatRunnable: Runnable? = null,
)

private fun pressId(k: PlacedKey): Long = k.key.id.toLong() + (k.top.toLong() shl 20)

private fun cancelPressTimers(p: Press, h: Handler) {
    p.holdRunnable?.let { h.removeCallbacks(it) }
    p.repeatRunnable?.let { h.removeCallbacks(it) }
    p.holdRunnable = null
    p.repeatRunnable = null
}

private fun onPointerDown(
    id: Long, x: Float, y: Float,
    presses: HashMap<Long, Press>,
    keys: List<PlacedKey>,
    state: ComposeInputState,
    cb: ComposeCallbacks,
    density: Float,
    h: Handler,
) {
    // 键间空隙不丢弃触摸：交给最近键，并记录把指针平移进该键的偏移
    val hit = locateKey(keys, x, y, { it.left }, { it.top }, { it.right }, { it.bottom })
    val key = hit?.item
    val letter = key != null && key.key.value.length == 1 && key.key.value[0] in 'a'..'z' && state.page == KeyboardUi.PAGE_LETTERS
    val p = Press(
        key = key, downKey = key, downX = x, downY = y, anchorX = x,
        shiftX = hit?.shiftX ?: 0f, shiftY = hit?.shiftY ?: 0f,
        swipeEligible = letter,
        swipeText = if (letter) StringBuilder().append(key!!.key.value) else null,
        swipeLastX = x, swipeLastY = y,
    )
    presses[id] = p
    state.pressedIds = presses.values.mapNotNull { it.key }.map { pressId(it) }.toSet()
    if (key != null && state.previewEnabled && key.key.style == CKeyStyle.LETTER && state.page != KeyboardUi.PAGE_EMOJI) {
        state.previewKeyId = pressId(key)
    }
    if (key != null) scheduleHold(id, p, state, cb, density, h)
}

private fun scheduleHold(
    id: Long, p: Press, state: ComposeInputState, cb: ComposeCallbacks, density: Float, h: Handler
) {
    val k = p.key ?: return
    when {
        k.key.value == KeyboardUi.KEY_SPACE -> {
            val r = Runnable {
                if (p.consumed) return@Runnable
                p.consumed = true
                state.previewKeyId = null
                cb.onLongPress()
            }
            p.holdRunnable = r
            h.postDelayed(r, 450L)
        }
        k.key.value == KeyboardUi.KEY_BACKSPACE -> {
            val r = Runnable {
                if (p.consumed) return@Runnable
                p.consumed = true
                var step = 0
                val repeater = object : Runnable {
                    override fun run() {
                        if (p.repeatRunnable !== this) return
                        cb.onKey(KeyboardUi.KEY_BACKSPACE)
                        val delay = (55L - step * 2L).coerceAtLeast(26L)
                        step++
                        h.postDelayed(this, delay)
                    }
                }
                p.repeatRunnable = repeater
                repeater.run()
            }
            p.holdRunnable = r
            h.postDelayed(r, 420L)
        }
        k.key.longSub != null -> {
            val r = Runnable {
                if (p.consumed) return@Runnable
                p.consumed = true
                cb.onKey(k.key.longSub)
            }
            p.holdRunnable = r
            h.postDelayed(r, 450L)
        }
    }
}

private fun onPointerMove(
    id: Long, x: Float, y: Float,
    presses: HashMap<Long, Press>,
    keys: List<PlacedKey>,
    state: ComposeInputState,
    cb: ComposeCallbacks,
    density: Float,
    h: Handler,
) {
    val p = presses[id] ?: return
    val hx = x + p.shiftX
    val hy = y + p.shiftY
    val held = p.key
    val current = if (held != null && held.contains(hx, hy)) held
        else locateKey(keys, hx, hy, { it.left }, { it.top }, { it.right }, { it.bottom })?.item
    val downKey = p.downKey
    // 退格左滑连删
    if (downKey?.key?.value == KeyboardUi.KEY_BACKSPACE) {
        val step = 14f * density
        var dx = x - p.anchorX
        if (!p.consumed) {
            if (dx <= -step) {
                cancelPressTimers(p, h)
                p.consumed = true
                p.key = downKey
                while (dx <= -step) {
                    cb.onKey(KeyboardUi.KEY_BACKSPACE)
                    p.anchorX -= step
                    dx += step
                }
                return
            } else if (dx < 0f && current !== downKey) return
        } else {
            var changed = false
            while (dx <= -step) {
                cb.onKey(KeyboardUi.KEY_BACKSPACE)
                p.anchorX -= step
                dx += step
                changed = true
            }
            if (changed) return
        }
    }
    // 字母区滑行输入
    if (p.swipeEligible && p.swipeText != null) {
        val sdx = x - p.swipeLastX
        val sdy = y - p.swipeLastY
        p.swipeDist += sqrt(sdx * sdx + sdy * sdy)
        p.swipeLastX = x
        p.swipeLastY = y
        val ch = current?.key?.value
        if (ch != null && ch.length == 1 && ch[0] in 'a'..'z') {
            val sb = p.swipeText
            if (sb.isEmpty() || sb[sb.length - 1] != ch[0]) sb.append(ch[0])
        }
        if (p.swipeDist >= 42f * density && (p.swipeText?.length ?: 0) >= 2) {
            if (!p.consumed) {
                p.consumed = true
                cancelPressTimers(p, h)
            }
            p.key = current
            return
        }
    }
    if (current !== p.key) {
        cancelPressTimers(p, h)
        p.key = current
        p.spaceMoved = false
        if (current != null && !p.consumed) {
            p.anchorX = x
            scheduleHold(id, p, state, cb, density, h)
        }
        state.pressedIds = presses.values.mapNotNull { it.key }.map { pressId(it) }.toSet()
        state.previewKeyId = if (current != null && state.previewEnabled &&
            current.key.style == CKeyStyle.LETTER && !p.consumed) pressId(current) else null
    } else if (current != null && current.key.value == KeyboardUi.KEY_SPACE && !p.consumed && !p.spaceMoved) {
        val step = 18f * density
        var dx = x - p.anchorX
        var moved = false
        while (dx > step) {
            cb.onCursorMove(1)
            p.anchorX += step
            dx -= step
            moved = true
        }
        while (dx < -step) {
            cb.onCursorMove(-1)
            p.anchorX -= step
            dx += step
            moved = true
        }
        if (moved) {
            p.spaceMoved = true
            cancelPressTimers(p, h)
        }
    }
}

private fun onPointerUp(
    id: Long, x: Float, y: Float,
    presses: HashMap<Long, Press>,
    keys: List<PlacedKey>,
    state: ComposeInputState,
    cb: ComposeCallbacks,
    density: Float,
    h: Handler,
) {
    val p = presses.remove(id) ?: return
    cancelPressTimers(p, h)
    val consumed = p.consumed
    val spaceMoved = p.spaceMoved
    val swipeTrace = if (consumed && p.swipeEligible) p.swipeText?.toString() else null
    val downKey = p.downKey
    val dx = x - p.downX
    val dy = y - p.downY
    val hx = x + p.shiftX
    val hy = y + p.shiftY
    val nearDown = dx * dx + dy * dy <= (16f * density) * (16f * density)
    var toDispatch: PlacedKey? = null
    if (!consumed) {
        val chosen = when {
            downKey?.key?.value == KeyboardUi.KEY_BACKSPACE && dx < 0f -> downKey
            downKey != null && nearDown -> downKey
            else -> locateKey(keys, hx, hy, { it.left }, { it.top }, { it.right }, { it.bottom })?.item
        }
        if (chosen != null && !(chosen.key.value == KeyboardUi.KEY_SPACE && spaceMoved)) toDispatch = chosen
    }
    state.pressedIds = presses.values.mapNotNull { it.key }.map { pressId(it) }.toSet()
    if (presses.isEmpty()) state.previewKeyId = null
    if (swipeTrace != null && swipeTrace.length >= 3) {
        state.previewKeyId = null
        cb.onSwipe(swipeTrace)
        return
    }
    if (toDispatch != null) {
        val key = toDispatch.key
        val kw = toDispatch.width
        val kh = toDispatch.height
        if (downKey === toDispatch && kw > 0f && kh > 0f && key.value.length == 1 && key.value[0] in 'a'..'z') {
            val tdx = (p.downX - toDispatch.cx) / kw
            val tdy = (p.downY - toDispatch.cy) / kh
            cb.onKeyTouch(key.value, tdx, tdy)
        }
        dispatchKey(key, downKey, toDispatch, state, cb)
    }
}

private fun dispatchKey(key: CKey, downKey: PlacedKey?, placed: PlacedKey, state: ComposeInputState, cb: ComposeCallbacks) {
    when (key.value) {
        KeyboardUi.KEY_SHIFT -> {
            val now = SystemClock.uptimeMillis()
            if (state.lastShiftTap != 0L && now - state.lastShiftTap < 320L) {
                state.capsLocked = !state.capsLocked
                state.shifted = false
                state.lastShiftTap = 0L
            } else if (state.capsLocked) {
                state.capsLocked = false
                state.shifted = false
            } else {
                state.shifted = !state.shifted
                state.lastShiftTap = now
            }
        }
        KeyboardUi.KEY_SYM, KeyboardUi.KEY_NUM -> state.setPageInternal(KeyboardUi.PAGE_NUM)
        KeyboardUi.KEY_SYMBOL -> state.setPageInternal(KeyboardUi.PAGE_SYMBOL)
        KeyboardUi.KEY_LETTERS -> state.setPageInternal(KeyboardUi.PAGE_LETTERS)
        else -> {
            var value = key.value
            if (state.page == KeyboardUi.PAGE_LETTERS && state.effectiveShift && key.upperValue != null) {
                value = key.upperValue
                if (!state.capsLocked) {
                    state.shifted = false
                    state.autoCaps = false
                }
            }
            cb.onKey(value)
        }
    }
}

private var ComposeInputState.lastShiftTap: Long
    get() = shiftTapHolder
    set(v) { shiftTapHolder = v }

private var shiftTapHolder: Long = 0L

private fun ComposeInputState.setPageInternal(p: Int) {
    if (page == p) return
    page = p
    shifted = false
    capsLocked = false
}

// ======================================================================
// 键盘绘制
// ======================================================================

private fun drawKeyboardBase(
    c: Canvas, w: Float, h: Float, keys: List<PlacedKey>, state: ComposeInputState, density: Float,
    paints: KeyboardPaints
) {
    val glass = state.glassMode
    val shiftOn = state.effectiveShift
    val keyPaint = paints.keyPaint
    val stroke = paints.stroke
    val textPaint = paints.textPaint
    val subPaint = paints.subPaint
    val labelPaint = paints.labelPaint
    val radius = (if (glass) 6f else 7.5f) * density
    val whiteGlassA = ((0.30f + 0.55f * state.glassOpacity) * 255f).toInt().coerceIn(60, 235)
    val whiteGlass = (whiteGlassA shl 24) or 0x00FFFFFF
    val blueGlassA = ((0.58f + 0.32f * state.glassOpacity) * 255f).toInt().coerceIn(150, 240)
    val blueGlass = (blueGlassA shl 24) or 0x007DA2E0
    val colorText = 0xFFE9E9E9.toInt()
    val colorSub = 0xFF7F7F7F.toInt()
    val colorGlassText = 0xFF151515.toInt()
    val colorGlassSub = 0xFF8A8A8A.toInt()

    for (pk in keys) {
        val k = pk.key
        val isShift = k.value == KeyboardUi.KEY_SHIFT && shiftOn
        if (glass) {
            keyPaint.color = when {
                isShift -> blueGlass
                k.style == CKeyStyle.ACTION && !state.actionEnabled -> 0xE0C7CBCF.toInt()
                k.style == CKeyStyle.ACTION -> blueGlass
                else -> whiteGlass
            }
            paints.shadowPaint.color = 0x16000000
            c.drawRoundRect(pk.left + 0.6f * density, pk.top + 1.0f * density, pk.right - 0.6f * density, pk.bottom + 1.4f * density, radius, radius, paints.shadowPaint)
            c.drawRoundRect(pk.left, pk.top, pk.right, pk.bottom, radius, radius, keyPaint)
        } else {
            keyPaint.color = when {
                isShift -> colorText
                k.style == CKeyStyle.ACTION && !state.actionEnabled -> 0xFF2A2A2A.toInt()
                k.style == CKeyStyle.ACTION -> 0xFF5789DA.toInt()
                else -> 0xFF2A2A2A.toInt()
            }
            c.drawRoundRect(pk.left, pk.top, pk.right, pk.bottom, radius, radius, keyPaint)
        }
        val fg = when {
            isShift -> 0xFFFFFFFF.toInt()
            k.style == CKeyStyle.ACTION && !state.actionEnabled -> if (glass) 0xFF8C9093.toInt() else 0xFFA8A8A8.toInt()
            glass -> colorGlassText
            else -> colorText
        }
        val kh = pk.height
        when {
            k.icon == CKeyIcon.SHIFT -> drawShiftIcon(c, pk, fg, stroke, density, paints.iconPath)
            k.icon == CKeyIcon.BACKSPACE -> drawBackspaceIcon(c, pk, fg, stroke, density, paints.iconPath)
            k.value == KeyboardUi.KEY_LANG -> drawLangKey(c, pk, state.chineseMode, glass, labelPaint, stroke, density)
            k.style == CKeyStyle.ACTION -> drawCenteredLabel(c, pk, k.label, fg, kh * 0.355f, labelPaint)
            k.sub != null -> {
                textPaint.color = fg
                textPaint.textSize = kh * 0.4375f
                val baseline = pk.top + kh * 0.7167f
                c.drawText(k.label, pk.cx, baseline, textPaint)
                subPaint.color = if (glass) colorGlassSub else colorSub
                subPaint.textSize = kh * 0.2083f
                val subCy = pk.top + kh * 0.198f
                val subBase = subCy - (subPaint.descent() + subPaint.ascent()) / 2f
                c.drawText(k.sub, pk.cx, subBase, subPaint)
            }
            else -> {
                val size = if (state.page == KeyboardUi.PAGE_NUM && k.label.length == 1 && k.label[0] in '0'..'9') kh * 0.50f else kh * 0.355f
                drawCenteredLabel(c, pk, k.label, fg, size, labelPaint)
            }
        }
        if (k.value == KeyboardUi.KEY_SHIFT && state.capsLocked) {
            keyPaint.color = if (shiftOn) 0xFFFFFFFF.toInt() else if (glass) colorGlassText else colorText
            c.drawCircle(pk.cx, pk.bottom - 9f * density, 1.8f * density, keyPaint)
        }
    }
}

/** 独立按压/预览层：只绘制当前按下的键和放大预览，不触碰静态键面缓存 */
private fun drawKeyboardPressedLayer(
    c: Canvas, w: Float, h: Float, keys: List<PlacedKey>, state: ComposeInputState, density: Float,
    paints: KeyboardPaints
) {
    val pressedIds = state.pressedIds
    val previewId = state.previewKeyId
    val hasPreview = state.previewEnabled && previewId != null && state.page != KeyboardUi.PAGE_EMOJI
    if (pressedIds.isEmpty() && !hasPreview) return
    val glass = state.glassMode
    val shiftOn = state.effectiveShift
    val keyPaint = paints.keyPaint
    val textPaint = paints.textPaint
    val radius = (if (glass) 6f else 7.5f) * density
    for (pk in keys) {
        if (!pressedIds.contains(pressId(pk))) continue
        val k = pk.key
        val isShift = k.value == KeyboardUi.KEY_SHIFT && shiftOn
        if (isShift) continue
        if (glass) {
            keyPaint.color = 0x24000000
            c.drawRoundRect(pk.left, pk.top, pk.right, pk.bottom, radius, radius, keyPaint)
        } else if (k.style == CKeyStyle.ACTION) {
            if (state.actionEnabled) {
                keyPaint.color = 0xFF4B7BCC.toInt()
                c.drawRoundRect(pk.left, pk.top, pk.right, pk.bottom, radius, radius, keyPaint)
            }
        } else {
            keyPaint.color = 0xFF3C3C3C.toInt()
            c.drawRoundRect(pk.left, pk.top, pk.right, pk.bottom, radius, radius, keyPaint)
            paints.pressedOverlayPaint.color = 0x22FFFFFF
            c.drawRoundRect(pk.left, pk.top, pk.right, pk.bottom, radius, radius, paints.pressedOverlayPaint)
        }
    }
    if (hasPreview) {
        val pk = keys.firstOrNull { pressId(it) == previewId && it.key.style == CKeyStyle.LETTER }
        if (pk != null && pk.key.label.isNotEmpty()) {
            val keyH = pk.height
            val pw = maxOf(pk.width * 1.12f, 48f * density)
            val ph = keyH * 1.16f
            val cx = pk.cx.coerceIn(pw / 2f + 4f * density, w - pw / 2f - 4f * density)
            var top = pk.top - ph - 6f * density
            if (top < 2f * density) top = pk.top + 2f * density
            paints.previewBgPaint.color = if (glass) 0xF2FFFFFF.toInt() else 0xFF3A3A3A.toInt()
            c.drawRoundRect(cx - pw / 2f, top, cx + pw / 2f, top + ph, 9f * density, 9f * density, paints.previewBgPaint)
            textPaint.color = if (glass) 0xFF151515.toInt() else 0xFFECECEC.toInt()
            textPaint.textSize = keyH * 0.52f
            val base = top + ph / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
            c.drawText(pk.key.label, cx, base, textPaint)
        }
    }
}

private fun drawCenteredLabel(c: Canvas, pk: PlacedKey, text: String, color: Int, size: Float, paint: Paint) {
    paint.color = color
    paint.textSize = size
    val baseline = pk.cy - (paint.descent() + paint.ascent()) / 2f
    c.drawText(text, pk.cx, baseline, paint)
}

private fun drawShiftIcon(c: Canvas, pk: PlacedKey, color: Int, paint: Paint, density: Float, path: Path) {
    val s = pk.height
    val head = s * 0.145f
    val stem = s * 0.062f
    val top = pk.cy - s * 0.150f
    val shoulder = pk.cy + s * 0.020f
    val bottom = pk.cy + s * 0.145f
    path.reset()
    path.moveTo(pk.cx, top)
    path.lineTo(pk.cx - head, shoulder)
    path.lineTo(pk.cx - stem, shoulder)
    path.lineTo(pk.cx - stem, bottom)
    path.lineTo(pk.cx + stem, bottom)
    path.lineTo(pk.cx + stem, shoulder)
    path.lineTo(pk.cx + head, shoulder)
    path.close()
    paint.color = color
    paint.strokeWidth = 1.6f * density
    c.drawPath(path, paint)
}

private fun drawBackspaceIcon(c: Canvas, pk: PlacedKey, color: Int, paint: Paint, density: Float, path: Path) {
    val s = pk.height
    val w = s * 0.185f
    val hh = s * 0.130f
    val tip = s * 0.062f
    path.reset()
    path.moveTo(pk.cx - w, pk.cy)
    path.lineTo(pk.cx - w + tip, pk.cy - hh)
    path.lineTo(pk.cx + w, pk.cy - hh)
    path.lineTo(pk.cx + w, pk.cy + hh)
    path.lineTo(pk.cx - w + tip, pk.cy + hh)
    path.close()
    paint.color = color
    paint.strokeWidth = 1.6f * density
    c.drawPath(path, paint)
    val xr = s * 0.058f
    val xCx = pk.cx + s * 0.012f
    c.drawLine(xCx - xr, pk.cy - xr, xCx + xr, pk.cy + xr, paint)
    c.drawLine(xCx + xr, pk.cy - xr, xCx - xr, pk.cy + xr, paint)
}

private fun drawLangKey(
    c: Canvas, pk: PlacedKey, chinese: Boolean, glass: Boolean,
    paint: Paint, stroke: Paint, density: Float
) {
    val kh = pk.height
    val active = if (chinese) "拼" else "英"
    val other = if (chinese) "英" else "拼"
    stroke.color = if (glass) 0x33000000 else 0xFF3A3A3A.toInt()
    stroke.strokeWidth = 1.3f * density
    val arcR = kh * 0.150f
    val arcCx = pk.cx + kh * 0.030f
    val arcCy = pk.cy - kh * 0.030f
    c.drawArc(arcCx - arcR, arcCy - arcR, arcCx + arcR, arcCy + arcR, -80f, 95f, false, stroke)
    paint.color = if (glass) 0xFF151515.toInt() else 0xFFE9E9E9.toInt()
    paint.textSize = kh * 0.320f
    c.drawText(active, pk.cx - kh * 0.119f, pk.cy - kh * 0.098f, paint)
    paint.color = if (glass) 0xCC666666.toInt() else 0xFF8C8C8C.toInt()
    paint.textSize = kh * 0.225f
    c.drawText(other, pk.cx + kh * 0.069f, pk.cy + kh * 0.144f, paint)
}
