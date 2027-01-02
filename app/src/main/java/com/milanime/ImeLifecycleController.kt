package com.milanime

import android.content.Context
import android.content.Intent
import android.util.Log
import android.os.Handler
import android.os.IBinder
import android.view.FrameMetrics
import android.view.Window
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 服务生命周期与销毁清理子系统：从 [ImeService] 拆出的独立控制器。
 *
 * 负责：
 * 1. onTrimMemory 隐藏态清理与 native 查询缓存回收；
 * 2. 设置页学习重置在引擎线程上的串行执行（同进程单实例路由）与外部重置后的本地缓存失效；
 * 3. 剪贴板上屏、隐藏键盘、打开设置页等壳层动作；
 * 4. onDestroy 全量资源收尾（线程池等待、native shutdown、监听/面板/回调释放）。
 */
internal class ImeLifecycleController(
    private val host: Host,
) {
    internal interface Host {
        val context: Context
        var destroyed: Boolean
        val engineReady: Boolean
        val engineWorker: ThreadPoolExecutor
        val initWorker: ThreadPoolExecutor
        val correctionWorker: ThreadPoolExecutor
        val inputConnection: android.view.inputmethod.InputConnection?
        val localPredictorInitialized: Boolean
        val typedHistoryInitialized: Boolean
        val localPredictor: LocalPredictor
        val typedHistoryStore: TypedHistoryStore
        val imeWindowToken: IBinder?
        val imeWindow: Window?
        val mainHandler: Handler
        val performanceMetrics: PerformanceMetrics
        var composingNow: Boolean
        var currentPreedit: String
        var inputView: ImeInputView?
        fun clearActiveInstance()
        fun resetCommittedToken()
        fun cancelHealthCheck()
        fun clearPresentation()
        fun refreshCandidateBar()
        fun refreshNativeDiagnostics()
        fun invalidateEngineSnapshots()
        fun resetCorrectionLocal()
        fun clearCorrectionCache()
        fun destroyPhonoAssist()
        fun unregisterClipboardListener()
        fun closeClipboard()
        fun clipboardOpen(): Boolean
        fun disposeAppearance()
        fun resetClipboardPanel()
        fun clearMainCallbacks()
        fun enginePost(block: () -> Unit)
        fun postMain(block: () -> Unit)
        fun syncTypedHistoryToEngine()
        fun syncContextPredictionsToEngine()
        fun commitText(text: String)
        fun requestHideSelf()
        fun startSettingsActivity(intent: Intent)
        fun logv(msg: () -> String)
    }

    private var frameMetricsListener: Window.OnFrameMetricsAvailableListener? = null

    /** 采集系统 FrameMetrics（帧总耗时/主线程工作耗时），只保留聚合 P50/P99，不保存单帧内容 */
    fun attachFrameMetrics() {
        if (frameMetricsListener != null) return
        try {
            val w = host.imeWindow ?: return
            val refreshHz = try {
                val dm = w.context.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
                @Suppress("DEPRECATION")
                dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate ?: 60f
            } catch (_: Throwable) { 60f }
            val frameBudgetMs = PerformanceMetrics.frameBudgetMs(refreshHz)
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                try {
                    val totalMs = metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000.0
                    host.performanceMetrics.recordFrame(totalMs, frameBudgetMs)
                    GlassPerfBridge.recordFrame(totalMs)
                    if (VERBOSE) host.logv { host.performanceMetrics.formatSummary() }
                } catch (_: Throwable) {
                }
            }
            w.addOnFrameMetricsAvailableListener(listener, host.mainHandler)
            frameMetricsListener = listener
        } catch (t: Throwable) {
            Log.w(TAG, "注册帧指标监听失败", t)
        }
    }

    fun detachFrameMetrics() {
        val listener = frameMetricsListener ?: return
        frameMetricsListener = null
        try {
            host.imeWindow?.removeOnFrameMetricsAvailableListener(listener)
        } catch (_: Throwable) {
        }
    }

    /** 键盘收起停止展示代际与未执行的长句回填；系统内存吃紧/退后台时释放 native 纯查询缓存。 */
    fun onTrimMemory(level: Int) {
        if (TrimMemoryPolicy.isHidden(level)) host.clearPresentation()
        if (TrimMemoryPolicy.shouldTrimNativeCaches(level) && host.engineReady && !host.destroyed && !host.engineWorker.isShutdown) {
            try {
                host.engineWorker.execute {
                    if (!host.destroyed && NativeBridge.isLoaded) {
                        try {
                            NativeBridge.trimMemory()
                            host.refreshNativeDiagnostics()
                        } catch (t: Throwable) {
                            Log.w(TAG, "释放 native 查询缓存失败", t)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "提交 native 缓存回收失败", t)
            }
        }
    }

    /**
     * 在拥有 native Session 的引擎线程执行重置：Rust 会先释放当前会话/共享租约，再取独占维护租约清空学习库并重建会话。
     * 设置页绝不能在自己的主线程直接调用 NativeBridge.init/resetLearning，否则会创建第二个 Engine 并因租约互斥失败。
     */
    fun queueLearningReset(onResult: (Boolean) -> Unit): Boolean {
        if (host.destroyed || !host.engineReady || !NativeBridge.isLoaded || host.engineWorker.isShutdown) return false
        return try {
            host.engineWorker.execute {
                val ok = try {
                    NativeBridge.resetLearning()
                } catch (t: Throwable) {
                    Log.w(TAG, "重置学习数据失败", t)
                    false
                }
                host.postMain {
                    if (ok && !host.destroyed) {
                        host.composingNow = false
                        host.currentPreedit = ""
                        host.resetCorrectionLocal()
                        host.clearPresentation()
                        host.refreshCandidateBar()
                    }
                    onResult(ok)
                }
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "提交重置学习任务失败", t)
            false
        }
    }

    /**
     * 设置页递增 hidden_words_ver（兼容旧键名，仅作重置代次版本号）后通知服务：
     * 本地联想词对与已上屏记忆立即失效并重新同步给引擎，避免重置后仍从内存/旧缓存里冒出旧候选。
     */
    fun applyExternalLearningReset() {
        if (host.destroyed) return
        try { if (host.localPredictorInitialized) host.localPredictor.reload() } catch (t: Throwable) { Log.w(TAG, "重载本地预测失败", t) }
        try { if (host.typedHistoryInitialized) host.typedHistoryStore.reload() } catch (t: Throwable) { Log.w(TAG, "重载已上屏记忆失败", t) }
        host.resetCommittedToken()
        host.syncTypedHistoryToEngine()
        host.syncContextPredictionsToEngine()
        host.refreshCandidateBar()
    }

    /** 剪贴板上屏：若正在组字先作废旧快照并复位引擎，再把文本提交到当前输入框。 */
    fun commitClipboardText(text: String) {
        if (host.inputConnection == null) return
        if (NativeBridge.isLoaded && host.composingNow) {
            host.invalidateEngineSnapshots()
            host.enginePost { try { NativeBridge.reset() } catch (_: Throwable) {} }
            host.composingNow = false
            host.refreshCandidateBar()
        }
        host.commitText(text)
        host.logv { "剪贴板上屏 chars=${text.length}" }
    }

    /** 仅隐藏按钮可进入：时间窗抑制 + 隐藏窗口 + InputConnection.closeConnection() 断开编辑器取消焦点。 */
    fun hideKeyboard() {
        host.cancelHealthCheck()
        HidePolicy.onUserHide()
        try {
            if (host.clipboardOpen()) host.closeClipboard()
            val ic = host.inputConnection
            try { ic?.finishComposingText() } catch (_: Throwable) { }
            host.requestHideSelf()
            try {
                val imm = host.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(host.imeWindowToken, 0)
            } catch (t: Throwable) { Log.w(TAG, "hideSoftInput 失败", t) }
            try { ic?.closeConnection() } catch (t: Throwable) { Log.w(TAG, "closeConnection 失败", t) }
        } catch (t: Throwable) {
            CrashJournal.record(host.context.applicationContext, t, "hideKeyboard")
        }
    }

    /** 打开极简关于页：输入法是 Service，必须带 NEW_TASK 才能启动 Activity */
    fun openSettings() {
        host.cancelHealthCheck()
        HidePolicy.onUserInteraction()
        try {
            val app = host.context.applicationContext
            CrashJournal.markStage(app, "ImeService.openSettings")
            Log.d(TAG, "openSettings: startActivity SettingsActivity")
            host.startSettingsActivity(
                Intent(host.context, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Throwable) {
            Log.w(TAG, "打开关于页失败", e)
            CrashJournal.record(host.context.applicationContext, e, "openSettings")
            try { Toast.makeText(host.context, "打开设置失败：" + e.javaClass.simpleName, Toast.LENGTH_SHORT).show() } catch (_: Throwable) { }
        }
    }

    fun onDestroy() {
        host.destroyed = true
        host.clearActiveInstance()
        if (host.localPredictorInitialized) host.localPredictor.flush()
        if (host.typedHistoryInitialized) host.typedHistoryStore.flush()
        host.unregisterClipboardListener()
        host.disposeAppearance()
        detachFrameMetrics()
        host.resetClipboardPanel()
        host.inputView = null
        host.clearPresentation()
        host.destroyPhonoAssist()
        host.clearMainCallbacks()
        host.correctionWorker.shutdownNow()
        host.clearCorrectionCache()
        host.initWorker.shutdownNow()
        try {
            // 给后台 prepare/预热一个短等待窗口，尽量避免 native shutdown 与后台任务竞态
            host.correctionWorker.awaitTermination(100, TimeUnit.MILLISECONDS)
            host.initWorker.awaitTermination(300, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        if (NativeBridge.isLoaded) {
            // 丢弃会话（写下学习）并停掉引擎后台写线程；必须在专用引擎线程上执行，用有界 latch 而非主线程 FutureTask.get
            val done = CountDownLatch(1)
            try {
                if (!host.engineWorker.isShutdown) {
                    host.engineWorker.execute {
                        try {
                            host.refreshNativeDiagnostics()
                            NativeBridge.shutdown()
                        } catch (t: Throwable) { Log.w(TAG, "关闭引擎失败", t) }
                        finally { done.countDown() }
                    }
                    host.engineWorker.shutdown()
                    done.await(400, TimeUnit.MILLISECONDS)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "关闭引擎失败", t)
            }
        }
        host.engineWorker.shutdownNow()
    }

    companion object {
        private const val TAG = "milanime"
        private const val VERBOSE = false
    }
}
