package com.milanime

import android.util.Log
import android.view.inputmethod.EditorInfo

/**
 * 辅助文本上屏 / 字母入队 / 编辑器动作子系统：从 [ImeService] 拆出的独立控制器。
 *
 * 负责：
 * 1. [pushLetter]：字母推给引擎线程异步解码，中文模式乐观标记组字态；
 * 2. [commitAuxiliaryText]：中文组字中上屏标点/数字/符号时，先 FIFO 选首选收拢组字再提交辅助文本，
 *    处理剩余字母 reset、旧会话结果丢弃与成对闭合压栈；
 * 3. [applyEditorAction]：解析 EditorInfo 动作，维护多行/发送键可用态与按钮文案。
 */
class ImeAuxTextController(
    private val host: Host,
) {
    interface Host {
        val chineseMode: Boolean
        var composingNow: Boolean
        var currentPreedit: String
        val inputSessionToken: Long
        val inputView: ImeInputView?
        fun pushSnapshotAsync(key: String)
        fun engineIndex(display: Int): Int
        fun invalidateEngineSnapshots()
        fun enginePost(block: () -> Unit)
        fun <T> enginePostResult(onMain: (Result<T>) -> Unit, block: () -> T)
        fun rememberTyped(preedit: String, text: String)
        fun commitText(text: String, fromScheme: Boolean = false)
        fun applySnapshot(s: Array<String>, offset: Int = 0)
        fun clearPresentation()
        fun updateActionEnabled()
        fun appendPairedClosing(closing: String, session: Long)
        fun scheduleActionState()
        fun setMultiline(value: Boolean)
        fun setActionId(value: Int)
        fun setActionNeedsText(value: Boolean)
        fun actionLabel(action: Int): String
        fun logWarn(message: String, t: Throwable)
    }

    /** 把一个字母推给引擎：词典查询/解码在 milanime-engine 线程异步完成，主线程不等待 */
    fun pushLetter(c: Char) {
        // 乐观标记组字态，保证紧接着的空格/退格/标点按键能按组字语义进入引擎队列（顺序由单线程队列保证）
        if (host.chineseMode) host.composingNow = true
        host.pushSnapshotAsync(LETTER_KEYS[c - 'a'])
    }

    /**
     * 上屏标点 / 数字 / 符号等辅助文本：若中文模式正在组字，先一次 JNI 选中首选上屏并收拢组字，
     * 再提交辅助文本，避免「标点跑到首选词前面」或拼音组字一直悬挂。
     * v0.9.234：空格转换/成对压栈状态由 Rust scheme 预先记好，这里只执行实际输入连接操作。
     */
    fun commitAuxiliaryText(text: String, pairedClosing: String? = null) {
        if (host.chineseMode && host.composingNow) {
            val preeditBefore = host.currentPreedit
            val session = host.inputSessionToken
            val first = host.engineIndex(0).coerceAtLeast(0)
            host.invalidateEngineSnapshots()
            // 异步收拢：selectSnapshot 与此前已接收按键严格 FIFO；若仍有剩余字母同任务内 reset，再回主线程上屏标点
            host.enginePostResult({ res ->
                if (session != host.inputSessionToken) return@enginePostResult
                var staleDiscarded = false
                res.onSuccess { s ->
                    if (s.isNotEmpty()) {
                        if (s[0].isNotEmpty()) {
                            host.rememberTyped(preeditBefore, s[0])
                            host.commitText(s[0], fromScheme = true)
                        }
                        // s[1]=="1" 表示选首选后仍有剩余字母，引擎已在任务内 reset 丢弃；
                        // 此时旧快照仍带剩余组字，不能回写到候选栏，否则标点之后会残留过期拼音候选
                        staleDiscarded = s.size > 1 && s[1] == "1"
                        if (!staleDiscarded) host.applySnapshot(s, 1)
                    }
                }.onFailure { t ->
                    Log.w(TAG, "收拢组字失败", t)
                    staleDiscarded = true
                    host.enginePost { try { NativeBridge.reset() } catch (_: Throwable) {} }
                }
                if (staleDiscarded) {
                    host.composingNow = false
                    host.currentPreedit = ""
                    host.clearPresentation()
                    host.inputView?.setState("", emptyList())
                    host.updateActionEnabled()
                }
                host.composingNow = false
                host.commitText(text, fromScheme = true)
                if (pairedClosing != null) host.appendPairedClosing(pairedClosing, session)
            }) {
                val s = NativeBridge.selectSnapshot(first)
                if (s.size > 1 && s[1] == "1") {
                    // 选首选后仍有剩余字母：同任务内 reset 丢弃余下拼音，避免组字悬挂到标点之后
                    NativeBridge.reset()
                }
                s
            }
            return
        }
        host.commitText(text, fromScheme = true)
        if (pairedClosing != null) host.appendPairedClosing(pairedClosing, host.inputSessionToken)
    }

    /** 从 EditorInfo 取动作并同步到键盘右下角按钮 */
    fun applyEditorAction(attribute: EditorInfo?) {
        val raw = (attribute?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val type = attribute?.inputType ?: 0
        val multiline = (type and EditorInfo.TYPE_MASK_CLASS) == EditorInfo.TYPE_CLASS_TEXT &&
            (type and EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        host.setMultiline(multiline)
        // 多行输入框或未指定动作：动作键变成「换行」，插入换行符
        if (multiline || raw == EditorInfo.IME_NULL) {
            host.setActionId(EditorInfo.IME_NULL)
            host.setActionNeedsText(false)
            host.inputView?.setActionLabel(host.actionLabel(EditorInfo.IME_NULL))
            host.inputView?.setActionEnabled(true)
            return
        }
        val action = when (raw) {
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_NEXT,
            EditorInfo.IME_ACTION_PREVIOUS,
            EditorInfo.IME_ACTION_DONE -> raw
            // 未指定 / NONE 一律按「完成」处理
            else -> EditorInfo.IME_ACTION_DONE
        }
        host.setActionId(action)
        host.setActionNeedsText(action == EditorInfo.IME_ACTION_SEND && !multiline)
        host.inputView?.setActionLabel(host.actionLabel(action))
        host.scheduleActionState()
    }

    companion object {
        private const val TAG = "ImeAuxText"
        private val LETTER_KEYS = Array(26) { ('a' + it).toString() }
    }
}
