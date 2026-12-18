package com.example.miniime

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
 * 工具栏、按键放大预览、滑行输入、长按连删都由这两个自绘 View 完成。
 */
class NativeInputView(context: Context) : ImeInputView(context) {

    private val density = resources.displayMetrics.density

    private val bar = CandidateBar(context).also { candidateBar ->
        candidateBar.onSelectListener = { index -> onSelectListener?.invoke(index) }
        candidateBar.onLongPressListener = { index -> onCandidateLongPressListener?.invoke(index) }
        candidateBar.onToolbarListener = { tool ->
            when (tool) {
                CandidateBar.TOOL_SETTINGS -> onToolbarListener?.invoke(CandidateUi.TOOL_SETTINGS)
                CandidateBar.TOOL_CLIPBOARD -> onToolbarListener?.invoke(CandidateUi.TOOL_CLIPBOARD)
                CandidateBar.TOOL_HIDE -> onToolbarListener?.invoke(CandidateUi.TOOL_HIDE)
            }
        }
    }

    private val keyboard = KeyboardView(context).also { kb ->
        kb.onKeyListener = KeyboardView.OnKeyListener { key -> onKeyListener?.invoke(key) }
        kb.onKeyTouchListener = { key, dx, dy -> onKeyTouchListener?.invoke(key, dx, dy) }
        kb.onLongPressListener = { onLongPressListener?.invoke() }
        kb.onCursorMoveListener = { dir -> onCursorMoveListener?.invoke(dir) }
        kb.onSwipeListener = { trace -> onSwipeListener?.invoke(trace) }
    }

    /** 剪贴板等覆盖面板宿主：盖在候选栏下方、键盘之上 */
    private val overlayHost = FrameLayout(context).apply { visibility = GONE }

    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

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
        root.addView(errorLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(keyboard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // 覆盖层与键盘同区域，默认空
        addView(overlayHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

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

    override fun setState(preedit: String, candidates: List<String>, prediction: Boolean) =
        bar.setState(preedit, candidates, prediction)

    override fun candidateAt(index: Int): String? = bar.candidateAt(index)

    /** 展开网格由 CandidateBar 自己处理（点击箭头就地展开并增高），这里无需额外动作。 */
    override fun setExpanded(expanded: Boolean) = Unit

    override fun cancelPendingInput() {
        keyboard.cancelPendingInput()
    }

    override fun setKeyboardHiddenForClipboard(hidden: Boolean) {
        keyboard.visibility = if (hidden) GONE else VISIBLE
        // 覆盖面板（剪贴板）只在键盘隐藏期间占据区域，避免空覆盖层挡住候选栏触摸
        overlayHost.visibility = if (hidden && overlayHost.childCount > 0) VISIBLE else GONE
    }

    override fun keyboardHeightPx(): Int = keyboard.height

    override fun attachOverlay(v: View) {
        overlayHost.removeAllViews()
        (v.parent as? ViewGroup)?.removeView(v)
        overlayHost.addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    // 内联自动填充建议条在原生实现中不支持（系统控件嵌入会改变候选栏尺寸），保持空实现。
    override fun beginInlineSuggestions() = Unit
    override fun addInlineSuggestionView(v: View) = Unit
    override fun clearInlineSuggestions() = Unit
}