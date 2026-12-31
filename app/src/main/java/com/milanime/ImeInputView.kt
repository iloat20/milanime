package com.milanime

import android.content.Context
import android.view.View
import android.widget.FrameLayout

/**
 * 输入视图统一接口。
 *
 * 输入法里有两套渲染实现（均为纯原生 View/Canvas，不依赖 Compose）：
 * 1. [NativeInputView]：默认的完整自绘键盘（液态玻璃键帽、可变槽宽候选栏、展开候选网格覆盖键区）；
 * 2. [SafeInputView]：极简原生兜底键盘，仅在完整外观测量/初始化异常时使用，
 *    保证键盘一定能弹出、能打字、能显示诊断状态。
 *
 * ImeService 只依赖本类，两套实现可以互相替换，切换不需要改服务逻辑。
 */
abstract class ImeInputView(context: Context) : FrameLayout(context) {
    var onKeyListener: ((String) -> Unit)? = null
    var onKeyTouchListener: ((key: String, dx: Float, dy: Float) -> Unit)? = null
    var onLongPressListener: (() -> Unit)? = null
    var onCursorMoveListener: ((Int) -> Unit)? = null
    var onSelectListener: ((Int) -> Unit)? = null
    var onSettingsClick: (() -> Unit)? = null
    var onClipboardClick: (() -> Unit)? = null
    var onHideClick: (() -> Unit)? = null
    var onQuickDeleteListener: (() -> Unit)? = null

    open fun applyPrefs() {}
    open fun setPage(p: Int) {}
    open fun currentPage(): Int = KeyboardUi.PAGE_LETTERS
    open fun setAutoCaps(on: Boolean) {}
    open fun setPanelBg(color: Int) {}
    open fun setGlassMode(on: Boolean) {}
    /** 切换深/浅色主题（透明磨砂模式下的键帽/文字配色由该状态决定） */
    open fun setDarkTheme(dark: Boolean) {}
    open fun setGlassOpacity(opacityPercent: Int) {}
    open fun setChineseMode(chinese: Boolean) {}
    open fun setActionLabel(label: String) {}
    open fun setActionEnabled(enabled: Boolean) {}
    open fun setMaxVisible(n: Int) {}
    open fun setCandTextSize(sp: Float) {}
    open fun setBackdropBlur(radiusPx: Float) {}
    open fun setWindowVisible(visible: Boolean) {}
    open fun setState(preedit: String, candidates: List<String>, prediction: Boolean = false, hint: String = "") {}
    /** 当前输入视图实际展示的预编辑原文（发送键兜底：即使 currentPreedit 被异步竞态清空也能取回原文） */
    open fun displayedPreedit(): String = ""
    open fun candidateAt(index: Int): String? = null
    open fun setExpanded(expanded: Boolean) {}
    open fun cancelPendingInput() {}
    open fun setKeyboardHiddenForClipboard(hidden: Boolean) {}
    open fun keyboardHeightPx(): Int = height
    open fun attachOverlay(v: View) {}
    open fun isPredictionShowing(): Boolean = false
    open fun dismissPrediction() {}
    open fun detachOverlay() {}
    open fun beginInlineSuggestions() {}
    open fun addInlineSuggestionView(v: View) {}
    open fun clearInlineSuggestions() {}
}