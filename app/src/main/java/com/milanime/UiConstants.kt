package com.milanime

/**
 * 键盘逻辑键名与分页常量（与具体 View 实现解耦，NativeInputView / SafeInputView / ImeService 共用）。
 * 原定义随实验性 ComposeInputView 一并存在于其文件尾部；v0.9.84 移除 Compose 路径后迁到这里。
 */
internal object KeyboardUi {
    const val PAGE_LETTERS = 0
    const val PAGE_NUM = 1
    const val PAGE_SYMBOL = 2
    const val PAGE_EMOJI = 3

    const val KEY_SPACE = " "
    const val KEY_BACKSPACE = "backspace"
    const val KEY_SHIFT = "shift"
    const val KEY_SYM = "sym"
    const val KEY_SYMBOL = "symbolpage"
    const val KEY_NUM = "num"
    const val KEY_NUM_DOT = "numdot"
    const val KEY_LETTERS = "letters"
    const val KEY_LANG = "lang"
    const val KEY_ACTION = "action"
}

/** 候选栏/工具栏的公共常量（由 NativeInputView 与 SafeInputView 共用）。 */
internal object CandidateUi {
    const val MAX_CANDIDATES = 40 // v0.9.101：每键最多 40 个候选（v0.9.86 曾为 80；与 Rust MAX_CANDIDATES 对齐）

    const val TOOL_SETTINGS = 0
    const val TOOL_CLIPBOARD = 1
    const val TOOL_HIDE = 2
}