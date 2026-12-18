package com.example.miniime

import android.content.Context
import android.view.View
import android.widget.FrameLayout

/**
 * 输入视图统一接口。
 *
 * 输入法里有两套渲染实现：
 * 1. [ComposeInputView]：Compose + Canvas 自绘的完整外观（液态玻璃键帽、可变槽宽候选栏）；
 * 2. [SafeInputView]：纯原生 View 的极简键盘，只用于「完整外观在本机起不来」时的兜底，
 *    保证键盘一定能弹出、能打字、能显示诊断状态。
 *
 * ImeService 只依赖本类，两套实现可以互相替换，切换不需要改服务逻辑。
 */
abstract class ImeInputView(context: Context) : FrameLayout(context) {
    var onKeyListener: ((String) -> Unit)? = null
    var onKeyTouchListener: ((key: String, dx: Float, dy: Float) -> Unit)? = null
    var onLongPressListener: (() -> Unit)? = null
    var onCursorMoveListener: ((Int) -> Unit)? = null
    var onSwipeListener: ((String) -> Unit)? = null
    var onSelectListener: ((Int) -> Unit)? = null
    var onCandidateLongPressListener: ((Int) -> Unit)? = null
    var onToolbarListener: ((Int) -> Unit)? = null

    open fun applyPrefs() {}
    open fun setPage(p: Int) {}
    open fun currentPage(): Int = KeyboardUi.PAGE_LETTERS
    open fun setAutoCaps(on: Boolean) {}
    open fun setPanelBg(color: Int) {}
    open fun setGlassMode(on: Boolean) {}
    open fun setGlassOpacity(opacityPercent: Int) {}
    open fun setChineseMode(chinese: Boolean) {}
    open fun setActionLabel(label: String) {}
    open fun setActionEnabled(enabled: Boolean) {}
    open fun setMaxVisible(n: Int) {}
    open fun setCandTextSize(sp: Float) {}
    open fun setBackdropBlur(radiusPx: Float) {}
    open fun setWindowVisible(visible: Boolean) {}
    open fun setState(preedit: String, candidates: List<String>, prediction: Boolean = false) {}
    open fun candidateAt(index: Int): String? = null
    open fun setExpanded(expanded: Boolean) {}
    open fun cancelPendingInput() {}
    open fun setKeyboardHiddenForClipboard(hidden: Boolean) {}
    open fun keyboardHeightPx(): Int = height
    open fun attachOverlay(v: View) {}
    open fun beginInlineSuggestions() {}
    open fun addInlineSuggestionView(v: View) {}
    open fun clearInlineSuggestions() {}
}