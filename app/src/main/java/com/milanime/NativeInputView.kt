package com.milanime

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 原生渲染输入视图：候选栏 + 键盘全部由 Canvas 自绘（[CandidateBar] + [KeyboardView]），
 * 不含 Jetpack Compose、不含 ViewTreeLifecycleOwner / SavedStateRegistry，
 * 因此不会出现「Restarter must be created only during owner's initialization stage」这类
 * 需要 View 树生命周期宿主的崩溃——输入法窗口本身不是一个 Activity，无法可靠提供该宿主。
 *
 * 外观与此前的 Compose 版一致（同一套绘制代码）：深色键帽、液态玻璃、展开候选网格、
 * 工具栏、按键放大预览、长按连删都由这两个自绘 View 完成。
 */
class NativeInputView(context: Context) : ImeInputView(context) {

    private val density = resources.displayMetrics.density

    private val bar = CandidateBar(context).also { candidateBar ->
        candidateBar.onSelectListener = CandidateBar.OnSelectListener { index -> onSelectListener?.invoke(index) }
        candidateBar.onLongPressListener = { index -> onCandidateLongPressListener?.invoke(index) }
        candidateBar.onSettingsClick = { onSettingsClick?.invoke() }
        candidateBar.onClipboardClick = { onClipboardClick?.invoke() }
        candidateBar.onHideClick = { onHideClick?.invoke() }
        candidateBar.onToolbarListener = { tool ->
            when (tool) {
                CandidateBar.TOOL_SETTINGS -> onSettingsClick?.invoke()
                CandidateBar.TOOL_CLIPBOARD -> onClipboardClick?.invoke()
                CandidateBar.TOOL_HIDE -> onHideClick?.invoke()
            }
        }
    }

    private val keyboard = KeyboardView(context).also { kb ->
        kb.onKeyListener = KeyboardView.OnKeyListener { key -> onKeyListener?.invoke(key) }
        kb.onKeyTouchListener = { key, dx, dy -> onKeyTouchListener?.invoke(key, dx, dy) }
        kb.onLongPressListener = { onLongPressListener?.invoke() }
        kb.onCursorMoveListener = { dir -> onCursorMoveListener?.invoke(dir) }
    }

    /** 覆盖层宿主：打开剪贴板时从顶边 0 铺满整块键盘区域（含原候选栏折叠区），默认 GONE */
    private val overlayHost = FrameLayout(context).apply { visibility = GONE; isClickable = true }

    /** 候选栏折叠高度（px）：键盘区顶边偏移；打开剪贴板时 overlay 归零盖住它 */
    private val foldedPx = bar.foldedHeightPx()

    /** 覆盖层 LayoutParams：打开剪贴板时 topMargin=0 且高度=整块内容高度（见 onMeasure） */
    private lateinit var overlayLp: FrameLayout.LayoutParams

    /** 底层内容列：诊断行 + 键盘；键区下推到折叠候选栏下方 */
    private val contentCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    /** 根 FrameLayout：底层内容列 → 上层候选栏 → 最上层覆盖宿主，三层互不顶高 */
    private val root = FrameLayout(context)

    private var currentPage = KeyboardUi.PAGE_LETTERS

    /** 完整外观不可用时的可视化诊断行（默认隐藏，仅在错误态显示） */
    private val errorLine = TextView(context).apply {
        visibility = GONE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setTextColor(0xFFFFB4A0.toInt())
        setPadding((10 * density).toInt(), (2 * density).toInt(), (10 * density).toInt(), (2 * density).toInt())
        background = GradientDrawable().apply { setColor(0xFF201010.toInt()) }
    }

    init {
        setBackgroundColor(0xFF050505.toInt())
        // 展开网格的覆盖高度 = 折叠栏 + 键区实测高，由候选栏在 onMeasure 里读取；
        // 不依赖父级 AT_MOST 上限（IME 窗口 WRAP_CONTENT，AT_MOST 可能是整屏高）。
        bar.expandedKeyboardHeight = { keyboard.height }
        // 底层：诊断行 + 键盘（键盘按自身 desired 高度撑开，不被权重压成 0 高）
        contentCol.addView(errorLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentCol.addView(keyboard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val contentLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        contentLp.topMargin = foldedPx
        root.addView(contentCol, contentLp)
        // 上层候选栏：折叠只占顶部一条；展开时自身测量为整个面板高度，盖住下方键区
        root.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // 覆盖层宿主：关闭时顶边对齐候选栏底部；打开剪贴板时 topMargin=0 铺满整块键盘区
        overlayLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        overlayLp.topMargin = foldedPx
        root.addView(overlayHost, overlayLp)
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /**
     * 防御性测量保底：IME 窗口 WRAP_CONTENT 下若链路异常把键盘量成 0 高，
     * 面板仍至少保留「候选栏 + 两行键高」的可用高度，并在诊断行输出，不静默通过。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val floor = minPanelHeightPx()
        if (measuredHeight < floor) {
            setMeasuredDimension(measuredWidth, resolveSize(floor, heightMeasureSpec))
            // 诊断只提示一次，并且 post 到下一帧：在 measure 里直接 setText 会 requestLayout，
            // 极端情况下会和测量互相触发形成死循环。
            if (!measureDiagShown && keyboard.visibility == VISIBLE && keyboard.height == 0) {
                measureDiagShown = true
                post { showErrorLine("键盘高度测量异常：键盘被量为 0 高") }
            }
        }
        // 剪贴板打开时：把覆盖层高度锁成「折叠栏 + 键区」的精确内容高度，
        // 这样面板在 IME WRAP_CONTENT 窗口里也能拿到 EXACTLY 高度，铺满整块键盘区、不把窗口顶高。
        if (overlayHost.visibility == VISIBLE) {
            val contentH = (contentCol.measuredHeight + foldedPx).coerceAtLeast(floor)
            if (overlayLp.height != contentH) {
                overlayLp.height = contentH
                overlayHost.layoutParams = overlayLp
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        } else if (overlayLp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
            overlayLp.height = ViewGroup.LayoutParams.MATCH_PARENT
            overlayHost.layoutParams = overlayLp
        }
    }

    /** 测量期诊断只输出一次 */
    private var measureDiagShown = false

    /** 保底高度（px）：候选栏折叠高度（紧凑 45.4dp）+ 两行键高（每行不低于 40dp） */
    private fun minPanelHeightPx(): Int =
        ((CandidateSpacing.foldedBarHeightDp() + 40f * 2f) * density).toInt().coerceAtLeast(1)

    fun showErrorLine(text: String) {
        errorLine.text = text
        errorLine.visibility = VISIBLE
    }

    // ---------------- ImeInputView ----------------

    override fun applyPrefs() {
        keyboard.applyPrefs()
    }

    override fun setPage(p: Int) {
        currentPage = p
        keyboard.setPage(p)
    }

    override fun currentPage(): Int = currentPage

    override fun setAutoCaps(on: Boolean) = keyboard.setAutoCaps(on)

    override fun setPanelBg(color: Int) {
        keyboard.setPanelBg(color)
        bar.setPanelBg(color)
    }

    override fun setGlassMode(on: Boolean) {
        keyboard.setGlassMode(on)
        bar.setGlassMode(on)
    }

    override fun setGlassOpacity(opacityPercent: Int) = keyboard.setGlassOpacity(opacityPercent)

    override fun setChineseMode(chinese: Boolean) = keyboard.setChineseMode(chinese)

    override fun setActionLabel(label: String) = keyboard.setActionLabel(label)

    override fun setActionEnabled(enabled: Boolean) = keyboard.setActionEnabled(enabled)

    override fun setMaxVisible(n: Int) = bar.setMaxVisible(n)

    override fun setCandTextSize(sp: Float) = bar.setCandTextSize(sp)

    override fun setBackdropBlur(radiusPx: Float) = bar.setBackdropBlur(radiusPx)

    override fun setWindowVisible(visible: Boolean) = bar.setWindowVisible(visible)

    override fun setState(preedit: String, candidates: List<String>, prediction: Boolean, hint: String) {
        bar.setState(preedit, candidates, prediction, hint)
        // v0.9.131：候选/拼音落到主线程后，键盘把上一次字母抬起挂起的“清高亮”一起 invalidate，
        // 与候选栏更新合并到同一帧，单键从 3 帧降为 2 帧（按下反馈 + 抬起/候选更新）。
        keyboard.onCandidateStateUpdated()
    }

    override fun candidateAt(index: Int): String? = bar.candidateAt(index)

    /** 展开网格由 CandidateBar 自己处理（点击箭头就地展开为覆盖层，占住键区高度，不顶高窗口）。 */
    override fun setExpanded(expanded: Boolean) = Unit

    override fun cancelPendingInput() {
        keyboard.cancelPendingInput()
    }

    override fun setKeyboardHiddenForClipboard(hidden: Boolean) {
        // 不再把候选栏/键盘置 INVISIBLE（用户看到「键盘下去又上来」的来源）。
        // 保留键盘/候选栏 VISIBLE 于下层，由完全不透明的 ClipboardPanel 整块覆盖；
        // overlayHost 打开时 topMargin=0 且高度由 onMeasure 锁成内容全高（折叠栏+键区）。
        if (keyboard.visibility != VISIBLE) keyboard.visibility = VISIBLE
        if (bar.visibility != VISIBLE) bar.visibility = VISIBLE
        val targetTop = if (hidden) 0 else foldedPx
        if (overlayLp.topMargin != targetTop) {
            overlayLp.topMargin = targetTop
            overlayHost.layoutParams = overlayLp
        }
        overlayHost.visibility = if (hidden && overlayHost.childCount > 0) VISIBLE else GONE
        if (hidden && overlayHost.childCount > 0) {
            overlayHost.bringToFront()
            (overlayHost.getChildAt(0))?.bringToFront()
        }
        root.requestLayout()
        overlayHost.requestLayout()
        root.invalidate()
    }

    /** 候选栏当前实际展示的预编辑原文（发送键/禁用判定兜底：异步快照竞态时 currentPreedit 可能被清空） */
    override fun displayedPreedit(): String = bar.currentPreeditText()

    override fun keyboardHeightPx(): Int = keyboard.height

    override fun attachOverlay(v: View) {
        overlayHost.removeAllViews()
        (v.parent as? ViewGroup)?.removeView(v)
        overlayHost.addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // 先挂载；由 openClipboard 显式置 VISIBLE + bringToFront + setKeyboardHiddenForClipboard(true) 打开覆盖层，
        // overlayHost 始终 topMargin=0 覆盖全高，底层键盘保持 VISIBLE，由不透明面板整块覆盖。
    }

    override fun isPredictionShowing(): Boolean = bar.isPredictionShowing()
    override fun dismissPrediction() { setState("", emptyList()) }
    override fun detachOverlay() {
        overlayHost.removeAllViews()
        overlayHost.visibility = GONE
    }

    // 内联自动填充建议条在原生实现中不支持（系统控件嵌入会改变候选栏尺寸），保持空实现。
    override fun beginInlineSuggestions() = Unit
    override fun addInlineSuggestionView(v: View) = Unit
    override fun clearInlineSuggestions() = Unit
}