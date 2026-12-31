package com.milanime

import android.content.Context
import android.os.Handler

/**
 * 空闲态本地助手协调器（邮箱后缀 / 算式结果）：从 [ImeService] 拆出的独立子系统。
 *
 * 只读光标前 ≤64 字符，用纯 Kotlin 策略计算候选；命中时临时切换候选栏，点选由 [select] 处理。
 * 不写盘、不联网、密码框不触发；未命中且不处于辅助态时不触碰候选栏，保留原本联想候选。
 */
class ImeIdleAssistController(
    private val context: Context,
    private val mainHandler: Handler,
    private val host: Host,
) {
    interface Host {
        val inputView: ImeInputView?
        val destroyed: Boolean
        val actionCommitPending: Boolean
        val composingNow: Boolean
        val clipboardOpen: Boolean
        val privateInput: Boolean
        val chineseMode: Boolean
        val hasInputConnection: Boolean
        fun readTextBeforeCursor(maxChars: Int): CharSequence?
        fun showAuxCandidates(candidates: List<String>)
        fun clearPresentation()
        fun updateActionEnabled()
        fun refreshCandidateBar()
        fun restoreIdleBar()
        fun deleteBeforeCursor(count: Int)
        fun trimContextHistory(count: Int)
        fun commitText(text: String)
        fun logAux(msg: String)
        fun refreshAux()
    }

    private var mode = MODE_NONE
    private var emailMatch: EmailSuffixPolicy.Match? = null
    private var arithmetic: ArithmeticResultPolicy.Result? = null
    private val refreshRunnable = Runnable { host.refreshAux() }

    val isActive: Boolean get() = mode != MODE_NONE

    fun clear() {
        mode = MODE_NONE
        emailMatch = null
        arithmetic = null
    }

    fun scheduleRefresh() {
        mainHandler.removeCallbacks(refreshRunnable)
        mainHandler.post(refreshRunnable)
    }

    fun cancelRefresh() {
        mainHandler.removeCallbacks(refreshRunnable)
    }

    fun refresh() {
        if (host.inputView == null) return
        if (host.destroyed || host.actionCommitPending || host.composingNow || host.clipboardOpen) {
            if (mode != MODE_NONE) { clear(); host.restoreIdleBar() }
            return
        }
        if (host.privateInput) {
            if (mode != MODE_NONE) { clear(); host.restoreIdleBar() }
            return
        }
        val before = host.readTextBeforeCursor(EmailSuffixPolicy.MAX_CONTEXT)
        if (Prefs.emailSuffixEnabled(context)) {
            val match = EmailSuffixPolicy.match(before)
            if (match != null) {
                mode = MODE_EMAIL
                emailMatch = match
                arithmetic = null
                host.showAuxCandidates(match.suffixes)
                return
            }
        }
        if (Prefs.arithmeticResultEnabled(context)) {
            val result = ArithmeticResultPolicy.evaluate(before)
            if (result != null) {
                mode = MODE_ARITH
                arithmetic = result
                emailMatch = null
                host.showAuxCandidates(listOf(result.label()))
                return
            }
        }
        if (mode != MODE_NONE) {
            clear()
            host.restoreIdleBar()
        }
    }

    /** 候选点击拦截：处于辅助态时消费点击（即使下标无效），否则返回 false 交回中文引擎候选。 */
    fun select(index: Int): Boolean {
        when (mode) {
            MODE_EMAIL -> {
                val match = emailMatch ?: return true
                val suffix = match.suffixes.getOrNull(index) ?: return true
                val rep = EmailSuffixPolicy.replacement(match, suffix) ?: return true
                if (!host.hasInputConnection) return true
                clear()
                host.deleteBeforeCursor(rep.deleteCount)
                host.trimContextHistory(rep.deleteCount)
                host.commitText(rep.insert)
                scheduleRefresh()
                host.logAux("邮箱后缀上屏 suffix=$suffix delete=${rep.deleteCount}")
                return true
            }
            MODE_ARITH -> {
                val result = arithmetic ?: return true
                if (index != 0) return true
                clear()
                host.commitText(result.commitText())
                scheduleRefresh()
                host.logAux("算式结果上屏 len=${result.value.length}")
                return true
            }
            else -> return false
        }
    }

    private companion object {
        const val MODE_NONE = 0
        const val MODE_EMAIL = 1
        const val MODE_ARITH = 2
    }
}
