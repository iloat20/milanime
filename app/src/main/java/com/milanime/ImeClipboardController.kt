package com.milanime

import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.util.Log
import android.view.View
import android.widget.Toast
import java.util.concurrent.Executor

/**
 * 剪贴板协调器：从 [ImeService] 拆出的独立子系统，负责历史加载/采集/落盘、覆盖面板显隐与系统监听注册。
 *
 * 隐私边界保持不变：默认关闭；仅当开关开启、输入视图可见、非敏感输入框且历史已加载完成时才采集；
 * 离开输入框/窗口隐藏/销毁时立即注销系统监听，绝不在后台持续采集。
 */
class ImeClipboardController(
    private val serviceContext: Context,
    private val mainHandler: Handler,
    private val host: Host,
) {
    interface Host {
        val inputView: ImeInputView?
        val inputViewVisible: Boolean
        val privateInput: Boolean
        val darkTheme: Boolean
        val destroyed: Boolean
        val hasInputConnection: Boolean
        fun clearAuxState()
        fun scheduleIdleAssistRefresh()
        fun syncGlassBlur()
        fun commitClipboardText(text: String)
        fun logClipboardOpened(count: Int)
    }

    private var panel: ClipboardPanel? = null
    private val history = ArrayList<ClipEntry>()
    private var historyGeneration = -1
    private var historyLoaded = false
    private var open = false
    private var listener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var manager: ClipboardManager? = null

    val isOpen: Boolean get() = open

    /** 后台读取历史；主线程只接收结果，加载完成前不允许采集，避免空列表覆盖旧历史。 */
    fun loadAsync(worker: Executor) {
        val loadGeneration = ClipboardStore.generation
        worker.execute {
            val loaded = ClipboardStore.load(serviceContext.applicationContext)
            mainHandler.post {
                if (host.destroyed) return@post
                history.clear()
                if (ClipboardStore.generation == loadGeneration) history.addAll(loaded)
                historyGeneration = ClipboardStore.generation
                historyLoaded = true
                if (open) refreshPanel()
            }
        }
    }

    /** 读取系统剪贴板并记入历史（输入法有焦点时可读，不需要权限）。 */
    fun capture() {
        if (!ClipboardCapturePolicy.shouldCapture(
                Prefs.clipboardHistoryEnabled(serviceContext),
                host.inputViewVisible,
                host.privateInput,
                historyLoaded
            )
        ) return
        try {
            val cm = serviceContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip = cm.primaryClip ?: return
            if (clip.itemCount <= 0) return
            val text = clip.getItemAt(0).coerceToText(serviceContext)?.toString()?.trim().orEmpty()
            if (ClipboardCapturePolicy.isLikelyOtpOrSecret(text)) return
            if (!ClipboardStore.isStorable(text)) return
            if (history.firstOrNull()?.text == text) return
            if (ClipboardStore.add(history, text, System.currentTimeMillis())) {
                ClipboardStore.save(serviceContext, history)
                historyGeneration = ClipboardStore.generation
                if (open) refreshPanel()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "读取剪贴板失败", t)
        }
    }

    /** 设置页清空剪贴板历史后，重新弹出键盘时把内存副本与本地存储对齐。 */
    fun syncFromStore() {
        if (historyGeneration == ClipboardStore.generation) return
        history.clear()
        history.addAll(ClipboardStore.load(serviceContext))
        historyGeneration = ClipboardStore.generation
        if (open) refreshPanel()
    }

    fun refreshPanel() {
        panel?.refresh(history)
    }

    fun setDarkMode(dark: Boolean) {
        panel?.setDarkMode(dark)
    }

    /** 候选栏右上角剪贴板图标：开/关剪贴板面板（盖在键盘区域上，高度和键盘一致）。 */
    fun toggle() {
        if (open) close() else openPanel()
    }

    /** 输入视图重建/销毁时丢弃旧面板引用与打开态，避免挂到已脱离的旧容器。 */
    fun resetPanel() {
        panel = null
        open = false
    }

    /** 面板首次打开时才创建（非核心模块懒加载，减轻键盘首帧的视图构建）。 */
    private fun ensurePanel(): ClipboardPanel? {
        panel?.let { return it }
        val input = host.inputView ?: return null
        val created = ClipboardPanel(serviceContext).apply {
            visibility = View.GONE
            onPick = { text -> pick(text) }
            onClose = { close() }
            onClear = {
                ClipboardStore.clear(history)
                ClipboardStore.save(serviceContext, history)
                historyGeneration = ClipboardStore.generation
                refreshPanel()
            }
            onDelete = { idx ->
                if (idx in history.indices) {
                    ClipboardStore.removeAt(history, idx)
                    ClipboardStore.save(serviceContext, history)
                    historyGeneration = ClipboardStore.generation
                    refreshPanel()
                }
            }
            onPin = { idx ->
                if (idx in history.indices) {
                    ClipboardStore.togglePin(history, idx)
                    ClipboardStore.save(serviceContext, history)
                    historyGeneration = ClipboardStore.generation
                    refreshPanel()
                }
            }
        }
        panel = created
        input.attachOverlay(created)
        return created
    }

    private fun openPanel() {
        HidePolicy.onUserInteraction()
        host.clearAuxState()
        val input = host.inputView ?: run {
            Log.e(TAG, "openClipboard 失败：inputView 为空")
            return
        }
        val shown = try {
            ensurePanel()
        } catch (t: Throwable) {
            Log.e(TAG, "剪贴板面板创建失败", t)
            try { Toast.makeText(serviceContext, "剪贴板打开失败：" + t.javaClass.simpleName, Toast.LENGTH_SHORT).show() } catch (_: Throwable) { }
            null
        } ?: return
        try { capture() } catch (t: Throwable) { Log.w(TAG, "剪贴板采集失败", t) }
        try { shown.setDarkMode(host.darkTheme) } catch (t: Throwable) { Log.w(TAG, "剪贴板配色失败", t) }
        refreshPanel()
        try {
            // 每次打开都确保 panel 挂在当前 inputView 的 overlay 上，再 VISIBLE/bringToFront/打开覆盖层
            input.attachOverlay(shown)
            shown.visibility = View.VISIBLE
            shown.bringToFront()
            input.setKeyboardHiddenForClipboard(true)
            shown.requestLayout()
            shown.invalidate()
            input.requestLayout()
            mainHandler.post {
                shown.requestLayout()
                shown.invalidate()
                input.requestLayout()
                input.invalidate()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "剪贴板面板显示失败", t)
            try { Toast.makeText(serviceContext, "剪贴板显示失败：" + t.javaClass.simpleName, Toast.LENGTH_SHORT).show() } catch (_: Throwable) { }
            return
        }
        open = true
        mainHandler.post { host.syncGlassBlur() }
        host.logClipboardOpened(history.size)
    }

    fun close() {
        val shown = panel ?: return
        if (!open) return
        open = false
        shown.visibility = View.GONE
        host.inputView?.setKeyboardHiddenForClipboard(false)
        host.scheduleIdleAssistRefresh()
        mainHandler.post { host.syncGlassBlur() }
    }

    /** 点一条剪贴板内容：收回面板并把文字上屏到当前输入框。 */
    private fun pick(text: String) {
        close()
        if (!host.hasInputConnection) return
        host.commitClipboardText(text)
    }

    /** 仅当剪贴板历史开启、输入视图可见且当前不是敏感输入框时注册系统监听；其余时刻保持注销。 */
    fun syncListener() {
        val wanted = Prefs.clipboardHistoryEnabled(serviceContext) && host.inputViewVisible && !host.privateInput
        if (wanted) registerListener() else unregisterListener()
    }

    private fun registerListener() {
        if (listener != null) return
        try {
            val cm = serviceContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            manager = cm
            val l = ClipboardManager.OnPrimaryClipChangedListener {
                mainHandler.post { capture() }
            }
            listener = l
            cm.addPrimaryClipChangedListener(l)
        } catch (t: Throwable) {
            Log.w(TAG, "监听剪贴板失败", t)
        }
    }

    fun unregisterListener() {
        val cm = manager
        val l = listener
        listener = null
        if (cm != null && l != null) {
            try {
                cm.removePrimaryClipChangedListener(l)
            } catch (_: Throwable) {
            }
        }
    }

    private companion object {
        const val TAG = "milanime"
    }
}
