package com.milanime

import android.content.Context
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.InputConnection

/**
 * 文本编辑与上下文子系统：从 [ImeService] 拆出的独立协调器。
 *
 * 负责：
 * 1. 上屏提交 [commitText]（外部提交通知、选区回声预期、本地下一词学习、64 字符上下文裁剪与重排同步）；
 * 2. 退格 [deleteBackward]（删除失败回退 DEL 键、按码点删除上下文、重算末尾汉语词并通知引擎）与上滑快删 [quickDeleteBeforeCursor]；
 * 3. 成对标点 [appendPairedClosing] / [stepOverPairedClosing]、方案替换 [replaceBeforeForScheme] 与光标前后文本读取；
 * 4. 上下文与本地记忆读写：\`contextHistory\`、\`lastCommittedToken\`、\`LocalPredictor\`、\`TypedHistoryStore\` 及引擎同步。
 */
class ImeTextController(
    private val host: Host,
) {
    interface Host {
        val context: Context
        val destroyed: Boolean
        val privateInput: Boolean
        val cachedLearning: Boolean
        val chineseMode: Boolean
        val engineReady: Boolean
        val inputSessionToken: Long
        val actionNeedsText: Boolean
        val inputConnection: InputConnection?
        var lastSelStart: Int
        var composingNow: Boolean
        var currentPreedit: String
        fun predictionAllowed(): Boolean
        fun expectCursorAfterCommit(cursor: Int, committedLength: Int)
        fun scheduleActionState()
        fun scheduleIdleAssistRefresh()
        fun clearAuxState()
        fun resetSchemeState()
        fun restoreIdleCandidateBar()
        fun invalidateEngineSnapshots()
        fun schemeExternalCommit()
        fun sendDeleteKeyEvent()
        fun enginePost(block: () -> Unit)
        fun logv(msg: () -> String)
    }

    /** 最近上屏的文字（最多保留 64 字符），供引擎做整句联想重排的上下文 */
    val contextHistory = StringBuilder()

    /** 最近上屏的汉语词（用于本地联想查找）；遇到标点/空格/英文或切换输入框时清空 */
    var lastCommittedToken: String = ""

    private val localPredictorLazy = lazy { LocalPredictor(host.context) }
    val localPredictor: LocalPredictor get() = localPredictorLazy.value
    val localPredictorInitialized: Boolean get() = localPredictorLazy.isInitialized()

    /** 首次使用时懒初始化（主线程只做 ≤300 条内存映射读取），避免后台预热竞态导致首次上屏记忆被丢弃 */
    private val typedHistoryLazy = lazy { TypedHistoryStore(host.context) }
    val typedHistoryStore: TypedHistoryStore get() = typedHistoryLazy.value
    val typedHistoryInitialized: Boolean get() = typedHistoryLazy.isInitialized()

    fun typedHistoryAllowed(): Boolean = !host.privateInput && host.cachedLearning

    fun typedHistoryLookup(preedit: String): String? = typedHistoryStore.lookup(preedit)

    fun localPredictions(limit: Int): List<String> {
        if (lastCommittedToken.isEmpty()) return emptyList()
        return localPredictor.predict(lastCommittedToken, limit)
    }

    /** 记录本次上屏的字/词：仅非敏感输入框且开启学习时记录 */
    fun rememberTyped(preedit: String, text: String) {
        if (preedit.isEmpty() || text.isEmpty() || !typedHistoryAllowed()) return
        typedHistoryStore.remember(preedit, text)
        if (NativeBridge.isLoaded && host.engineReady) {
            host.enginePost {
                try { NativeBridge.rememberTypedHistory(preedit, text) } catch (t: Throwable) {
                    Log.w(TAG, "同步已上屏记忆失败", t)
                }
            }
        }
    }

    /** 候选重排已迁入 Rust；引擎就绪时把当前上下文预测候选同步给 native */
    fun syncContextPredictionsToEngine() {
        if (!NativeBridge.isLoaded || !host.engineReady) return
        val preds = if (host.predictionAllowed() && lastCommittedToken.isNotEmpty()) {
            localPredictor.predict(lastCommittedToken, 12)
        } else {
            emptyList()
        }
        val arr = preds.toTypedArray()
        host.enginePost {
            try { NativeBridge.setContextPredictions(arr) } catch (t: Throwable) {
                Log.w(TAG, "同步上下文预测失败", t)
            }
        }
    }

    /** v0.9.149：已上屏记忆提升已迁入 Rust；把 memory 表全量同步给 native */
    fun syncTypedHistoryToEngine() {
        if (!NativeBridge.isLoaded || !host.engineReady) return
        val entries = try { typedHistoryStore.entries() } catch (t: Throwable) {
            Log.w(TAG, "读取已上屏记忆失败", t)
            emptyArray()
        }
        host.enginePost {
            try { NativeBridge.setTypedHistory(entries) } catch (t: Throwable) {
                Log.w(TAG, "同步已上屏记忆表失败", t)
            }
        }
    }

    /** 把文本提交到当前输入框，并同步上屏历史给引擎。fromScheme=true 表示由 Rust 方案脚本驱动，不再重置方案状态。 */
    fun commitText(text: String, fromScheme: Boolean = false) {
        if (!fromScheme) host.schemeExternalCommit()
        HidePolicy.onUserInteraction()
        val ic = host.inputConnection ?: return
        // 录制本次提交的预期光标：编辑器里的光标只受 commitText 影响（拼音显示在候选栏，不写入编辑器）
        if (host.lastSelStart >= 0) {
            host.expectCursorAfterCommit(host.lastSelStart, text.length)
        }
        ic.commitText(text, 1)
        if (host.actionNeedsText) host.scheduleActionState()
        if (text.isNotEmpty() && !host.privateInput) {
            // 本地下一词学习：仅记录连续汉语词对；标点/空格/英文等会断开上下文
            val curTok = LocalPredictor.normToken(text)
            if (curTok.isNotEmpty()) {
                val prevTok = lastCommittedToken
                if (prevTok.isNotEmpty() && host.cachedLearning) localPredictor.learn(prevTok, curTok)
                lastCommittedToken = curTok
            } else {
                lastCommittedToken = ""
            }
            appendContextHistoryText(text)
            syncRescoringContextToEngine()
        }
        host.logv { "上屏 chars=${text.length}" }
        // 空闲态重新判断邮箱后缀/算式结果；组字中由选词后的快照刷新接管
        if (!host.composingNow) host.scheduleIdleAssistRefresh()
    }

    /** 追加光标前上下文并裁剪到 64 个 UTF-16 单元（不切开代理对）。 */
    fun appendContextHistoryText(text: String) {
        if (host.privateInput || text.isEmpty()) return
        contextHistory.append(text)
        TextContextOps.trimToLastLimit(contextHistory)
    }

    /** 把当前光标前上下文与下一词预测同步给 Rust 重排器。 */
    fun syncRescoringContextToEngine() {
        if (host.privateInput || !NativeBridge.isLoaded || !host.engineReady) return
        val ctx = contextHistory.toString()
        host.enginePost { NativeBridge.setRescoringContext(ctx) }
        syncContextPredictionsToEngine()
    }

    /** 无组字时退格：优先删除光标前 1 个字符，个别编辑器不支持时退回发送 DEL 按键 */
    fun deleteBackward() {
        val ic = host.inputConnection ?: return
        // sendDownUpKeyEvents 是 InputMethodService 自身的方法（不是 InputConnection 的）
        if (!ic.deleteSurroundingText(1, 0)) {
            host.sendDeleteKeyEvent()
        }
        // 通知 Rust 学习状态机：刚上屏的文字被退格删除，删光后重打同一拼音换词可撤销上次学习。
        if (NativeBridge.isLoaded && host.engineReady && !host.privateInput) {
            host.enginePost {
                try { NativeBridge.noteBackspace() } catch (t: Throwable) {
                    Log.w(TAG, "通知退格撤销失败", t)
                }
            }
        }
        if (host.actionNeedsText) host.scheduleActionState()
        if (!host.privateInput && contextHistory.isNotEmpty()) {
            // 按码点删除：光标前是 emoji 等代理对时整体删掉两个 char
            TextContextOps.deleteLastCodePoint(contextHistory)
            // 退格后重算末尾汉语词，避免本地联想还停留在已删除的词上
            val token = TextContextOps.trailingHanToken(contextHistory)
            lastCommittedToken = if (token.isNotEmpty()) LocalPredictor.normToken(token) else ""
            if (NativeBridge.isLoaded && host.engineReady) {
                val ctx = contextHistory.toString()
                host.enginePost { NativeBridge.setRescoringContext(ctx) }
                syncContextPredictionsToEngine()
            }
        }
        if (!host.composingNow) host.scheduleIdleAssistRefresh()
    }

    /** 成对：自动补上后半个（Rust 已压栈）。newCursorPosition=0 让光标留在刚上屏的前半个后面。 */
    fun appendPairedClosing(closing: String, session: Long) {
        if (session != host.inputSessionToken || !host.chineseMode) return
        val ic = host.inputConnection ?: return
        val committed = try {
            ic.commitText(closing, 0)
        } catch (_: Throwable) {
            false
        }
        if (!committed) return
        HidePolicy.onUserInteraction()
        host.logv { "成对标点自动补后半" }
    }

    /** 成对：光标后仍是最内层后半个时，删后重写一次让光标跨过去（Rust 已核对并弹栈）。 */
    fun stepOverPairedClosing(closing: String): Boolean {
        val ic = host.inputConnection ?: return false
        val following = readTextAfterCursor(closing.length)
        if (following == null || !following.toString().startsWith(closing)) return false
        val previousCursor = host.lastSelStart
        try {
            ic.beginBatchEdit()
            try {
                if (!ic.deleteSurroundingText(0, 1)) return false
                if (previousCursor >= 0) {
                    host.expectCursorAfterCommit(previousCursor, closing.length)
                }
                if (!ic.commitText(closing, 1)) return false
            } finally {
                ic.endBatchEdit()
            }
        } catch (_: Throwable) {
            return false
        }
        if (host.lastSelStart >= 0) host.lastSelStart += closing.length
        lastCommittedToken = ""
        appendContextHistoryText(closing)
        syncRescoringContextToEngine()
        HidePolicy.onUserInteraction()
        host.logv { "成对标点跨过后半" }
        return true
    }

    /** 读取光标前最多 maxChars 个 UTF-16 单元；异常/无连接返回 null，由策略回退。 */
    fun readTextBeforeCursor(maxChars: Int): CharSequence? {
        val ic = host.inputConnection ?: return null
        return try { ic.getTextBeforeCursor(maxChars, 0) } catch (_: Throwable) { null }
    }

    /** 读取光标后最多 maxChars 个 UTF-16 单元；异常/无连接返回 null，成对标点不跨过。 */
    fun readTextAfterCursor(maxChars: Int): CharSequence? {
        val ic = host.inputConnection ?: return null
        return try { ic.getTextAfterCursor(maxChars, 0) } catch (_: Throwable) { null }
    }

    /** 删除光标前 1 个字符并写回 text；删除失败时写回 fallback（空格转换/双击空格的普通空格兜底）。 */
    fun replaceBeforeForScheme(text: String, fallback: String, expected: Char?) {
        val ic = host.inputConnection
        val deleted = if (ic == null) false else try { ic.deleteSurroundingText(1, 0) } catch (_: Throwable) { false }
        if (!deleted) {
            if (fallback.isNotEmpty()) commitText(fallback, fromScheme = true)
            return
        }
        if (host.lastSelStart > 0) host.lastSelStart--
        if (!host.privateInput && contextHistory.isNotEmpty()) {
            val last = contextHistory[contextHistory.length - 1]
            if (expected == null || last == expected) contextHistory.setLength(contextHistory.length - 1)
        }
        commitText(text, fromScheme = true)
    }

    fun trimContextHistory(count: Int) {
        if (host.privateInput || count <= 0 || contextHistory.isEmpty()) return
        TextContextOps.trimTail(contextHistory, count)
    }

    /** 退格上滑快删：不读文本内容，只按 4096 字符一批删除光标前文本，最多 256 轮。 */
    fun quickDeleteBeforeCursor() {
        if (!Prefs.quickDeleteEnabled(host.context)) return
        val ic = host.inputConnection ?: return
        HidePolicy.onUserInteraction()
        if (host.composingNow) {
            host.invalidateEngineSnapshots()
            host.enginePost { try { NativeBridge.reset() } catch (_: Throwable) {} }
            host.composingNow = false
            host.currentPreedit = ""
        }
        host.clearAuxState()
        host.resetSchemeState()
        var deletedAny = false
        try {
            for (round in 0 until 256) {
                val probe = try { ic.getTextBeforeCursor(1, 0) } catch (_: Throwable) { null }
                if (probe == null || probe.isEmpty()) break
                val beforeLen = try { ic.getTextBeforeCursor(4096, 0)?.length ?: 0 } catch (_: Throwable) { 0 }
                if (beforeLen <= 0) break
                ic.deleteSurroundingText(beforeLen, 0)
                deletedAny = true
                if (beforeLen < 4096) break
            }
        } catch (t: Throwable) {
            Log.w(TAG, "上滑快删失败", t)
        }
        if (deletedAny) {
            contextHistory.setLength(0)
            lastCommittedToken = ""
            host.lastSelStart = -1
            if (host.actionNeedsText) host.scheduleActionState()
            if (NativeBridge.isLoaded && host.engineReady && !host.privateInput) {
                host.enginePost {
                    try { NativeBridge.noteBackspace() } catch (_: Throwable) {}
                }
            }
            scheduleRescoringContext("")
            host.logv { "上滑快删完成" }
        }
        host.restoreIdleCandidateBar()
    }

    fun scheduleRescoringContext(ctx: String) {
        if (!NativeBridge.isLoaded || !host.engineReady) return
        host.enginePost {
            try { NativeBridge.setRescoringContext(ctx) } catch (_: Throwable) {}
        }
    }

    /** 清空上下文与上一上屏词（切换/离开输入框时调用）。 */
    fun clearContext() {
        contextHistory.setLength(0)
        lastCommittedToken = ""
    }

    private companion object {
        const val TAG = "milanime"
    }
}
