package com.milanime

/**
 * 动作键（发送/搜索/完成/下一项/回车）提交判定的纯策略：不依赖 Android 框架，可直接 JVM 单测。
 *
 * 背景：拼音/原样英文预编辑串在 composing text 里，`getTextBeforeCursor` / `getTextAfterCursor`
 * 不一定能读到带 composing span 的文本；只看周边文本会把「有预编辑、但输入框其余位置为空」
 * 的场景误判成空输入，导致发送键置灰、点击动作无响应。
 */
object ActionCommitPolicy {

    /**
     * 动作键是否应保持可用。
     *
     * @param preedit 当前未上屏的预编辑原文（拼音串 / 原样英文字母数字符号串）
     * @param composingNow 是否处于组字（composing）态
     * @param hasSurroundingText 输入框光标前后是否已有已上屏文本
     */
    fun shouldEnableAction(preedit: String, composingNow: Boolean, hasSurroundingText: Boolean): Boolean {
        return hasSurroundingText || composingNow || preedit.isNotBlank()
    }

    /**
     * 点动作键时需要先上屏的预编辑原文；无未上屏预编辑时返回 null（直接走编辑器动作）。
     *
     * 返回预编辑原文而不是引擎首选候选：原样字母串（如 "shipping"）必须按原文提交，
     * 避免被中文候选词替换；空预编辑（含纯空白）返回 null，不产生多余提交。
     */
    fun textToCommitOnAction(preedit: String, hasComposing: Boolean): String? {
        if (!hasComposing) return null
        return preedit.ifBlank { null }
    }
}
