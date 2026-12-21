package com.milanime

/**
 * 按键按下时的放大预览气泡是否显示（纯策略，供 KeyboardView 与 JVM 单测共用）。
 *
 * 仅字母页的字母键显示气泡；数字九宫格页、表情页以及未开启预览时一律不画。
 * v0.9.132：小数字键盘（九宫格 1-9 / 0）按下不再弹出放大气泡，只保留按键按压高亮。
 */
object KeyPreviewPolicy {
    fun shouldShow(
        previewEnabled: Boolean,
        isLetterKey: Boolean,
        hasLabel: Boolean,
        page: Int,
    ): Boolean = previewEnabled && isLetterKey && hasLabel &&
        page != KeyboardUi.PAGE_NUM && page != KeyboardUi.PAGE_EMOJI
}