package com.milaniem

/**
 * 动作键（发送 / 搜索 / 完成 / 回车…）的提交计划与执行顺序策略（纯 Kotlin，JVM 单测可覆盖）。
 *
 * 背景（v0.9.84 真机 bug）：预编辑态（如拼音 `shnjhcms` 或英文 `shipping`）未选候选直接点「发送」，
 * 编辑器收到的是空串。约定：**先把当前预编辑原文 commitText 上屏并 finishComposingText，
 * 再延迟到下一帧之后 performEditorAction**；若没有 EditorInfo action（IME_NULL / 回车键）则提交原文后再补 "\n"。
 *
 * v0.9.86 P0 根因修正（真机仍复现）：
 * - WebView / Compose 输入框在 performEditorAction 回调里读取自身文本状态，
 *   commitText 同一轮同步 performEditorAction 时应用侧可能还没把刚提交的文本写入缓冲区，
 *   导致发出空消息；因此在 commitText(pending) + finishComposingText() 之后，
 *   用主线程 postDelayed([ACTION_DISPATCH_DELAY_MS] ≈ 36ms) 再触发 performEditorAction，
 *   并把 finishPendingCommit / resetEngine 也延后到动作之后（等待期间保留预编辑状态与门控，旧快照不得回写）。
 * - 发送键置灰判定在提交原文之后不得再按周边文本为空拦截本次动作。
 */
object ActionKeyCommitPolicy {

    /** 与 android.view.inputmethod.EditorInfo.IME_NULL / IME_ACTION_UNSPECIFIED 对应（纯 JVM 常量） */
    const val ACTION_NEWLINE = 0

    /** commitText 原文 → performEditorAction 的主线程延迟（ms）：落在 24~48ms 安全窗，覆盖一帧以上 */
    const val ACTION_DISPATCH_DELAY_MS = 36L

    /** 允许的延迟窗口（ms），生产调度必须夹在这个范围 */
    const val MIN_DISPATCH_DELAY_MS = 24L
    const val MAX_DISPATCH_DELAY_MS = 48L

    /** 一次动作键的提交计划；null 表示被禁用态拦截（不产生任何提交/动作） */
    data class Plan(
        /** 需要先 commitText 上屏的预编辑原文（null 表示无未上屏预编辑） */
        val pendingText: String?,
        /** 需要触发的编辑器动作 id；仅 appendNewline=false 时有效 */
        val editorAction: Int,
        /** 无 EditorInfo action：提交原文后补换行 */
        val appendNewline: Boolean,
        /** commitText 之后延迟多少毫秒再 performEditorAction（换行场景为 0） */
        val dispatchDelayMs: Long = ACTION_DISPATCH_DELAY_MS
    )

    /**
     * 计算动作键计划。
     *
     * @param preedit 当前可见预编辑原文（拼音串 / 英文原样串；空白视为无）
     * @param composingNow 是否组字态
     * @param actionId 当前 EditorInfo 动作 id（ACTION_NEWLINE=无动作/换行）
     * @param actionNeedsText 发送键是否要求输入框非空才可发送
     * @param hasSurroundingText 输入框光标前后是否已有已上屏文本（仅在无预编辑时查询）
     */
    fun plan(
        preedit: String,
        composingNow: Boolean,
        actionId: Int,
        actionNeedsText: Boolean,
        hasSurroundingText: Boolean
    ): Plan? {
        // 有可见预编辑（组字态或仍有原文）→ 必须按原文上屏，绝不提交空串/首选候选。
        // v0.9.86 真机反馈：候选栏展示 a'b'c 是拼音音节分隔，发送时应还原为连续原文 abc：
        // pendingText 提交前去掉分隔撇号（展示仍保留 a'b'c）；shipping 等英文原词不受影响。
        val pending = if (composingNow || preedit.isNotBlank()) {
            sanitizePendingText(preedit).ifEmpty { null }
        } else null
        if (actionNeedsText && pending == null && !hasSurroundingText) return null
        val newline = actionId == ACTION_NEWLINE
        return Plan(
            pendingText = pending,
            editorAction = if (newline) 0 else actionId,
            appendNewline = newline,
            dispatchDelayMs = if (newline) 0L else ACTION_DISPATCH_DELAY_MS
        )
    }

    /**
     * 预编辑原文兜底：currentPreedit 可能被异步快照竞态清空，而候选栏仍展示原文；
     * 只要候选栏有可见预编辑（拼音/英文原词），就优先取它为待提交文本。
     */
    fun resolvePreedit(currentPreedit: String, displayedPreedit: String?): String =
        currentPreedit.ifBlank { displayedPreedit.orEmpty() }

    /**
     * 待提交原文清洗：去掉拼音音节分隔符撇号 `'`（如 a'b'c → abc、h'j'j'b → hjjb），
     * 其余字符（英文原词 shipping、夹撇号英文 don't → dont、数字/其他符号）原样保留。
     * 仅影响 commitText 的内容，候选栏/预编辑显示仍保留分隔形式。
     */
    fun sanitizePendingText(text: String): String =
        if (text.indexOf('\'') < 0) text else text.replace("'", "")

    /** 调度延迟夹取：保证落在 24~48ms，避免调用方传 0 退化成同步动作 */
    fun sanitizeDelayMs(requestedMs: Long): Long =
        requestedMs.coerceIn(MIN_DISPATCH_DELAY_MS, MAX_DISPATCH_DELAY_MS)

    /** 动作提交目标（生产由 InputConnection + ImeService 实现；测试用记录器断言调用顺序） */
    interface Sink {
        /** 作废在途引擎快照代次并打开状态门控（不清空 preedit/引擎文本） */
        fun beginPendingCommit()
        /** commitText(原文)：必须发生在任何 reset/动作之前 */
        fun commitPending(text: String)
        /** finishComposingText()：结束组字，确保原文被编辑器确认为已提交文本 */
        fun finishComposing()
        /** commitText("\n")：无 EditorInfo action 时补换行 */
        fun commitNewline()
        /** performEditorAction(actionId) */
        fun performEditorAction(actionId: Int)
        /** 提交完成后的状态收尾（清空组字/预编辑 UI） */
        fun finishPendingCommit()
        /** 重置引擎组字态（只能在动作之后） */
        fun resetEngine()
        /** 异步调度：生产 = mainHandler.postDelayed；测试 = 可控队列 */
        fun schedule(delayMs: Long, block: () -> Unit)
    }

    /**
     * 执行顺序：
     * - 有原文：begin → commitPending(原文) → finishComposing →
     *   换行：commitNewline → finish → reset（同步补换行，无需等编辑框动作）；
     *   动作：schedule(delay) { performEditorAction → finish → reset }。
     * - 无原文：直接换行或 performEditorAction（不重复 commit，不 reset）。
     */
    fun execute(plan: Plan, sink: Sink) {
        val pending = plan.pendingText
        if (pending == null) {
            if (plan.appendNewline) sink.commitNewline() else sink.performEditorAction(plan.editorAction)
            return
        }
        sink.beginPendingCommit()
        sink.commitPending(pending)
        sink.finishComposing()
        val finishAction = {
            if (plan.appendNewline) sink.commitNewline() else sink.performEditorAction(plan.editorAction)
            sink.finishPendingCommit()
            sink.resetEngine()
        }
        if (plan.appendNewline) {
            finishAction()
        } else {
            sink.schedule(sanitizeDelayMs(plan.dispatchDelayMs), finishAction)
        }
    }
}