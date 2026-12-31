package com.milanime

import android.os.SystemClock
import android.util.Log

/**
 * 按键方案子系统：从 [ImeService] 拆出的 Rust 输入方案状态机宿主入口。
 *
 * 负责按键入口 [onKey] 的上下文收集（光标前后文本、模式与偏好位、会话代次）、schemeKey JNI 调用耗时计量、
 * 方案命令脚本顺序执行（组字/选首选/上屏/辅助文本/成对跨过/退格/删除替换）以及 schemeReset/schemeCursorMoved/
 * schemeExternalCommit 三个主线程同步 JNI 入口与异常兜底。
 */
class ImeSchemeController(
    private val host: Host,
) {
    interface Host {
        val chineseMode: Boolean
        var composingNow: Boolean
        var currentPreedit: String
        val cachedSmartPunct: Boolean
        val cachedPairedPunct: Boolean
        val cachedCornerQuotes: Boolean
        val cachedSpaceConvert: Boolean
        val cachedDoubleSpace: Boolean
        val engineReady: Boolean
        val inputSessionToken: Long
        val inputView: ImeInputView?
        fun readTextBeforeCursor(maxChars: Int): CharSequence?
        fun readTextAfterCursor(maxChars: Int): CharSequence?
        fun toggleLanguage()
        fun performActionKey()
        fun clearPreKeyState()
        fun closeClipboardIfOpen()
        fun handleNotReadyKey(key: String)
        fun recordSchemeJni(ms: Double)
        fun clearCorrectionState()
        fun pushSnapshotAsync(key: String)
        fun selectCandidate(displayIndex: Int)
        fun commitText(text: String, fromScheme: Boolean = false)
        fun pushLetter(c: Char)
        fun commitAuxiliaryText(text: String, pairedClosing: String? = null)
        fun replaceBeforeForScheme(text: String, fallback: String, expected: Char?)
        fun deleteBackward()
        fun stepOverPairedClosing(closing: String): Boolean
        fun dismissPrediction()
        fun logv(msg: () -> String)
    }

    fun onKey(key: String) {
        HidePolicy.onUserInteraction()
        host.logv { "onKey len=${key.length}" }
        host.clearPreKeyState()
        host.closeClipboardIfOpen()

        // 中/英切换（不依赖引擎，冷启动期间也立即生效）
        if (key == KeyboardUi.KEY_LANG) {
            host.toggleLanguage()
            return
        }
        // 动作键：发送 / 搜索 / 前往 / 完成…
        if (key == KeyboardUi.KEY_ACTION) {
            host.performActionKey()
            return
        }
        if (!NativeBridge.isLoaded || !host.engineReady) {
            host.handleNotReadyKey(key)
            return
        }
        // v0.9.234：按键方案状态机（全拼路由/标点映射/空格转换/成对/重复/双击空格）全部在 Rust。
        // 宿主只收集光标上下文与偏好标志、送键、顺序执行返回命令。
        val single = key.length == 1
        val letter = single && (key[0] in 'a'..'z' || key[0] in 'A'..'Z')
        val needContext = key == KeyboardUi.KEY_SPACE || (single && !letter)
        val before = if (needContext) host.readTextBeforeCursor(2)?.toString().orEmpty() else ""
        val after = if (needContext) host.readTextAfterCursor(1)?.toString().orEmpty() else ""
        val commands = try {
            measureSchemeJni {
                NativeBridge.schemeKey(
                    key = key,
                    flags = schemeFlags(),
                    before = before,
                    after = after,
                    nowMs = SystemClock.uptimeMillis(),
                    session = host.inputSessionToken,
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "输入方案状态机失败 key.len=${key.length}", t)
            schemeFallback(key)
            return
        }
        executeSchemeCommands(commands)
    }

    /** 组装 Rust 输入方案状态机所需的上下文位：模式/偏好/组字/联想态。 */
    private fun schemeFlags(): Int {
        var f = 0
        if (host.chineseMode) f = f or 1
        if (host.cachedSmartPunct) f = f or 2
        if (host.cachedPairedPunct) f = f or 4
        if (host.cachedCornerQuotes) f = f or 8
        if (host.cachedSpaceConvert) f = f or 16
        if (!host.chineseMode || host.cachedDoubleSpace) f = f or 32
        if (host.composingNow) f = f or 64
        if (host.inputView?.isPredictionShowing() == true) f = f or 128
        return f
    }

    /** 极简兜底：仅当 JNI 调用异常（不应发生）时保证字母/空格/退格仍可用。 */
    private fun schemeFallback(key: String) {
        when {
            key == KeyboardUi.KEY_SPACE -> host.commitText(" ", fromScheme = true)
            key == KeyboardUi.KEY_BACKSPACE -> {
                if (host.chineseMode && host.composingNow) host.pushSnapshotAsync(KeyboardUi.KEY_BACKSPACE) else host.deleteBackward()
            }
            key.length == 1 && key[0] in 'a'..'z' -> if (host.chineseMode) host.pushLetter(key[0]) else host.commitText(key, fromScheme = true)
            key.length == 1 -> host.commitText(key, fromScheme = true)
        }
    }

    /** 顺序执行 Rust 方案状态机返回的动作脚本。 */
    private fun executeSchemeCommands(commands: Array<String>) {
        for (cmd in commands) {
            val tab = cmd.indexOf('\t')
            val op = if (tab < 0) cmd else cmd.substring(0, tab)
            val rest = if (tab < 0) "" else cmd.substring(tab + 1)
            when (op) {
                "push_letter" -> if (rest.isNotEmpty()) host.pushLetter(rest[0])
                "push_backspace" -> {
                    host.clearCorrectionState()
                    host.pushSnapshotAsync(KeyboardUi.KEY_BACKSPACE)
                }
                "select_first" -> host.selectCandidate(0)
                "commit" -> host.commitText(rest, fromScheme = true)
                "commit_aux" -> {
                    val sep = rest.indexOf('\t')
                    if (sep < 0) host.commitAuxiliaryText(rest, null)
                    else host.commitAuxiliaryText(rest.substring(0, sep), rest.substring(sep + 1).takeIf { it.isNotEmpty() })
                }
                "replace_before" -> {
                    val a = rest.split('\t', limit = 3)
                    host.replaceBeforeForScheme(a.getOrNull(0).orEmpty(), a.getOrNull(1).orEmpty(), a.getOrNull(2).orEmpty().firstOrNull())
                }
                "delete_backward" -> host.deleteBackward()
                "dismiss_prediction" -> host.dismissPrediction()
                "step_over" -> host.stepOverPairedClosing(rest)
                else -> Log.w(TAG, "未知方案命令 op=$op")
            }
        }
    }

    /** 主线程同步 scheme JNI 耗时统一计入性能环形缓冲，便于发现主线程 JNI 回归。 */
    private inline fun <T> measureSchemeJni(block: () -> T): T {
        val t0 = System.nanoTime()
        try {
            return block()
        } finally {
            host.recordSchemeJni((System.nanoTime() - t0) / 1_000_000.0)
        }
    }

    /** 重置 Rust 输入方案状态机（输入框切换/语言切换/完成输入），并绑定当前输入会话。 */
    fun resetSchemeState() {
        if (!NativeBridge.isLoaded) return
        try { measureSchemeJni { NativeBridge.schemeReset(host.inputSessionToken) } } catch (t: Throwable) { Log.w(TAG, "schemeReset 失败", t) }
    }

    /** 光标真实移动：清空空格转换/重复标点/成对栈（带会话校验，旧会话回调不生效）。 */
    fun schemeCursorMovedState() {
        if (!NativeBridge.isLoaded) return
        try { measureSchemeJni { NativeBridge.schemeCursorMoved(host.inputSessionToken) } } catch (t: Throwable) { Log.w(TAG, "schemeCursorMoved 失败", t) }
    }

    /** 外部直接提交文本时同步方案状态（带耗时计量）。 */
    fun schemeExternalCommit() {
        if (!NativeBridge.isLoaded) return
        try { measureSchemeJni { NativeBridge.schemeExternalCommit() } } catch (_: Throwable) {}
    }

    private companion object {
        const val TAG = "milanime"
    }
}
