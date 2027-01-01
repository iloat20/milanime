package com.milanime

import android.util.Log
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/**
 * 语言切换 / 动作键 / 候选选择子系统：从 [ImeService] 拆出的交互控制器。
 *
 * 负责：
 * 1. [toggleLanguage]：中英切换时丢弃未完成组字、重置方案状态、异步同步预测开关与候选栏/动作键刷新；
 * 2. [performActionKey]：按 [ActionKeyCommitPolicy] 先上屏预编辑原文（门控旧快照与迟到光标回报），
 *    再执行编辑器动作/换行，并在完成时收拢组字与待提交态；
 * 3. [onSelect]/[selectCandidate]：空闲助手候选优先、异步 selectSnapshot 串行取词、本地联想词上屏与旧会话结果丢弃。
 */
class ImeActionController(
    private val host: Host,
) {
    interface Host {
        val destroyed: Boolean
        var chineseMode: Boolean
        val asciiLocked: Boolean
        var composingNow: Boolean
        var currentPreedit: String
        var lastCommittedToken: String
        var lastSelStart: Int
        val engineReady: Boolean
        val inputSessionToken: Long
        val inputConnection: InputConnection?
        val inputView: ImeInputView?
        val contextHistory: StringBuilder
        fun predictionAllowed(): Boolean
        fun effectivePreedit(): String
        fun hasInputText(): Boolean
        fun resetSchemeState()
        fun clearAuxState()
        fun restoreIdleCandidateBar()
        fun clearPresentation()
        fun invalidateSnapshots()
        fun invalidateEngineSnapshots()
        fun refreshCandidateBar()
        fun showLocalPredictions()
        fun updateActionEnabled()
        fun scheduleActionState()
        fun updateAutoCaps()
        fun applySnapshot(s: Array<String>, offset: Int = 0)
        fun engineIndex(display: Int): Int
        fun localWordAt(display: Int): String?
        fun commitText(text: String, fromScheme: Boolean = false)
        fun rememberTyped(preedit: String, text: String)
        fun selectIdleAssist(index: Int): Boolean
        fun closeClipboardIfOpen()
        fun cancelIdleAssistRefresh()
        fun isIdleAssistActive(): Boolean
        fun enginePost(block: () -> Unit)
        fun <T> enginePostResult(onMain: (Result<T>) -> Unit, block: () -> T)
        fun mainPost(block: () -> Unit)
        fun postDelayed(delayMs: Long, block: () -> Unit)
        fun logv(msg: () -> String)
    }

    var actionId: Int = EditorInfo.IME_ACTION_DONE
    var actionNeedsText: Boolean = false
    var actionCommitPending: Boolean = false
    var pendingActionToken: Int = 0
    var selectInFlight: Boolean = false

    /** 中/英切换：切换时丢弃未完成的拼音，避免中文拼音串带进英文模式 */
    fun toggleLanguage() {
        // v0.9.280：密码/邮箱/URI 等强制英文输入框内不允许切回中文组字
        if (host.asciiLocked) {
            host.logv { "当前输入框强制英文直输，忽略中英切换" }
            return
        }
        host.chineseMode = !host.chineseMode
        host.invalidateSnapshots()
        host.composingNow = false
        host.lastCommittedToken = ""
        host.resetSchemeState()
        host.clearAuxState()
        if (NativeBridge.isLoaded) {
            host.invalidateEngineSnapshots()
            val predictionWant = host.predictionAllowed()
            host.enginePost {
                try {
                    NativeBridge.reset()
                    // 英文模式/敏感输入框/手动关闭时关掉下一词预测（预测只对上屏汉字有意义），普通中文再开
                    NativeBridge.setPredictionAllowed(predictionWant)
                } catch (t: Throwable) { Log.w(TAG, "切换语言 reset 失败", t) }
            }
        }
        host.cancelIdleAssistRefresh()
        host.mainPost {
            if (!host.destroyed) {
                if (host.isIdleAssistActive()) host.clearAuxState()
                host.restoreIdleCandidateBar()
            }
        }
        host.inputView?.setChineseMode(host.chineseMode)
        host.lastSelStart = -1
        host.updateAutoCaps()
        host.refreshCandidateBar()
        host.logv { "输入语言: ${if (host.chineseMode) "中文(全拼)" else "英文"}" }
    }

    /**
     * 动作键：先把未上屏预编辑原文上屏（commitText 必须发生在任何 reset/动作之前），再触发编辑器动作。
     * v0.9.85 P0 修复：未选候选点发送时提交的是空串——改为按 ActionKeyCommitPolicy 显式快照原文并先行提交，
     * 无 EditorInfo action 时提交原文后再补换行。
     */
    fun performActionKey() {
        val ic = host.inputConnection
        if (ic == null) {
            Log.w(TAG, "performEditorAction: 无输入连接")
            return
        }
        // 可见预编辑原文快照：currentPreedit 可能被异步快照竞态清空，兜底读候选栏当前展示的 preedit
        val preeditNow = host.effectivePreedit()
        val composingEffective = host.composingNow || preeditNow.isNotBlank()
        val needSurrounding = preeditNow.isBlank() && !host.composingNow
        val plan = ActionKeyCommitPolicy.plan(
            preedit = preeditNow,
            composingNow = composingEffective,
            actionId = actionId,
            actionNeedsText = actionNeedsText,
            hasSurroundingText = needSurrounding && host.hasInputText()
        )
        if (plan == null) {
            // 空输入框的发送键为禁用态：不触发发送
            host.updateActionEnabled()
            return
        }
        val token = ++pendingActionToken
        ActionKeyCommitPolicy.execute(plan, object : ActionKeyCommitPolicy.Sink {
            override fun beginPendingCommit() {
                // 打开门控并作废在途快照代次（不 clear currentPreedit / 不 reset 引擎）
                actionCommitPending = true
                host.invalidateEngineSnapshots()
            }

            override fun commitPending(text: String) {
                // 必须走 commitText(原文)：原样字母/拼音串不被首选候选替换
                host.commitText(text)
                host.logv { "action 先上屏预编辑 len=${text.length}" }
            }

            override fun finishComposing() {
                // 显式结束组字，让编辑器把原文确认为已落盘文本（WebView/Compose 时序关键）
                try {
                    ic.finishComposingText()
                } catch (t: Throwable) {
                    Log.w(TAG, "finishComposingText 失败", t)
                }
            }

            override fun commitNewline() {
                if (token != pendingActionToken) return
                ic.commitText("\n", 1)
                host.logv { "上屏换行" }
            }

            override fun performEditorAction(actionId: Int) {
                if (host.destroyed || token != pendingActionToken) return
                if (host.inputConnection !== ic) {
                    host.logv { "action 取消：输入连接已切换" }
                    return
                }
                ic.performEditorAction(actionId)
                host.logv { "performEditorAction($actionId)" }
            }

            override fun finishPendingCommit() {
                if (token == pendingActionToken) actionCommitPending = false
                host.composingNow = false
                host.currentPreedit = ""
                host.clearPresentation()
                host.inputView?.setState("", emptyList())
                host.updateActionEnabled()
            }

            override fun resetEngine() {
                if (NativeBridge.isLoaded && host.engineReady) {
                    host.enginePost { try { NativeBridge.reset() } catch (_: Throwable) {} }
                    // 必须在 reset 之后再取快照（引擎队列 FIFO），避免旧组字快照把预编辑写回来
                    host.refreshCandidateBar()
                }
            }

            override fun schedule(delayMs: Long, block: () -> Unit) {
                // 主线程 postDelayed(24~48ms)：等编辑器把 commitText 写进自身文本缓冲之后再发动作
                host.postDelayed(delayMs) {
                    if (token == pendingActionToken) block()
                }
            }
        })
    }

    /** CandidateBar 的点击回调：选中第 index 个候选并上屏 */
    fun onSelect(index: Int) {
        host.closeClipboardIfOpen()
        // v0.9.232：空闲助手候选（邮箱后缀 / 算式结果）先于中文引擎候选处理
        if (host.selectIdleAssist(index)) return
        // v0.9.97：英文模式无候选栏，仅直上屏，不接受英文候选选择。
        if (!host.chineseMode) return
        if (!NativeBridge.isLoaded || !host.engineReady) return
        selectCandidate(index)
    }

    /** 异步取出 select 结果与选后快照：排在此前全部已接收按键之后，结果回主线程再上屏 */
    fun selectCandidate(displayIndex: Int) {
        if (!NativeBridge.isLoaded || !host.engineReady || selectInFlight) return
        val preeditForHistory = host.currentPreedit
        val session = host.inputSessionToken
        val index = host.engineIndex(displayIndex)
        if (index < 0) {
            val localWord = host.localWordAt(displayIndex)
            if (localWord != null) {
                host.rememberTyped(preeditForHistory, localWord)
                host.commitText(localWord)
                // 引擎里没有这条本地联想，选后丢弃旧联想态；随后按新词展示本地可衔接的下一词
                if (NativeBridge.isLoaded && host.engineReady) {
                    host.invalidateEngineSnapshots()
                    val ctx = host.contextHistory.toString()
                    host.enginePost {
                        try {
                            NativeBridge.reset()
                            NativeBridge.setRescoringContext(ctx)
                        } catch (_: Throwable) {}
                    }
                }
                host.composingNow = false
                host.showLocalPredictions()
                return
            }
            host.refreshCandidateBar()
            return
        }
        selectInFlight = true
        host.invalidateEngineSnapshots()
        host.enginePostResult({ res ->
            selectInFlight = false
            // 输入框/会话已切换：放弃旧会话选择结果，不把词错上屏到新输入框
            if (session != host.inputSessionToken) return@enginePostResult
            res.onFailure { t ->
                Log.w(TAG, "selectSnapshot 失败", t)
                host.refreshCandidateBar()
                return@enginePostResult
            }
            val s = res.getOrNull()
            if (s.isNullOrEmpty()) {
                host.refreshCandidateBar()
                return@enginePostResult
            }
            val text = s[0]
            if (text.isNotEmpty()) {
                host.rememberTyped(preeditForHistory, text)
                host.commitText(text)
            }
            host.applySnapshot(s, 1)
        }) { NativeBridge.selectSnapshot(index) }
    }

    private companion object {
        const val TAG = "milanime"
    }
}
