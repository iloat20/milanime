package com.milanime

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.View
import java.util.concurrent.ThreadPoolExecutor

/**
 * 引擎生命周期与执行器协调器：从 [ImeService] 拆出的独立子系统。
 *
 * 负责：
 * 1. 专用单线程引擎执行器（有界队列 512、严格 FIFO、拒绝不在调用线程执行）与后台初始化线程调度；
 * 2. 冷启动单飞控制（首帧后 + 500ms 兜底）、词典准备/校验/硬链接去重、native 会话初始化与失败复位；
 * 3. 冷启动窗口按键暂存与满队列一次性提示、就绪后按原顺序回放；
 * 4. 学习库容量维护（进程内首次隐藏时检查一次，失败可重试）。
 */
class ImeEngineController(
    private val host: Host,
) {
    interface Host {
        val context: Context
        val destroyed: Boolean
        val privateInput: Boolean
        fun learningAllowed(): Boolean
        fun prefsSnapshot(): InitPrefs
        fun onEngineInitSucceeded(prefs: InitPrefs)
        fun warmAuxiliaryDecoders()
        fun refreshNativeDiagnostics()
        fun markStage(stage: String)
        fun dispatchKey(key: String)
        val initWorker: ThreadPoolExecutor
        fun mainPost(block: () -> Unit)
        fun mainPostTask(task: Runnable, delayMs: Long)
        fun removeMainCallbacks(runnable: Runnable)
        fun logv(msg: () -> String)
    }

    data class InitPrefs(
        val learning: Boolean,
        val neuralRerank: Boolean,
        val fuzzy: Boolean,
        val autocorrect: Boolean,
    )

    enum class KeyQueueResult { QUEUED, OVERFLOW, IGNORED }

    /**
     * msime-engine 的 Session 是线程亲和的（thread_local + !Send），因此所有 NativeBridge 引擎调用
     * 统一串行到这个独立线程执行。队列固定容量 512：满时立即拒绝，绝不丢弃已入队按键/选词任务，
     * 也绝不降级到调用线程执行（否则破坏 native 会话线程归属）。
     */
    val engineWorker: ThreadPoolExecutor = EngineExecutor.newEngineExecutor()

    /** 引擎是否初始化成功；未就绪时按键直接忽略（不崩溃） */
    @Volatile
    var engineReady: Boolean = false
        private set

    /** 引擎启动状态：单飞控制，避免首帧回调与 500ms 兜底重复建会话 */
    var engineStarting: Boolean = false
        private set

    private var engineEnsurePosted = false

    /** 冷启动窗口内的按键先入队，引擎就绪后按原顺序回放，避免键盘刚弹出时首字丢失 */
    private val pendingEngineKeys = ArrayDeque<String>()
    private var pendingOverflowNotified = false
    private val engineEnsureRunnable = Runnable { ensureEngineStarted() }

    /** 每个输入法进程只检查一次学习库容量，避免每次隐藏都打开 SQLite */
    private var learningPruneChecked = false

    val pendingCount: Int get() = pendingEngineKeys.size

    /**
     * 首帧后再建会话：postOnAnimation 让输入法窗口先完成一次布局/绘制并提交首帧，
     * 再 post 到主线程队列执行 ensureEngineStarted；同时 500ms 兜底，防止首帧回调丢失时引擎永不启动。
     */
    fun scheduleEngineStart(container: View) {
        if (host.destroyed || engineReady || engineStarting || engineEnsurePosted) return
        engineEnsurePosted = true
        host.removeMainCallbacks(engineEnsureRunnable)
        container.postOnAnimation {
            if (!host.destroyed) host.mainPost { ensureEngineStarted() }
        }
        host.mainPostTask(engineEnsureRunnable, ENGINE_START_FALLBACK_MS)
    }

    /**
     * 启动引擎（主线程调用）：
     * 1. 词典安装/版本校验与原生运行目录准备（代次复制、日志回放、索引）全部放到后台线程，
     *    避免首次启用时 64 MB 级文件 IO 落在主线程；
     * 2. 准备完成后回主线程做轻量 Session::new 并刷新候选栏。
     */
    private fun ensureEngineStarted() {
        engineEnsurePosted = false
        host.removeMainCallbacks(engineEnsureRunnable)
        if (host.destroyed || engineReady || engineStarting) return
        if (!NativeBridge.isLoaded) {
            Log.w(TAG, "native 未加载，无法初始化引擎")
            return
        }
        engineStarting = true
        val ctx = host.context
        try {
            host.initWorker.execute {
                val t0 = SystemClock.elapsedRealtime()
                var installed = DictInstaller.isInstalledFast(ctx)
                if (!installed) {
                    installed = DictInstaller.install(ctx)
                    host.logv { "词典解压 ok=$installed 用时 ${SystemClock.elapsedRealtime() - t0} ms" }
                }
                if (!installed) {
                    host.mainPost {
                        engineStarting = false
                        Log.e(TAG, "词典安装失败，引擎未初始化")
                    }
                    return@execute
                }
                if (host.destroyed) return@execute
                // 旧安装目录可能缺 msime-rerank.bin 或长度不符：只补这一 36 KB 小文件，不触发大词典重装
                DictInstaller.ensureRerankModel(ctx)
                val dictDir = DictInstaller.targetDir(ctx).absolutePath
                val prepared = try {
                    NativeBridge.prepare(dictDir)
                } catch (t: Throwable) {
                    Log.w(TAG, "后台准备运行目录失败", t); false
                }
                if (prepared) {
                    // 代次里只读索引/模型与 filesDir/dict 原始资产内容一致：改硬链接，省掉 45.4MB 重复副本
                    try {
                        val linked = GenerationLinker.linkImmutableCopies(ctx.filesDir)
                        if (linked > 0) host.logv { "词库代次只读副本已去重: $linked 个硬链接" }
                    } catch (t: Throwable) {
                        Log.w(TAG, "词库代次硬链接去重失败（保留原副本）", t)
                    }
                }
                host.logv { "后台准备运行目录 ok=$prepared 用时 ${SystemClock.elapsedRealtime() - t0} ms" }
                host.mainPost {
                    if (host.destroyed) return@mainPost
                    doInit(t0)
                }
            }
        } catch (t: Throwable) {
            engineStarting = false
            Log.w(TAG, "提交引擎准备任务失败", t)
        }
    }

    /**
     * 异步初始化引擎：NativeBridge.init 可能耗时较长，绝不能阻塞主线程等待 FutureTask；
     * 放到专用引擎线程执行，完成后回主线程切 engineReady 并回放冷启动按键。
     */
    private fun doInit(startTime: Long) {
        val ctx = host.context
        val dictDir = DictInstaller.targetDir(ctx).absolutePath
        // 建会话前先传学习写入偏好（未 init 时只记偏好）；init 会保留学习读取并静音/恢复写入，不重建会话
        val prefs = host.prefsSnapshot()
        host.markStage("engine.init.start")
        try {
            engineWorker.execute {
                var ok = false
                try {
                    try {
                        NativeBridge.setLearningEnabled(prefs.learning)
                        NativeBridge.setNeuralRerankEnabled(prefs.neuralRerank)
                        NativeBridge.setFuzzyEnabled(prefs.fuzzy)
                        NativeBridge.setAutocorrectEnabled(prefs.autocorrect)
                    } catch (t: Throwable) {
                        Log.w(TAG, "预设引擎开关失败", t)
                    }
                    ok = NativeBridge.init(dictDir)
                    if (ok) host.refreshNativeDiagnostics()
                } catch (t: Throwable) {
                    Log.w(TAG, "引擎初始化失败", t)
                }
                val finalOk = ok
                host.markStage("engine.init.end:$finalOk")
                host.mainPost {
                    if (host.destroyed) return@mainPost
                    engineReady = finalOk
                    engineStarting = false
                    host.logv { "native init($dictDir) -> $finalOk 用时 ${SystemClock.elapsedRealtime() - startTime} ms" }
                    if (finalOk) {
                        host.onEngineInitSucceeded(prefs)
                        drainPendingEngineKeys()
                        host.warmAuxiliaryDecoders()
                    } else {
                        pendingEngineKeys.clear()
                    }
                }
            }
        } catch (t: Throwable) {
            engineStarting = false
            Log.w(TAG, "提交引擎初始化失败", t)
            pendingEngineKeys.clear()
        }
    }

    /**
     * 在专用引擎线程按 FIFO 执行并异步回主线程提交结果；主线程永不 FutureTask.get()。
     * 状态变更命令（按键/选词/重置/标点收拢/模式切换）全部走同一单线程队列，严格按接收顺序执行。
     */
    fun <T> enginePostResult(onMain: (Result<T>) -> Unit, block: () -> T) {
        try {
            engineWorker.execute {
                val result = try { Result.success(block()) } catch (t: Throwable) { Result.failure(t) }
                host.mainPost {
                    if (host.destroyed) return@mainPost
                    onMain(result)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "提交引擎结果任务失败", t)
            if (!host.destroyed) onMain(Result.failure(t))
        }
    }

    /** 投递到专用引擎线程执行，不阻塞调用线程；同一线程保证 native thread_local 会话归属 */
    fun enginePost(block: () -> Unit) {
        try {
            engineWorker.execute {
                try {
                    block()
                } catch (t: Throwable) {
                    Log.w(TAG, "引擎线程任务失败", t)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "提交引擎线程任务失败", t)
        }
    }

    /** 引擎未就绪时按键入队；队列满仅返回一次 OVERFLOW，避免静默丢键或连续刷屏。 */
    fun queuePendingKey(key: String): KeyQueueResult {
        val eligible = key == KeyboardUi.KEY_SPACE || key == KeyboardUi.KEY_BACKSPACE || key.length == 1
        if (eligible && pendingEngineKeys.size < MAX_PENDING_ENGINE_KEYS) {
            pendingEngineKeys.addLast(key)
            return KeyQueueResult.QUEUED
        }
        if (pendingEngineKeys.size >= MAX_PENDING_ENGINE_KEYS && !pendingOverflowNotified) {
            pendingOverflowNotified = true
            return KeyQueueResult.OVERFLOW
        }
        return KeyQueueResult.IGNORED
    }

    /** 丢弃尚未回放的冷启动按键；切换输入框时同时复位溢出提示标记。 */
    fun clearPendingKeys(resetOverflow: Boolean = false) {
        pendingEngineKeys.clear()
        if (resetOverflow) pendingOverflowNotified = false
    }

    /** 引擎就绪后回放冷启动窗口内暂存的按键 */
    private fun drainPendingEngineKeys() {
        if (pendingEngineKeys.isEmpty() || host.destroyed) return
        val pending = ArrayList<String>(pendingEngineKeys.size)
        while (pendingEngineKeys.isNotEmpty()) pending.add(pendingEngineKeys.removeFirst())
        host.logv { "回放启动期间按键 ${pending.size} 个" }
        for (k in pending) {
            if (host.destroyed) break
            host.dispatchKey(k)
        }
    }

    /**
     * 进程内首次隐藏时检查一次学习库容量（20 万条 / 20MB 上限）；超限才清理并重建会话，
     * 避免重活在按键路径或首次弹出时发生。条件不满足（如仍停在密码框）时不置位，下次隐藏继续尝试。
     */
    fun maybePruneLearning() {
        if (learningPruneChecked || host.destroyed) return
        host.mainPost {
            if (host.destroyed || !engineReady || host.privateInput || !Prefs.learningEnabled(host.context)) return@mainPost
            learningPruneChecked = true
            enginePost {
                try {
                    val removed = NativeBridge.pruneLearning()
                    host.mainPost {
                        if (removed < 0) {
                            learningPruneChecked = false
                            engineReady = false
                            engineStarting = false
                            Log.w(TAG, "学习库清理后重建会话失败")
                        } else if (removed > 0) {
                            host.logv { "学习库超限，已清理 $removed 条旧记录并重建会话" }
                        }
                    }
                } catch (t: Throwable) {
                    learningPruneChecked = false
                    Log.w(TAG, "学习库容量维护失败", t)
                }
            }
        }
    }

    private companion object {
        const val TAG = "milanime"
        /** 引擎会话启动兜底等待（ms）：首帧回调异常时也会在建视图后启动 */
        const val ENGINE_START_FALLBACK_MS = 500L
        /** 冷启动暂存按键上限：满后一次性提示，不静默无限堆积 */
        const val MAX_PENDING_ENGINE_KEYS = 64
    }
}
