package com.milanime

import android.content.Context
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.util.Log

/**
 * 输入会话与输入框状态子系统：从 [ImeService] 拆出的生命周期/光标/动作键可用态控制器。
 *
 * 负责：
 * 1. onStartInput / onFinishInput 的会话清理、学习/模糊音/纠错模式同步、输入会话代次递增；
 * 2. onStartInputView 的可见态、隐私态、剪贴板监听与首屏刷新；
 * 3. onUpdateSelection 选区回声过滤、组字取消、英文自动大写与发送键可用态的 16ms 合并；
 * 4. 光标方向键与预编辑原文兜底（ActionKeyCommitPolicy）。
 */
internal class ImeInputSessionController(
    private val host: Host,
) {
    internal interface Host {
        val context: Context
        val destroyed: Boolean
        val inputView: ImeInputView?
        val inputConnection: InputConnection?
        val engineReady: Boolean
        val engineStarting: Boolean
        val contextHistory: StringBuilder
        val selectionEchoTracker: SelectionEchoTracker
        val localPredictor: LocalPredictor
        val localPredictorInitialized: Boolean
        val typedHistoryStore: TypedHistoryStore
        val typedHistoryInitialized: Boolean
        var privateInput: Boolean
        var inputViewVisible: Boolean
        var chineseMode: Boolean
        var asciiLocked: Boolean
        var composingNow: Boolean
        var currentPreedit: String
        var lastCommittedToken: String
        var actionId: Int
        var actionNeedsText: Boolean
        var actionCommitPending: Boolean
        var selectInFlight: Boolean
        var inputSessionToken: Long
        var localWordsByDisplay: Array<String?>?
        fun refreshCachedPrefs()
        fun applyEditorAction(attribute: EditorInfo?)
        fun applyLearningMode()
        fun applyFuzzyMode()
        fun applyAutocorrectMode()
        fun applyNeuralRerankMode()
        fun clearPendingKeys(resetOverflow: Boolean)
        fun cancelPredictionRefill()
        fun clearAuxState()
        fun invalidatePendingAction()
        fun clearCorrectionState()
        fun clearPresentation()
        fun resetSchemeState()
        fun schemeCursorMovedState()
        fun invalidateEngineSnapshots()
        fun refreshCandidateBar()
        fun scheduleIdleAssistRefresh()
        fun idleAssistActive(): Boolean
        fun unregisterClipboardListener()
        fun syncClipboardListener()
        fun clearInlineSuggestions()
        fun refreshNativeDiagnostics()
        fun syncTypedHistoryToEngine()
        fun enginePost(block: () -> Unit)
        fun postMain(block: () -> Unit)
        fun postMainDelayed(runnable: Runnable, delayMs: Long)
        fun removeMainCallbacks(runnable: Runnable)
        fun requestHideSelf()
        fun suppressStartView(): Boolean
        fun ensureBottomPaddingIfIdle()
        fun syncClipboardFromStore()
        fun captureClipboard()
        fun syncNightModeAndApply()
        fun applyInputPrefs(view: ImeInputView)
        fun startEngineIfNeeded()
        fun sendCursorKey(direction: Int)
        fun logv(msg: () -> String)
    }

    var lastSelStart: Int = -1
    private val autoCapsRunnable = Runnable { updateAutoCaps() }
    private val actionStateRunnable = Runnable { updateActionEnabled() }

    /** 当前输入框 inputType/imeOptions：v0.9.280 起用于自动大写判定与强制英文锁定 */
    private var currentInputType: Int = 0
    private var currentImeOptions: Int = 0

    /** 进入强制英文输入框前的用户语言；离开后恢复，避免密码/邮箱把用户中文模式永久改掉 */
    private var modeBeforeAsciiLock: Boolean? = null

    /** 窗口隐藏/服务销毁时取消待执行的 16ms 合并检查 */
    fun cancelPendingChecks() {
        host.removeMainCallbacks(autoCapsRunnable)
        host.removeMainCallbacks(actionStateRunnable)
    }

    /** 判断输入框是否属于不应学习/联想的敏感类型（密码、IME_FLAG_NO_PERSONALIZED_LEARNING） */
    fun isSensitiveInput(attribute: EditorInfo?): Boolean {
        if (attribute == null) return false
        return SensitiveInputPolicy.isSensitive(attribute.inputType, attribute.imeOptions)
    }

    private fun hintTags(attribute: EditorInfo?): List<String>? {
        val locales = attribute?.hintLocales
        return if (locales != null && !locales.isEmpty) {
            (0 until locales.size()).map { locales[it].toLanguageTag() }
        } else {
            null
        }
    }

    private fun hintedLanguage(attribute: EditorInfo?): Boolean? =
        HintLocalePolicy.resolve(hintTags(attribute), attribute?.inputType ?: 0, attribute?.imeOptions ?: 0)

    private fun setChineseMode(want: Boolean, note: String) {
        if (host.chineseMode == want) return
        host.chineseMode = want
        host.invalidateEngineSnapshots()
        host.composingNow = false
        host.inputView?.setChineseMode(host.chineseMode)
        host.logv { note }
    }

    /**
     * v0.9.280：密码/邮箱/URI/FORCE_ASCII 输入框强制英文直输（不走拼音组字与中文候选），
     * 进入时记住用户原语言，离开时恢复；被锁定的输入框内忽略手动中英切换。
     */
    private fun enforceEditorPolicy(attribute: EditorInfo?) {
        if (attribute != null) {
            currentInputType = attribute.inputType
            currentImeOptions = attribute.imeOptions
        } else {
            currentInputType = 0
            currentImeOptions = 0
        }
        val force = attribute != null && EditorTypePolicy.forceAscii(
            attribute.inputType,
            attribute.imeOptions,
            explicitChineseHint = hintedLanguage(attribute) == true
        )
        if (force) {
            if (modeBeforeAsciiLock == null) modeBeforeAsciiLock = host.chineseMode
            host.asciiLocked = true
            setChineseMode(false, "输入框类型强制英文: type=0x${attribute?.inputType?.toString(16)}")
        } else {
            host.asciiLocked = false
            val saved = modeBeforeAsciiLock
            if (saved != null) {
                modeBeforeAsciiLock = null
                setChineseMode(saved, "离开强制英文输入框，恢复语言: ${if (saved) "中文(全拼)" else "英文"}")
            }
        }
    }

    /**
     * 按 EditorInfo.hintLocales（及邮箱/URI/FORCE_ASCII 兜底）预切换中英文链路。
     * 只在进入新输入框（restarting=false）时应用，避免覆盖用户在同一输入框内手动切换的语言；
     * 密码/邮箱等强制英文输入框由 enforceEditorPolicy 锁定，不再被 hint 覆盖回中文。
     */
    private fun applyHintedLanguage(attribute: EditorInfo?, restarting: Boolean) {
        if (restarting || host.asciiLocked) return
        val want = hintedLanguage(attribute) ?: return
        setChineseMode(want, "hintLocales 预切换: ${if (want) "中文(全拼)" else "英文"}")
    }

    fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        // 敏感输入框（密码等）：关闭引擎学习与联想，且不上报任何上下文
        host.privateInput = isSensitiveInput(attribute)
        host.refreshCachedPrefs()

        // v0.9.280：先按输入框类型强制英文（密码/邮箱/URI），再按 hintLocales 预切换语言
        enforceEditorPolicy(attribute)
        applyHintedLanguage(attribute, restarting)
        // 切换输入框时丢弃上一次的未完成组字与联想上下文，避免拼音串/上下文带到新输入框
        host.contextHistory.setLength(0)
        host.lastCommittedToken = ""
        host.localWordsByDisplay = null
        host.clearPendingKeys(resetOverflow = true)
        host.cancelPredictionRefill()
        cancelPendingAction()
        host.clearAuxState()
        // 已初始化时只做轻量版本检查；首次加载已放到 initWorker 预热，避免 onStartInput 主线程读盘。
        if (host.localPredictorInitialized) host.localPredictor.reload()
        if (host.typedHistoryInitialized) host.typedHistoryStore.reload()
        lastSelStart = -1
        host.selectionEchoTracker.reset()
        host.composingNow = false
        host.clearCorrectionState()
        host.clearPresentation()
        if (NativeBridge.isLoaded) {
            host.inputSessionToken++
            host.resetSchemeState()
            host.selectInFlight = false
            host.invalidateEngineSnapshots()
            host.enginePost {
                try { NativeBridge.reset() } catch (t: Throwable) { Log.w(TAG, "输入框切换 reset 失败", t) }
                if (host.engineReady) try {
                    NativeBridge.setRescoringContext("")
                    NativeBridge.setContextPredictions(emptyArray())
                    NativeBridge.setCorrectionWords("", emptyArray())
                } catch (_: Throwable) {}
            }
            host.syncTypedHistoryToEngine()
            host.applyLearningMode()
            // inputSessionToken 已递增后再同步模式开关，避免刚发出的回包被旧会话校验丢弃
            host.applyFuzzyMode()
            host.applyAutocorrectMode()
        }
        // 根据输入框的 imeOptions 决定右下角动作键的文字与动作
        host.applyEditorAction(attribute)
        host.refreshCandidateBar()
        host.scheduleIdleAssistRefresh()
        host.logv { "onStartInput restarting=$restarting action=${host.actionId}" }
    }

    fun onFinishInput() {
        // 离开输入框：敏感态与可见态必须复位，并注销剪贴板监听，避免把密码框状态带到下一个输入框或后台持续采集
        host.inputViewVisible = false
        host.privateInput = false
        host.asciiLocked = false
        host.unregisterClipboardListener()
        // 离开输入框：丢弃未完成组字、上下文与候选栏，并取消旧会话的联想回填
        host.cancelPredictionRefill()
        cancelPendingAction()
        host.contextHistory.setLength(0)
        host.lastCommittedToken = ""
        lastSelStart = -1
        host.selectionEchoTracker.reset()
        host.composingNow = false
        host.resetSchemeState()
        host.clearPendingKeys(resetOverflow = false)
        host.clearPresentation()
        if (host.localPredictorInitialized) host.localPredictor.flush()
        if (host.typedHistoryInitialized) host.typedHistoryStore.flush()
        host.currentPreedit = ""
        if (NativeBridge.isLoaded) {
            host.inputSessionToken++
            host.selectInFlight = false
            host.invalidateEngineSnapshots()
            host.enginePost {
                try { NativeBridge.reset() } catch (t: Throwable) { Log.w(TAG, "离开输入框 reset 失败", t) }
                if (host.engineReady) try {
                    NativeBridge.setRescoringContext("")
                    NativeBridge.setContextPredictions(emptyArray())
                    NativeBridge.setCorrectionWords("", emptyArray())
                } catch (_: Throwable) {}
                host.refreshNativeDiagnostics()
            }
        }
        host.clearInlineSuggestions()
        host.clearAuxState()
        host.refreshCandidateBar()
        host.logv { "onFinishInput" }
    }

    fun onStartInputView(info: EditorInfo?) {
        if (host.suppressStartView()) {
            host.requestHideSelf()
            return
        }
        host.inputViewVisible = true
        if (info != null) {
            host.privateInput = isSensitiveInput(info)
            enforceEditorPolicy(info)
        }
        host.syncClipboardListener()
        CrashJournal.markStage(host.context, "ImeService.onStartInputView")
        if (host.engineReady) {
            host.applyFuzzyMode()
            host.applyAutocorrectMode()
        }
        host.clearInlineSuggestions()
        // 合并为一条主线程消息：视图挂到窗口后再量底部避让、同步词库与外观（少两次消息调度）
        host.postMain {
            host.ensureBottomPaddingIfIdle()
            host.syncClipboardFromStore()
            host.captureClipboard()
            host.refreshCachedPrefs()
            host.applyLearningMode()
            host.applyNeuralRerankMode()
            host.refreshCandidateBar()
            host.syncNightModeAndApply()
            host.inputView?.let { view ->
                host.applyInputPrefs(view)
            }
            applyInputType(info?.inputType)
            updateAutoCaps()
            updateActionEnabled()
            host.scheduleIdleAssistRefresh()
            host.startEngineIfNeeded()
        }
    }

    /** 输入框类型联动：纯数字/电话输入框自动切到九宫格数字键盘，其余回 26 键 */
    private fun applyInputType(type: Int?) {
        val kb = host.inputView ?: return
        val cls = type?.and(EditorInfo.TYPE_MASK_CLASS)
        if (cls == EditorInfo.TYPE_CLASS_NUMBER || cls == EditorInfo.TYPE_CLASS_PHONE) {
            kb.setPage(KeyboardUi.PAGE_NUM)
        } else {
            kb.setPage(KeyboardUi.PAGE_LETTERS)
        }
    }

    /**
     * 英文句首自动大写：光标前为空、换行或句末标点时打开。
     * getTextBeforeCursor 是跨进程调用，每次光标变化都同步查会拖慢输入：
     * 只在英文模式、光标位置真的变了才查，并合并到下一帧（16ms）。
     */
    fun onUpdateSelection(
        newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int,
    ) {
        // 发送键等待窗口：commitText/finishComposingText 引起的迟到光标回报绝不能取消组字或清空预编辑
        if (host.actionCommitPending) {
            if (newSelStart == newSelEnd) lastSelStart = newSelStart
            return
        }
        val echo = host.selectionEchoTracker.isEcho(newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (host.actionNeedsText) scheduleActionState()
        val prevSelStart = lastSelStart
        if (newSelStart == newSelEnd) lastSelStart = newSelStart
        // 命中预期回声：这是输入法自己编辑的迟到回报，直接忽略，绝不能让它取消刚开始的新组字
        if (echo) return
        // 用户真实移动了光标（非输入法提交后的回声）：刚上屏标点不再位于空格触发位置
        if (newSelStart != prevSelStart) {
            host.schemeCursorMovedState()
            // 光标移动后刷新邮箱/算式空闲候选（无组字时；密码框内部会跳过）
            if (!host.composingNow && host.idleAssistActive()) host.clearAuxState()
            if (!host.composingNow) host.scheduleIdleAssistRefresh()
        }
        if (host.chineseMode) {
            // 只有系统给出有效组字范围、且光标明确落到范围之外，才认为是用户真正移动光标并取消组字
            if (host.composingNow && host.selectionEchoTracker.isCursorOutsideRange(newSelStart, candidatesStart, candidatesEnd)) {
                cancelComposingForCursorMove()
            }
            return
        }
        if (newSelStart != newSelEnd || newSelStart == prevSelStart) return
        host.removeMainCallbacks(autoCapsRunnable)
        host.postMainDelayed(autoCapsRunnable, 16L)
    }

    /** 用户真实把光标移出组字范围：丢弃未完成拼音，避免旧组字悬挂在新光标位置 */
    private fun cancelComposingForCursorMove() {
        if (!host.chineseMode || !host.composingNow) return
        host.invalidateEngineSnapshots()
        host.composingNow = false
        host.currentPreedit = ""
        host.enginePost { NativeBridge.reset() }
        host.refreshCandidateBar()
        updateActionEnabled()
        host.logv { "光标移出组字范围，已取消组字" }
    }

    fun updateAutoCaps() {
        val kb = host.inputView ?: return
        if (host.chineseMode || host.privateInput ||
            !EditorTypePolicy.allowAutoCapitalize(currentInputType, currentImeOptions)) {
            kb.setAutoCaps(false)
            return
        }
        val before = try {
            host.inputConnection?.getTextBeforeCursor(1, 0)?.toString()
        } catch (_: Throwable) {
            null
        }
        val start = before.isNullOrEmpty() || before.last() in ".!?。！？\n"
        kb.setAutoCaps(start)
    }

    /** 空输入时禁用发送键：16ms 合并查询输入框文本，避免每次光标变化都跨进程查询 */
    fun scheduleActionState() {
        host.removeMainCallbacks(actionStateRunnable)
        host.postMainDelayed(actionStateRunnable, 16L)
    }

    fun hasInputText(): Boolean {
        val ic = host.inputConnection ?: return false
        return try {
            val before = ic.getTextBeforeCursor(1, 0)
            val after = ic.getTextAfterCursor(1, 0)
            !before.isNullOrEmpty() || !after.isNullOrEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    fun updateActionEnabled() {
        val kb = host.inputView ?: return
        // 兜底：currentPreedit 可能被异步快照竞态清空，而候选栏仍展示拼音/英文原文；
        // 此时发送键必须保持可用，否则用户点发送会被置灰拦截（v0.9.85 真机复现）。
        val shownPreedit = effectivePreedit()
        // 有可见预编辑/组字态时直接可用（顺带避免无谓的跨进程 hasInputText 查询）
        val enabled = !host.actionNeedsText || shownPreedit.isNotBlank() || host.composingNow || hasInputText()
        kb.setActionEnabled(enabled)
    }

    /** 当前要上屏的预编辑原文：优先 currentPreedit，空则兜底取候选栏实际展示的预编辑 */
    fun effectivePreedit(): String =
        ActionKeyCommitPolicy.resolvePreedit(host.currentPreedit, host.inputView?.displayedPreedit())

    /** 使尚未触发的延迟发送动作失效（切换输入框/离开输入框） */
    fun cancelPendingAction() {
        host.actionCommitPending = false
        host.invalidatePendingAction()
    }

    /** 空格滑动移光标：每次一格（左右方向键） */
    fun moveCursor(dir: Int) = host.sendCursorKey(dir)

    companion object {
        private const val TAG = "ImeSession"
    }
}
