package com.milanime

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.KeyEvent
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * 最小输入法服务（阶段 8：液态玻璃键盘 + 两行候选栏 + 全拼模糊音 + 中英切换 + 动作键）。
 *
 * 视图结构：NativeInputView = 自绘候选栏（上拼音/下候选，空时显示工具栏）+ 自绘键盘；
 * 展开候选网格与剪贴板面板均覆盖在键区之上（窗口总高不变）；SafeInputView 仅作测量异常时的兜底。
 *
 * 初始化流程：
 * 1. 后台 initWorker 校验/解压 assets/dict，并执行 NativeBridge.prepare 准备运行目录；
 * 2. 回到主线程后把 NativeBridge.init 投递到专用 milanime-engine 线程（适配层用 thread_local
 *    保存引擎，所有有状态 native 调用严格串行在该线程，主线程永不直接调用引擎；唯一例外是
 *    v0.9.219 起主线程零 JNI：错音提示随 Rust 快照第 4 槽返回，不再在主线程调用任何 NativeBridge 方法）。
 *
 * 按键语义：
 * - 中文模式（默认，全拼 + 常见模糊音）：
 *   字母键 → pushKey 组字并刷新候选栏；空格 → 首选上屏；退格 → 组字中删拼音、否则删字符；
 *   点候选 / 空格选首选 → select(index) 上屏，若还有剩余字母继续组字；标点 → 按中文标点上屏
 * - 英文模式（点「拼/英」切换）：字母直接上屏（Shift 出一位大写），空格上屏空格，不经过引擎
 * - 动作键（发送/搜索/前往/完成…）：有未完成拼音先选首选上屏，再触发编辑器动作
 *
 * 阶段 7 约束保持：零权限、无震动、无音效、无繁体、无联网。
 */
class ImeService : InputMethodService() {

    /** 单线程后台执行器：只做词典解压/校验，不碰 native（队列有界） */
    private val initWorker = EngineExecutor.newModelExecutor("milanime-init")
    /** 单线程后台执行器：拼音纠错模型预计算（有界队列，调用方按在途上限限流） */
    private val correctionWorker = EngineExecutor.newModelExecutor("milanime-correct")
    /**
     * msime-engine 的 Session 是线程亲和的（thread_local + !Send），因此所有 NativeBridge 引擎调用
     * 统一串行到这个独立线程执行。队列固定容量 256：满时对提交方施加有界背压，绝不丢弃按键/选词任务，
     * 也绝不降级到调用线程执行（否则破坏 native 会话线程归属）。
     */
    private val engineWorker: java.util.concurrent.ThreadPoolExecutor = EngineExecutor.newEngineExecutor()
    /** 预计先解码的按键序号：异步快照只应用最新一代，避免慢任务覆盖新输入 */
    @Volatile
    private var engineInputGeneration = 0L
    /** v0.9.98：上一次已应用的快照摘要；同一状态重复 applySnapshot 直接跳过候选管线与候选栏刷新。 */
    private var lastAppliedSnapshotDigest = 0L
    private var lastAppliedSnapshotDigestValid = false
    /** 端侧性能基线（内存环形缓冲，不落盘、不记录输入内容） */
    private val performanceMetrics = PerformanceMetrics()
    private var frameMetricsListener: Window.OnFrameMetricsAvailableListener? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { r -> mainHandler.post(r) }

    /** 展示代际：每次按键/清空展示递增，用于丢弃过期的长句空闲回填。 */
    private var presentationSeq: Long = 0L
    /** v0.9.151：整句空闲重排调度收口到 Rust（停键防抖 80ms / 轮询 20ms / 超时 2s）。 */
    private val sentencePollIntervalMs = 20L
    private var sentenceRefillSeq: Long = -1L
    private var sentenceRefillPreedit: String = ""
    private val sentencePollTask = Runnable { pollSentenceRefill() }

    /** 防止服务销毁后回主线程继续 init */
    @Volatile
    private var destroyed = false

    /** 引擎是否初始化成功；未就绪时按键直接忽略（不崩溃） */
    @Volatile
    private var engineReady = false

    /** 候选栏与键盘引用；onCreateInputView 之前为 null */
    private var inputView: ImeInputView? = null

    // v0.9.97：英文专项优化（会话/候选/纠错/上下文/持久化）已按用户要求暂时移除，
    // 英文模式仅保留最基础字母直上屏；历史英文专项实现已删除。
    private var auxWarmed = false

    /** 是否中文模式（false = 英文直输模式） */
    private var chineseMode = true

    /**
     * 当前是否处于引擎组字中：由每次快照的 composing 字段同步维护，
     * 让空格/退格/标点/动作键/Shift 判断不再额外发 isComposing JNI 往返（Rust 侧还会多一次 display_snapshot）。
     */
    private var composingNow = false

    /** 选区回声跟踪：区分输入法自己提交后的迟到回报与用户真实移动光标 */
    private val selectionEchoTracker = SelectionEchoTracker()

    /** 当前输入框是否敏感（密码等）：关闭学习、联想与上下文提交 */
    private var privateInput = false

    /** 当前引擎会话的学习开关状态（与 learningAllowed() 同步，只在变化时重建会话） */
    @Volatile private var learningOn = true
    /** 当前引擎会话的神经整句重排开关（null 表示尚未与引擎同步） */
    private var neuralRerankOn: Boolean? = null
    /** 当前引擎会话的模糊音开关（与设置页 Prefs.fuzzyPinyinEnabled 同步） */
    private var fuzzyOn: Boolean? = null
    /** 当前引擎会话的自动纠错开关（与设置页 Prefs.autocorrectEnabled 同步） */
    private var autocorrectOn: Boolean? = null

    /** 学习/联想偏好缓存：按键、上屏与候选刷新热路径只读字段，进入输入框时刷新一次，避免每键读 SharedPreferences */
    @Volatile private var cachedLearning = true
    @Volatile private var cachedPrediction = true
    @Volatile private var cachedAutocorrect = true

    /** 当前输入框期望的动作（发送/搜索/完成…），由 onStartInput 的 EditorInfo 决定 */
    private var actionId: Int = EditorInfo.IME_ACTION_DONE

    /** 发送键是否需要在输入框为空时显示灰色禁用态 */
    private var actionNeedsText = false

    /** 面板根容器与顶部发丝线，用于玻璃模式换色和底部避让改 padding */
    private var containerRef: View? = null
    private var hairRef: View? = null

    /** 是否处于透明玻璃外观：浅色模式为液态玻璃，系统深色模式自动切回实色黑夜键盘 */
    private var glassEnabled = false
    /** 当前是否为系统黑夜模式（跟随 Configuration.UI_MODE_NIGHT_YES） */
    private var darkTheme = false

    /**
     * 热路径日志开关：正式使用关闭，避免每次按键拼字符串写 logcat 拖慢输入。
     * 用 inline lambda：VERBOSE=false 时字符串模板完全不会求值，按键热路径零字符串分配。
     */
    private inline fun logv(msg: () -> String) {
        if (VERBOSE) Log.i(TAG, msg())
    }

    /**
     * 现场诊断气泡：键盘窗口一旦因任何原因不显示，用户就完全没有反馈通道。
     * 文本 Toast 不需要窗口、不需要权限，能证明「系统到底有没有调用到这个输入法」。
     * 常规提示默认关闭（键盘正常时只是噪音，可在设置页打开）；
     * 失败提示始终显示，并有独立配额，避免异常循环刷屏。
     */
    private fun diagToast(msg: String) {
        try {
            if (!Prefs.consumeDiagToast(this)) return
            showDiagText(msg)
        } catch (_: Throwable) {}
    }

    private fun diagToastFailure(msg: String) {
        try {
            if (!Prefs.consumeFailureToast(this)) return
            showDiagText(msg)
        } catch (_: Throwable) {}
    }

    private fun showDiagText(msg: String) {
        try {
            Toast.makeText(applicationContext, "米兰键盘·" + msg, Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {}
    }

    /** 当前安装版本号：只用于「升级后首次启动」的一次性提示，不参与业务逻辑。 */
    private fun appVersionCode(): Int = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode.toInt()
        else @Suppress("DEPRECATION") pi.versionCode
    } catch (_: Throwable) {
        0
    }

    /** 输入框是否多行（动作键显示「换行」并插入换行符） */
    private var multiline = false

    /** 剪贴板面板与历史 */
    private var clipboardPanel: ClipboardPanel? = null
    private val clipHistory = ArrayList<ClipEntry>()
    private var clipGen = -1
    private var clipLoaded = false
    private var clipboardOpen = false
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    /** v0.9.232 本地工具/文本编辑覆盖层（与剪贴板互斥，共用 overlayHost） */
    private var toolsPanel: ToolsPanel? = null
    private var toolsOpen = false
    /** 空闲态本地助手：0 无 / 1 邮箱后缀 / 2 算式结果 */
    private var auxMode = 0
    private var auxEmailMatch: EmailSuffixPolicy.Match? = null
    private var auxArith: ArithmeticResultPolicy.Result? = null
    private val auxRefreshRunnable = Runnable { guarded("aux.refresh") { refreshIdleAssist() } }

    /** 发送键异步动作门控：commitText(原文) 之后、performEditorAction 之前的等待窗口内，旧引擎快照/光标回报不得冲掉预编辑态 */
    private var actionCommitPending = false
    /** 动作代次：切换输入框/新动作时递增，使过期的延迟 performEditorAction 自动失效 */
    private var pendingActionToken = 0
    /** 当前输入会话代次：切换输入框/结束时递增，异步选词/标点回主线程时据此放弃旧会话结果 */
    private var inputSessionToken = 0L
    /** 异步选词在途标记：防止连点重复提交同一/多个候选 */
    private var selectInFlight = false
    private var clipboardManager: ClipboardManager? = null

    /** 键盘背后那层真毛玻璃（只盖键盘卡片的 TYPE_APPLICATION_MEDIA 子窗口），见 GlassBlurWindow */
    private var glassBlurWindow: GlassBlurWindow? = null

    /** 毛玻璃是否真的生效（决定面板画磨砂黑还是清晰透明玻璃） */
    private var glassBlurActive = false

    /** 窗口 navigationBars 底部 insets，和窗口实际重叠量一起决定底部避让 */
    private var navInset = 0

    /** Insets 动画期间挂起 padding 刷新，结束后补一次，避免每帧重排 */
    private var insetsGate = InsetsRefreshGate()
    /** 当前输入视图上的 Insets 动画观察器清理函数 */
    private var insetsAnimationCleanup: (() -> Unit)? = null

    /** 内联自动填充建议的响应代次：新一轮响应/开始输入后丢弃旧 inflate 回调 */
    private var inlineGeneration = 0

    /** 布局/窗口回调里复用坐标数组与矩形，避免窗口移动动画期间每帧分配 */
    private val tmpLoc = IntArray(2)
    private val glassBounds = Rect()
    private var decorBoundView: View? = null
    private var decorLayoutListener: View.OnLayoutChangeListener? = null

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        if (!glassReceiverRegistered) {
            try {
                val filter = IntentFilter(ACTION_GLASS_PREFS_CHANGED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // Android 13+ 必须显式声明是否导出；偏好广播只在本应用内使用，不对外导出
                    registerReceiver(glassPrefsReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(glassPrefsReceiver, filter)
                }
                glassReceiverRegistered = true
            } catch (_: Throwable) { }
        }
        CrashJournal.markStage(applicationContext, "ImeService.onCreate")
        if (Prefs.consumeVersionToast(this, appVersionCode())) diagToast("已启动，请点输入框试键盘")
        refreshCachedPrefs()
        logv { "onCreate" }
        // 剪贴板历史：JSON 读取/解析放后台，主线程只接收结果；加载完成前不 capture，避免空列表覆盖旧历史
        val clipLoadGen = ClipboardStore.generation
        initWorker.execute {
            val loaded = ClipboardStore.load(applicationContext)
            mainHandler.post {
                if (destroyed) return@post
                clipHistory.clear()
                if (ClipboardStore.generation == clipLoadGen) clipHistory.addAll(loaded)
                clipGen = ClipboardStore.generation
                clipLoaded = true
                if (clipboardOpen) refreshClipboardPanel()
            }
        }
        registerClipboardListener()

        if (!NativeBridge.isLoaded) Log.w(TAG, "native 未加载，稍后重试")
        // 会话建立推迟到输入视图首帧之后（scheduleEngineStart），onCreate 不再做词典检查/建会话，
        // 避免键盘弹出首帧被 Session::new 或首次词典解压阻塞。
    }

    /** 引擎启动状态：单飞控制，避免首帧回调与 500ms 兜底重复建会话 */
    private var engineStarting = false
    private var engineEnsurePosted = false
    /** 冷启动窗口内的按键先入队，引擎就绪后按原顺序回放，避免键盘刚弹出时首字丢失 */
    private val pendingEngineKeys = ArrayDeque<String>()
    private val maxPendingEngineKeys = 64
    private val engineEnsureRunnable = Runnable { ensureEngineStarted() }

    /**
     * 首帧后再建会话：postOnAnimation 让输入法窗口先完成一次布局/绘制并提交首帧，
     * 再 post 到主线程队列执行 ensureEngineStarted；同时 500ms 兜底，防止首帧回调丢失时引擎永不启动。
     */
    private fun scheduleEngineStart(container: View) {
        if (destroyed || engineReady || engineStarting || engineEnsurePosted) return
        engineEnsurePosted = true
        mainHandler.removeCallbacks(engineEnsureRunnable)
        container.postOnAnimation {
            if (!destroyed) mainHandler.post(engineEnsureRunnable)
        }
        mainHandler.postDelayed(engineEnsureRunnable, ENGINE_START_FALLBACK_MS)
    }

    /**
     * 启动引擎（主线程调用）：
     * 1. 词典安装/版本校验与原生运行目录准备（代次复制、日志回放、索引）全部放到 initWorker，
     *    避免首次启用时 64 MB 级文件 IO 落在主线程；
     * 2. 准备完成后回主线程做轻量 Session::new 并刷新候选栏。
     */
    private fun ensureEngineStarted() {
        engineEnsurePosted = false
        mainHandler.removeCallbacks(engineEnsureRunnable)
        if (destroyed || engineReady || engineStarting) return
        if (!NativeBridge.isLoaded) {
            Log.w(TAG, "native 未加载，无法初始化引擎")
            return
        }
        engineStarting = true
        val start = SystemClock.elapsedRealtime()
        initWorker.execute {
            val t0 = SystemClock.elapsedRealtime()
            var installed = DictInstaller.isInstalledFast(applicationContext)
            if (!installed) {
                installed = DictInstaller.install(applicationContext)
                logv { "词典解压 ok=$installed 用时 ${SystemClock.elapsedRealtime() - t0} ms" }
            }
            if (!installed) {
                mainHandler.post {
                    engineStarting = false
                    Log.e(TAG, "词典安装失败，引擎未初始化")
                }
                return@execute
            }
            if (destroyed) return@execute
            // 旧安装目录可能缺 msime-rerank.bin 或长度不符：只补这一 36 KB 小文件，不触发大词典重装
            DictInstaller.ensureRerankModel(applicationContext)
            val dictDir = DictInstaller.targetDir(applicationContext).absolutePath
            val prepared = try {
                NativeBridge.prepare(dictDir)
            } catch (t: Throwable) {
                Log.w(TAG, "后台准备运行目录失败", t); false
            }
            logv { "后台准备运行目录 ok=$prepared 用时 ${SystemClock.elapsedRealtime() - t0} ms" }
            mainHandler.post {
                if (destroyed) return@post
                doInit(t0)
            }
        }
    }

    /**
     * 在专用引擎线程按 FIFO 执行并异步回主线程提交结果；主线程永不 FutureTask.get()。
     * 状态变更命令（按键/选词/重置/标点收拢/模式切换）全部走同一单线程队列，严格按接收顺序执行。
     */
    private fun <T> enginePostResult(onMain: (Result<T>) -> Unit, block: () -> T) {
        try {
            engineWorker.execute {
                val result = try { Result.success(block()) } catch (t: Throwable) { Result.failure(t) }
                mainHandler.post {
                    if (destroyed) return@post
                    onMain(result)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "提交引擎结果任务失败", t)
            if (!destroyed) onMain(Result.failure(t))
        }
    }

    /** 投递到专用引擎线程执行，不阻塞调用线程；同一线程保证 native thread_local 会话归属 */
    private fun enginePost(block: () -> Unit) {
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

    /** 仅作废尚未回主线程的旧 UI 快照展示；绝不丢弃已接收、尚未进入 JNI 的状态变更按键任务 */
    private fun invalidateEngineSnapshots() {
        engineInputGeneration++
        lastAppliedSnapshotDigestValid = false
    }

    /**
     * 按键热路径异步解码：词典查询与候选打分在 milanime-engine 线程执行，主线程立即返回。
     * 结果回主线程时只接受最新一代，保证快速连打不会出现旧快照回写。
     */
    private fun pushSnapshotAsync(key: String) {
        val gen = ++engineInputGeneration
        val enqueuedNs = System.nanoTime()
        try {
            engineWorker.execute {
                // 按键是状态变更命令：严格 FIFO 执行，永不因 UI 代次跳过（否则快速连打会丢字母）
                if (destroyed) return@execute
                val decodeStartNs = System.nanoTime()
                val snap = try {
                    NativeBridge.pushKeySnapshot(key)
                } catch (t: Throwable) {
                    Log.w(TAG, "异步解码失败", t)
                    null
                }
                performanceMetrics.recordDecode((System.nanoTime() - decodeStartNs) / 1_000_000.0)
                if (snap == null) return@execute
                mainHandler.post {
                    // 仅 UI 展示按 epoch 丢弃陈旧快照；陈旧按键仍已在引擎里执行，保证状态完整
                    if (destroyed || gen != engineInputGeneration) return@post
                    performanceMetrics.recordKeyLatency((System.nanoTime() - enqueuedNs) / 1_000_000.0)
                    applySnapshot(snap)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "提交异步解码失败", t)
            refreshCandidateBar()
        }
    }

    /** 采集系统 FrameMetrics（帧总耗时/主线程工作耗时），只保留聚合 P50/P99，不保存单帧内容 */
    private fun attachFrameMetrics() {
        if (frameMetricsListener != null) return
        try {
            val w = window?.window ?: return
            // v0.9.122：按真实刷新率判定掉帧（120Hz 单帧预算 8.33ms，不再一律按 16.67ms）。
            val refreshHz = try {
                val dm = w.context.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
                @Suppress("DEPRECATION")
                dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate ?: 60f
            } catch (_: Throwable) { 60f }
            val frameBudgetMs = PerformanceMetrics.frameBudgetMs(refreshHz)
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                try {
                    val totalMs = metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000.0
                    performanceMetrics.recordFrame(totalMs, frameBudgetMs)
                    // 驱动液态玻璃降级/恢复策略（纯逻辑，异常在桥接层内部吞掉）
                    GlassPerfBridge.recordFrame(totalMs)
                    if (VERBOSE) logv { performanceMetrics.formatSummary() }
                } catch (_: Throwable) {
                }
            }
            w.addOnFrameMetricsAvailableListener(listener, mainHandler)
            frameMetricsListener = listener
        } catch (t: Throwable) {
            Log.w(TAG, "注册帧指标监听失败", t)
        }
    }

    private fun detachFrameMetrics() {
        val listener = frameMetricsListener ?: return
        frameMetricsListener = null
        try {
            window?.window?.removeOnFrameMetricsAvailableListener(listener)
        } catch (_: Throwable) {
        }
    }

    /** 每个输入法进程只检查一次学习库容量，避免每次隐藏都打开 SQLite */
    private var learningPruneChecked = false

    /**
     * 异步初始化引擎：NativeBridge.init 可能耗时较长，绝不能阻塞主线程等待 FutureTask；
     * 放到专用引擎线程执行，完成后回主线程切 engineReady 并回放冷启动按键。
     */
    private fun doInit(startTime: Long) {
        val dictDir = DictInstaller.targetDir(this).absolutePath
        // 建会话前先传学习写入偏好（未 init 时只记偏好）；init 会保留学习读取并静音/恢复写入，不重建会话
        val wantLearning = learningAllowed()
        val wantNeural = Prefs.neuralRerankEnabled(this)
        val wantFuzzy = Prefs.fuzzyPinyinEnabled(this)
        val wantAutocorrect = Prefs.autocorrectEnabled(this)
        CrashJournal.markStage(applicationContext, "engine.init.start")
        try {
            engineWorker.execute {
                var ok = false
                try {
                    try {
                        NativeBridge.setLearningEnabled(wantLearning)
                        NativeBridge.setNeuralRerankEnabled(wantNeural)
                        NativeBridge.setFuzzyEnabled(wantFuzzy)
                        NativeBridge.setAutocorrectEnabled(wantAutocorrect)
                    } catch (t: Throwable) {
                        Log.w(TAG, "预设引擎开关失败", t)
                    }
                    ok = NativeBridge.init(dictDir)
                } catch (t: Throwable) {
                    Log.w(TAG, "引擎初始化失败", t)
                }
                val finalOk = ok
                CrashJournal.markStage(applicationContext, "engine.init.end:$finalOk")
                mainHandler.post {
                    if (destroyed) return@post
                    engineReady = finalOk
                    engineStarting = false
                    logv { "native init($dictDir) -> $finalOk 用时 ${SystemClock.elapsedRealtime() - startTime} ms" }
                    if (finalOk) {
                        learningOn = wantLearning
                        neuralRerankOn = wantNeural
                        fuzzyOn = wantFuzzy
                        autocorrectOn = wantAutocorrect
                        cachedAutocorrect = wantAutocorrect
                        applyLearningMode()
                        applyFuzzyMode()
                        syncContextPredictionsToEngine()
                        syncTypedHistoryToEngine()
                        refreshCandidateBar()
                        updateAutoCaps()
                        drainPendingEngineKeys()
                        warmAuxiliaryDecoders()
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
     * 后台预热英文神经校对组件：ONNX Runtime 会话创建放到 initWorker，
     * 首次在英文模式按空格时不再临时构造导致掉帧。
     */
    private fun warmAuxiliaryDecoders() {
        if (auxWarmed || destroyed) return
        auxWarmed = true
        try {
            initWorker.execute {
                if (destroyed) return@execute
                if (destroyed) return@execute
                try {
                    localPredictor
                } catch (t: Throwable) {
                    Log.w(TAG, "预热本地联想词对失败", t)
                }
                if (destroyed) return@execute
                try {
                    if (!typedHistoryInitialized && !destroyed) typedHistoryStore // 触发懒加载预热
                } catch (t: Throwable) {
                    Log.w(TAG, "预热已上屏记忆失败", t)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "提交预热任务失败", t)
        }
    }

    /** 引擎就绪后回放冷启动窗口内暂存的按键 */
    private fun drainPendingEngineKeys() {
        if (pendingEngineKeys.isEmpty() || destroyed) return
        val pending = ArrayList<String>(pendingEngineKeys.size)
        while (pendingEngineKeys.isNotEmpty()) pending.add(pendingEngineKeys.removeFirst())
        logv { "回放启动期间按键 ${pending.size} 个" }
        for (k in pending) {
            if (destroyed) break
            onKey(k)
        }
    }

    /** 按当前输入框类型切换学习写入（密码等敏感输入框静音学习写入并关闭联想；读取与候选排序不变） */
    private fun applyLearningMode() {
        if (!NativeBridge.isLoaded || !engineReady) return
        val want = learningAllowed()
        val predictionWant = predictionAllowed()
        val typedAllowed = !privateInput && cachedLearning
        val clearCorrection = privateInput
        enginePost {
            if (learningOn != want) {
                val ok = try { NativeBridge.setLearningEnabled(want) } catch (t: Throwable) {
                    Log.w(TAG, "切换学习开关失败", t); false
                }
                if (ok) learningOn = want else Log.w(TAG, "切换学习开关未生效 want=$want")
            }
            try { NativeBridge.setPredictionAllowed(predictionWant) } catch (t: Throwable) {
                Log.w(TAG, "切换联想开关失败", t)
            }
            try { NativeBridge.setTypedHistoryAllowed(typedAllowed) } catch (t: Throwable) {
                Log.w(TAG, "切换已上屏记忆开关失败", t)
            }
            if (clearCorrection) {
                // 私有输入不应用任何纠错合并（探测路径本身也不运行）；清掉上一输入框的纠错状态
                try { NativeBridge.setCorrectionWords("", emptyArray()) } catch (_: Throwable) {}
            }
        }
    }

    /** 同步设置页的全拼模糊音开关；变化时重建会话（保留当前学习状态） */
    private fun applyFuzzyMode() {
        if (!NativeBridge.isLoaded || !engineReady) return
        val want = Prefs.fuzzyPinyinEnabled(this)
        if (fuzzyOn == want) return
        val session = inputSessionToken
        enginePostResult({ res ->
            val ok = res.getOrDefault(false)
            if (session != inputSessionToken) return@enginePostResult
            if (ok) { fuzzyOn = want; refreshCandidateBar() } else Log.w(TAG, "切换模糊音未生效 want=$want")
        }) { NativeBridge.setFuzzyEnabled(want) }
    }

    /** 同步设置页的自动纠错开关；变化时重建会话，关闭后清空当前纠错缓存 */
    private fun applyAutocorrectMode() {
        if (!NativeBridge.isLoaded || !engineReady) return
        val want = Prefs.autocorrectEnabled(this)
        cachedAutocorrect = want
        if (autocorrectOn == want) return
        val session = inputSessionToken
        enginePostResult({ res ->
            val ok = res.getOrDefault(false)
            if (session != inputSessionToken) return@enginePostResult
            if (ok) {
                autocorrectOn = want
                if (!want) {
                    correctionPreedit = ""
                    correctionWords = emptyList()
                }
                refreshCandidateBar()
            } else {
                Log.w(TAG, "切换自动纠错未生效 want=$want")
            }
        }) {
            val ok = NativeBridge.setAutocorrectEnabled(want)
            if (ok && !want) {
                try { NativeBridge.setCorrectionWords("", emptyArray()) } catch (_: Throwable) {}
            }
            ok
        }
    }

    /** 同步设置页的神经整句重排开关；变化时重建会话，模型缺失时引擎自动回退 */
    private fun applyNeuralRerankMode() {
        if (!NativeBridge.isLoaded || !engineReady) return
        val want = Prefs.neuralRerankEnabled(this)
        if (neuralRerankOn == want) return
        val session = inputSessionToken
        enginePostResult({ res ->
            val ok = res.getOrDefault(false)
            if (session != inputSessionToken) return@enginePostResult
            if (ok) {
                neuralRerankOn = want
                refreshCandidateBar()
                logv { "神经整句重排 -> $want" }
            } else {
                Log.w(TAG, "神经整句重排切换未生效 want=$want")
            }
        }) { NativeBridge.setNeuralRerankEnabled(want) }
    }

    /** 进入输入框/视图显示时刷新偏好缓存；热路径（按键、上屏、候选刷新）只读缓存字段 */
    private fun refreshCachedPrefs() {
        cachedLearning = Prefs.learningEnabled(this)
        cachedPrediction = Prefs.predictionEnabled(this)
        cachedAutocorrect = Prefs.autocorrectEnabled(this)
    }

    /** 当前是否允许学习：非敏感输入框 + 设置页未关闭「自动学习」 */
    private fun learningAllowed(): Boolean = !privateInput && cachedLearning

    /** 当前是否允许联想：中文模式 + 非敏感输入框 + 设置未关闭 */
    private fun predictionAllowed(): Boolean = chineseMode && !privateInput && cachedPrediction

    /** 判断输入框是否属于不应学习/联想的敏感类型（密码、IME_FLAG_NO_PERSONALIZED_LEARNING） */
    private fun isSensitiveInput(attribute: EditorInfo?): Boolean {
        if (attribute == null) return false
        return SensitiveInputPolicy.isSensitive(attribute.inputType, attribute.imeOptions)
    }

    /**
     * 按 EditorInfo.hintLocales（及邮箱/URI/FORCE_ASCII 兜底）预切换中英文链路。
     * 只在进入新输入框（restarting=false）时应用，避免覆盖用户在同一输入框内手动切换的语言。
     */
    private fun applyHintedLanguage(attribute: EditorInfo?, restarting: Boolean) {
        if (restarting) return
        val locales = attribute?.hintLocales
        val tags = if (locales != null && !locales.isEmpty) {
            (0 until locales.size()).map { locales[it].toLanguageTag() }
        } else {
            null
        }
        val want = HintLocalePolicy.resolve(tags, attribute?.inputType ?: 0, attribute?.imeOptions ?: 0) ?: return
        if (want == chineseMode) return
        chineseMode = want
        lastAppliedSnapshotDigestValid = false
        composingNow = false
        inputView?.setChineseMode(chineseMode)
        logv { "hintLocales 预切换: ${if (chineseMode) "中文(全拼)" else "英文"}" }
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // 敏感输入框（密码等）：关闭引擎学习与联想，且不上报任何上下文
        privateInput = isSensitiveInput(attribute)
        refreshCachedPrefs()

        // 新输入框：按 hintLocales 预切换语言（手动切换后同输入框 restart 不会被覆盖）
        applyHintedLanguage(attribute, restarting)
        // 切换输入框时丢弃上一次的未完成组字与联想上下文，避免拼音串/上下文带到新输入框
        contextHistory.setLength(0)
        lastCommittedToken = ""
        localWordsByDisplay = null
        clearSpaceConvert()
        clearRepeatPunctuation()
        clearPairedPunctuation()
        pendingEngineKeys.clear()
        cancelPredictionRefill()
        cancelPendingAction()
        clearAuxState()
        // 已初始化时只做轻量版本检查；首次加载已放到 initWorker 预热，避免 onStartInput 主线程读盘。
        if (localPredictorInitialized) localPredictor.reload()
        if (typedHistoryInitialized) typedHistoryStore.reload()
        lastSelStart = -1
        lastSpaceAt = 0L
        selectionEchoTracker.reset()
        composingNow = false
        clearRecentTouches()
        clearPresentation()
        if (NativeBridge.isLoaded) {
            inputSessionToken++
            selectInFlight = false
            invalidateEngineSnapshots()
            enginePost {
                try { NativeBridge.reset() } catch (t: Throwable) { Log.w(TAG, "输入框切换 reset 失败", t) }
                if (engineReady) try {
                    NativeBridge.setRescoringContext("")
                    NativeBridge.setContextPredictions(emptyArray())
                    NativeBridge.setCorrectionWords("", emptyArray())
                } catch (_: Throwable) {}
            }
            syncTypedHistoryToEngine()
            applyLearningMode()
            // inputSessionToken 已递增后再同步模式开关，避免刚发出的回包被旧会话校验丢弃
            applyFuzzyMode()
            applyAutocorrectMode()
        }
        // 根据输入框的 imeOptions 决定右下角动作键的文字与动作
        applyEditorAction(attribute)
        refreshCandidateBar()
        scheduleIdleAssistRefresh()
        logv { "onStartInput restarting=$restarting action=$actionId" }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        // 离开输入框：丢弃未完成组字、上下文与候选栏，并取消旧会话的联想回填
        cancelPredictionRefill()
        cancelPendingAction()
        contextHistory.setLength(0)
        lastCommittedToken = ""
        lastSelStart = -1
        lastSpaceAt = 0L
        selectionEchoTracker.reset()
        composingNow = false
        clearSpaceConvert()
        clearRepeatPunctuation()
        clearPairedPunctuation()
        pendingEngineKeys.clear()
        clearPresentation()
        if (localPredictorInitialized) localPredictor.flush()
        if (typedHistoryInitialized) typedHistoryStore.flush()
        currentPreedit = ""
        if (NativeBridge.isLoaded) {
            inputSessionToken++
            selectInFlight = false
            invalidateEngineSnapshots()
            enginePost {
                try { NativeBridge.reset() } catch (t: Throwable) { Log.w(TAG, "离开输入框 reset 失败", t) }
                if (engineReady) try {
                    NativeBridge.setRescoringContext("")
                    NativeBridge.setContextPredictions(emptyArray())
                    NativeBridge.setCorrectionWords("", emptyArray())
                } catch (_: Throwable) {}
            }
        }
        clearInlineSuggestions()
        clearAuxState()
        refreshCandidateBar()
        logv { "onFinishInput" }
    }

    // ---------- Android 11+ 内联自动填充建议 ----------

    @Suppress("NewApi")
    override fun onCreateInlineSuggestionsRequest(extras: Bundle): InlineSuggestionsRequest? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        // 只请求 5 个轻量芯片；不读取/不记录建议内容，由系统自动填充服务直接渲染
        return InlineSuggestionCompat.buildRequest(resources.displayMetrics.density)
    }

    @Suppress("NewApi")
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val suggestions = InlineSuggestionCompat.suggestionsOf(response)
        val host = inputView ?: return true
        val gen = ++inlineGeneration
        host.beginInlineSuggestions()
        if (suggestions.isEmpty()) return true
        for (suggestion in suggestions) {
            InlineSuggestionCompat.inflate(this, suggestion, mainExecutor) { view ->
                if (destroyed || gen != inlineGeneration || host !== inputView) return@inflate
                host.addInlineSuggestionView(view)
            }
        }
        return true
    }

    /** 清空内联建议并作废尚未完成的膨胀回调 */
    private fun clearInlineSuggestions() {
        inlineGeneration++
        inputView?.clearInlineSuggestions()
    }

    /**
     * 禁用系统全屏提取模式（横屏 / 全屏 App 会触发）：
     * 默认实现在横屏时把输入法切到 extract 全屏布局，输入视图会被拉成接近整屏高，
     * 触发首帧高度守门并误切到 SafeInputView（用户看到“安全键盘”）。
     * 米兰键盘自身按屏幕底部高度布局，始终返回 false 以保持正常底部键盘。
     */
    override fun onEvaluateFullscreenMode(): Boolean = false

    /**
     * 即使框架/OEM 仍按全屏模式回调，也强制输入法窗口保持底部 WRAP_CONTENT。
     * 部分 ColorOS / 全屏 App 会忽略 onEvaluateFullscreenMode 的返回值，
     * 把窗口设成 MATCH_PARENT，导致输入视图高度等于整屏并触发安全键盘兜底。
     */
    override fun onConfigureWindow(win: Window, isFullscreen: Boolean, isCandidatesOnly: Boolean) {
        super.onConfigureWindow(win, false, isCandidatesOnly)
        try {
            win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            win.setGravity(Gravity.BOTTOM)
        } catch (t: Throwable) {
            CrashJournal.record(applicationContext, t, "onConfigureWindow.forceWrap")
        }
    }

    /** 把输入法窗口从误设的全屏高度纠正回底部 WRAP_CONTENT（仅属性异常时触发）。 */
    private fun enforceBottomWrapWindow(note: String) {
        try {
            val win = window?.window ?: return
            val lp = win.attributes
            if (lp.height != WindowManager.LayoutParams.WRAP_CONTENT || isFullscreenMode) {
                win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
                win.setGravity(Gravity.BOTTOM)
                CrashJournal.markStage(
                    applicationContext,
                    "$note oldH=${lp.height} oldGravity=${lp.gravity} fullscreen=$isFullscreenMode"
                )
            }
        } catch (t: Throwable) {
            CrashJournal.record(applicationContext, t, "enforceBottomWrapWindow")
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (HidePolicy.shouldSuppressStartView()) {
            requestHideSelf(0)
            return
        }
        CrashJournal.markStage(applicationContext, "ImeService.onStartInputView")
        if (engineReady) {
            applyFuzzyMode()
            applyAutocorrectMode()
        }
        clearInlineSuggestions()
        // 合并为一条主线程消息：视图挂到窗口后再量底部避让、同步词库与外观（少两次消息调度）
        mainHandler.post {
            refreshBottomPaddingIfIdle()
            syncClipboardFromStore()
            captureClipboard()
            refreshCachedPrefs()
            applyLearningMode()
            applyNeuralRerankMode()
            refreshCandidateBar()
            val night = systemNightMode()
            if (night != darkTheme) setupGlass(night)
            applyAppearance()
            inputView?.applyPrefs()
            inputView?.setMaxVisible(Prefs.candMax(this))
            inputView?.setCandTextSize(Prefs.candFontSp(this))
            applyInputType(info?.inputType)
            updateAutoCaps()
            updateActionEnabled()
            scheduleIdleAssistRefresh()
            if (!engineReady && !engineStarting) containerRef?.let { scheduleEngineStart(it) }
        }
    }

    /** 输入框类型联动：纯数字/电话输入框自动切到九宫格数字键盘，其余回 26 键 */
    private fun applyInputType(type: Int?) {
        val kb = inputView ?: return
        val cls = type?.and(EditorInfo.TYPE_MASK_CLASS)
        if (cls == EditorInfo.TYPE_CLASS_NUMBER || cls == EditorInfo.TYPE_CLASS_PHONE) {
            kb.setPage(KeyboardUi.PAGE_NUM)
        } else {
            kb.setPage(KeyboardUi.PAGE_LETTERS)
        }
    }

    private var lastSelStart = -1
    private val autoCapsRunnable = Runnable { updateAutoCaps() }

    /**
     * 英文句首自动大写：光标前为空、换行或句末标点时打开。
     * getTextBeforeCursor 是跨进程调用，每次光标变化都同步查会拖慢输入：
     * 只在英文模式、光标位置真的变了才查，并合并到下一帧（16ms）。
     */
    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int,
        newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        // 发送键等待窗口：commitText/finishComposingText 引起的迟到光标回报绝不能取消组字或清空预编辑
        if (actionCommitPending) {
            if (newSelStart == newSelEnd) lastSelStart = newSelStart
            return
        }
        val echo = selectionEchoTracker.isEcho(newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (actionNeedsText) scheduleActionState()
        val prevSelStart = lastSelStart
        if (newSelStart == newSelEnd) lastSelStart = newSelStart
        // 命中预期回声：这是输入法自己编辑的迟到回报，直接忽略，绝不能让它取消刚开始的新组字
        if (echo) return
        // 用户真实移动了光标（非输入法提交后的回声）：刚上屏标点不再位于空格触发位置
        if (newSelStart != prevSelStart) {
            lastSpaceAt = 0L
            clearSpaceConvert()
            clearRepeatPunctuation()
            clearPairedPunctuation()
            // 光标移动后刷新邮箱/算式空闲候选（无组字时；密码框内部会跳过）
            if (!composingNow && auxMode != 0) clearAuxState()
            if (!composingNow) scheduleIdleAssistRefresh()
        }
        if (chineseMode) {
            // 只有系统给出有效组字范围、且光标明确落到范围之外，才认为是用户真正移动光标并取消组字
            if (composingNow && selectionEchoTracker.isCursorOutsideRange(newSelStart, candidatesStart, candidatesEnd)) {
                cancelComposingForCursorMove()
            }
            return
        }
        if (newSelStart != newSelEnd || newSelStart == prevSelStart) return
        mainHandler.removeCallbacks(autoCapsRunnable)
        mainHandler.postDelayed(autoCapsRunnable, 16L)
    }

    /** 用户真实把光标移出组字范围：丢弃未完成拼音，避免旧组字悬挂在新光标位置 */
    private fun cancelComposingForCursorMove() {
        if (!chineseMode || !composingNow) return
        invalidateEngineSnapshots()
        composingNow = false
        currentPreedit = ""
        enginePost { NativeBridge.reset() }
        refreshCandidateBar()
        updateActionEnabled()
        logv { "光标移出组字范围，已取消组字" }
    }

    private fun updateAutoCaps() {
        val kb = inputView ?: return
        if (chineseMode || privateInput) {
            kb.setAutoCaps(false)
            return
        }
        val before = try {
            currentInputConnection?.getTextBeforeCursor(1, 0)?.toString()
        } catch (_: Throwable) {
            null
        }
        val start = before.isNullOrEmpty() || before.last() in ".!?。！？\n"
        kb.setAutoCaps(start)
    }

    /** 空输入时禁用发送键：16ms 合并查询输入框文本，避免每次光标变化都跨进程查询 */
    private val actionStateRunnable = Runnable { updateActionEnabled() }

    private fun scheduleActionState() {
        mainHandler.removeCallbacks(actionStateRunnable)
        mainHandler.postDelayed(actionStateRunnable, 16L)
    }

    private fun hasInputText(): Boolean {
        val ic = currentInputConnection ?: return false
        return try {
            val before = ic.getTextBeforeCursor(1, 0)
            val after = ic.getTextAfterCursor(1, 0)
            !before.isNullOrEmpty() || !after.isNullOrEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    private fun updateActionEnabled() {
        val kb = inputView ?: return
        // 兜底：currentPreedit 可能被异步快照竞态清空，而候选栏仍展示拼音/英文原文；
        // 此时发送键必须保持可用，否则用户点发送会被置灰拦截（v0.9.85 真机复现）。
        val shownPreedit = effectivePreedit()
        // 有可见预编辑/组字态时直接可用（顺带避免无谓的跨进程 hasInputText 查询）
        val enabled = !actionNeedsText || shownPreedit.isNotBlank() || composingNow || hasInputText()
        kb.setActionEnabled(enabled)
    }

    /** 当前要上屏的预编辑原文：优先 currentPreedit，空则兜底取候选栏实际展示的预编辑 */
    private fun effectivePreedit(): String =
        ActionKeyCommitPolicy.resolvePreedit(currentPreedit, inputView?.displayedPreedit())

    /** 使尚未触发的延迟发送动作失效（切换输入框/离开输入框） */
    private fun cancelPendingAction() {
        pendingActionToken++
        actionCommitPending = false
    }

    /** 空格滑动移光标：每次一格（左右方向键） */
    private fun moveCursor(dir: Int) {
        try {
            sendDownUpKeyEvents(if (dir < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
        } catch (_: Throwable) {
        }
    }

    /** 系统请求输入视图时创建键盘表面（默认原生自绘，可选 Compose 实验外观） */
    override fun onCreateInputView(): View {
        return try {
            CrashJournal.markStage(applicationContext, "ImeService.onCreateInputView.start")
            cancelHealthCheck()
            val gen = healthCheckGeneration
            val view = createInputViewInternal()
            CrashJournal.markStage(applicationContext, "ImeService.onCreateInputView.end ${view.javaClass.simpleName}")
            verifyInputViewShown(view, 0, gen)
            view
        } catch (t: Throwable) {
            CrashJournal.record(this, t, "ImeService.onCreateInputView")
            diagToastFailure("界面初始化失败 " + t.javaClass.simpleName)
            buildFallbackInputView(t)
        }
    }

    /**
     * 首帧尺寸自检 —— 输入法窗口是 WRAP_CONTENT，这一条最容易出致命回归：
     * 只要某个输入视图把键盘写成「height=0 + weight=1」，LinearLayout 在 AT_MOST 下会先把自身
     * 高度算成「非权重子 View 之和」（≈一条候选栏），再把剩余空间（≈0）分给权重子 View，
     * 于是键盘量成 0 高 —— 窗口弹出来了但用户只看到一条细线，感知就是「键盘弹不出来」。
     * v0.9.81 的 SafeInputView 与 v0.9.82 的 NativeInputView 都栽在这里，所以这里加一道
     * 运行期守门：高度为 0/不可见/异常占满整屏时，记录现场并自动换纯原生安全键盘。
     */
    @Volatile private var healthCheckGeneration: Long = 0L

    /** 使尚未触发的首帧健康检查失效（切设置/隐藏窗口/切换视图） */
    private fun cancelHealthCheck() { healthCheckGeneration++ }

    private fun verifyInputViewShown(
        view: View,
        attempt: Int = 0,
        gen: Long = healthCheckGeneration,
        tallHealAttempts: Int = 0,
    ) {
        view.postDelayed({
            if (destroyed || gen != healthCheckGeneration) return@postDelayed
            val current: View? = inputView
            if (current !== view) return@postDelayed
            // 还没挂到窗口（系统延迟显示）时最多重试 2 次，不记录异常、不切换
            if (!view.isAttachedToWindow) {
                if (attempt < 2) verifyInputViewShown(view, attempt + 1, gen)
                return@postDelayed
            }
            // 过渡态/不见：直接放行或最多重试，绝不因 isShown=false 判失败
            val winVisible = view.windowVisibility == View.VISIBLE
            if (!view.isShown || !winVisible) {
                if (attempt < 2) verifyInputViewShown(view, attempt + 1, gen)
                return@postDelayed
            }
            val w = view.width
            val h = view.height
            val screenH = resources.displayMetrics.heightPixels
            val tooTall = InputViewHealthPolicy.isTooTall(h, screenH)
            val shouldFallback = InputViewHealthPolicy.shouldFallback(w, h, view.isShown, screenH, winVisible)
            CrashJournal.markStage(applicationContext, "inputview.firstFrame ${w}x$h shown=${view.isShown} tooTall=$tooTall fallback=$shouldFallback fullscreen=$isFullscreenMode")
            // 高度异常先纠正窗口高度（全屏/横屏时系统可能把 IME 窗口设成 MATCH_PARENT），
            // 等一帧重新测量后再判断，避免直接切到同样会被拉高的安全键盘。
            if (tooTall && tallHealAttempts < 1 && view !is SafeInputView) {
                enforceBottomWrapWindow("inputview.firstFrame.tooTall")
                view.requestLayout()
                view.postDelayed({
                    if (destroyed || gen != healthCheckGeneration) return@postDelayed
                    verifyInputViewShown(view, 0, gen, tallHealAttempts + 1)
                }, 120L)
                return@postDelayed
            }
            if (!shouldFallback) return@postDelayed
            // 记录/切换前再次确认仍处于当前输入态、仍是当前视图、窗口可见
            if (destroyed || gen != healthCheckGeneration || inputView !== view || !view.isShown || view.windowVisibility != View.VISIBLE) return@postDelayed
            if (!InputViewHealthPolicy.canRecordFailure(w, h, view.isShown, winVisible)) return@postDelayed
            CrashJournal.record(
                applicationContext,
                IllegalStateException(
                    "输入视图尺寸异常 ${w}x$h shown=${view.isShown} tooTall=$tooTall " +
                        "screenH=$screenH fullscreen=$isFullscreenMode winH=${window?.window?.attributes?.height}"
                ),
                "inputview.firstFrame"
            )
            if (view is SafeInputView) {
                diagToastFailure("键盘高度异常 ${h}px，已尽力兜底")
                return@postDelayed
            }
            diagToastFailure("键盘高度异常 ${h}px，已切换安全键盘")
            try {
                val safe = buildSafeInputView()
                inputView = safe
                containerRef = safe
                setInputView(safe)
                applyAppearance()
                safe.requestApplyInsets()
            } catch (t: Throwable) {
                CrashJournal.record(applicationContext, t, "fallback.toSafeInputView")
            }
        }, 700L)
    }

    /** 把 ImeService 的按键/候选/工具栏回调统一接到任意输入视图上（原生与兜底键盘共用）。 */
    private fun wireInputView(input: ImeInputView) {
        // 触摸/候选回调全部经过 guarded：任何一个按键路径的意外异常都只记现场，
        // 绝不让它冒泡到主线程消息循环把整个输入法进程打死（用户感知就是「键盘突然消失」）。
        input.onKeyListener = { key -> guarded("input.onKey") { onKey(key) } }
        input.onKeyTouchListener = { key, dx, dy -> guarded("input.onKeyTouch") { onLetterTouch(key, dx, dy) } }
        input.onLongPressListener = { guarded("input.onLongPress") { openSettings() } }
        input.onCursorMoveListener = { dir -> guarded("input.onCursorMove") { moveCursor(dir) } }
        input.onSelectListener = { index -> guarded("input.onSelect") { onSelect(index) } }
        // 独立回调一一对应：设置/剪贴板绝不调用 requestHideSelf；只有隐藏按钮进入 hideKeyboard()
        input.onSettingsClick = { guarded("input.onSettingsClick") { openSettings() } }
        input.onClipboardClick = { guarded("input.onClipboardClick") { toggleClipboard() } }
        input.onHideClick = { guarded("input.onHideClick") { hideKeyboard() } }
        input.onToolsClick = { guarded("input.onToolsClick") { toggleTools() } }
        input.onQuickDeleteListener = { guarded("input.onQuickDelete") { quickDeleteBeforeCursor() } }
        input.setChineseMode(chineseMode)
        input.setActionLabel(resolveActionLabel(actionId))
        input.applyPrefs()
        input.setMaxVisible(Prefs.candMax(this))
        input.setCandTextSize(Prefs.candFontSp(this))
    }

    /** 回调边界保护：异常只落现场日志，不打断输入法进程。 */
    private inline fun guarded(note: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            CrashJournal.record(applicationContext, t, note)
        }
    }

    /** 纯原生安全键盘：不依赖 Compose、不依赖自绘 Canvas，最后一道兜底。 */
    private fun buildSafeInputView(): SafeInputView = SafeInputView(this).also { wireInputView(it) }

    /** onCreateInputView 兜底：即使输入视图初始化抛出异常，也让系统仍能弹出一个可读的错误面板并进入设置页。 */
    private fun buildFallbackInputView(t: Throwable): View {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 72, 48, 72)
            setBackgroundColor(0xFF101010.toInt())
        }
        val tv = android.widget.TextView(this).apply {
            text = getString(
                R.string.fallback_init_error,
                t.javaClass.simpleName,
                t.message ?: "",
                t.stackTrace.take(4).joinToString("\n") { it.toString() },
            )
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextIsSelectable(true)
        }
        box.addView(tv)
        val btn = android.widget.Button(this).apply {
            text = "打开米兰键盘设置 / 查看日志"
            setOnClickListener { openSettings() }
        }
        box.addView(btn)
        return box
    }

    private fun createInputViewInternal(): View {
        logv { "onCreateInputView" }
        // 输入视图可能因主题/配置变化重建：丢弃旧面板引用与旧 decor 监听，避免新面板挂到已脱离的旧容器
        clipboardPanel = null
        clipboardOpen = false
        toolsPanel = null
        toolsOpen = false
        clearAuxState()
        clearInlineSuggestions()
        decorLayoutListener?.let { decorBoundView?.removeOnLayoutChangeListener(it) }
        decorBoundView = null
        decorLayoutListener = null
        insetsAnimationCleanup?.invoke()
        insetsAnimationCleanup = null

        // 键盘表面固定为原生自绘 NativeInputView（Canvas，不依赖 Compose / View 树生命周期宿主）；
        // 首帧尺寸异常时上面的回调会兜底切换到纯原生 SafeInputView。
        // v0.9.84 起已整条移除实验性 ComposeInputView 路径与 androidx.compose 依赖。
        val input: ImeInputView = NativeInputView(this)
        wireInputView(input)
        input.setBackdropBlur(GlassSettingsPolicy.blurRadiusPx(Prefs.blurPx(this)))
        inputView = input
        containerRef = input
        hairRef = null
        scheduleActionState()
        if (input is NativeInputView) CrashJournal.markStage(applicationContext, "nativeInputView.created")

        // 先尝试打开整块面板的背景模糊（液态玻璃），再按结果决定面板是否半透明
        setupGlass()
        input.setGlassMode(glassEnabled)
        applyAppearance()

        // 底部避让：监听系统 insets 与窗口实际重叠，只补真正需要的高度。
        // 动画进行中不在 onProgress 里改 padding，统一推迟到动画结束后的最终 Insets 再刷新一次。
        val gate = InsetsRefreshGate()
        insetsGate = gate
        input.setOnApplyWindowInsetsListener { _, insets ->
            if (gate !== insetsGate) return@setOnApplyWindowInsetsListener insets
            navInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            refreshBottomPaddingIfIdle()
            insets
        }
        insetsAnimationCleanup = ImeInsetsAnimationCompat.install(
            view = input,
            gate = gate,
            isCurrent = { gate === insetsGate },
            onFinished = {
                input.post {
                    if (!destroyed && gate === insetsGate && containerRef === input && input.isAttachedToWindow) {
                        updateBottomPadding()
                    }
                }
            }
        )
        input.requestApplyInsets()
        input.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or0, ob ->
            if (l != ol || t != ot || r != or0 || b != ob) {
                mainHandler.removeCallbacks(syncGlassRunnable)
                mainHandler.post(syncGlassRunnable)
            }
        }
        input.post(syncGlassRunnable)
        // 首帧之后再建立引擎会话（500ms 兜底）
        scheduleEngineStart(input)
        // 系统抬高键盘会重新布局输入法窗口：窗口位置/尺寸一变就重算底部避让
        val decor = window?.window?.decorView
        if (decor != null && decorBoundView !== decor) {
            decorBoundView = decor
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                refreshBottomPaddingIfIdle()
            }
            decorLayoutListener = listener
            decor.addOnLayoutChangeListener(listener)
        }
        return input
    }

    /**
     * 面板底色：深浅色 + 不透明度滑杆 + 模糊可用性统一由 [GlassSettingsPolicy] 计算。
     * - 深色：#060606 半透明，模糊不可用/降级时压到可读底线，保证白字清晰；
     * - 浅色：#F8F8F8 面板基色，按不透明度映射。
     */
    private fun panelColor(): Int {
        val style = GlassSettingsPolicy.panelStyle(
            isDark = darkTheme,
            opacityPercent = Prefs.bgOpacity(this),
            blurPx = Prefs.blurPx(this),
            blurAvailable = glassBlurActive,
        )
        return (style.alpha shl 24) or (style.baseRgb and 0x00FFFFFF)
    }

    /**
     * 面板背景：
     * - 真毛玻璃生效（glassBlurActive）→ 上圆角的磨砂玻璃板（半透明黑渐变，透出糊掉的背景）；
     * - 毛玻璃不可用 → 与参考输入法截图完全一致的实色 #060606 方底（无圆角、无渐变、无发丝线）。
     */
    private fun panelDrawable(): GradientDrawable {
        // 液态玻璃为默认外观：面板保持完全透明感的极淡白色水光（不再用会发灰的冷蓝底板），
        // 且默认不做顶部大圆角——圆角完全交给设置项「开启键盘圆角」，不再被 glass 强制覆盖。
        val glass = glassEnabled
        // 玻璃外观强制直角无圆角（即使旧版本保存过 kb_corners=true），实色深色模式仍尊重设置
        val corners = !glass && Prefs.corners(this)
        val r = if (corners) PANEL_CORNER_DP * resources.displayMetrics.density else 0f
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            if (glass) {
                // 半透明磨砂面板：保留方角、中性白，不再铺实色；背后内容经模糊子窗口透出。
                // 透明度跟随设置滑杆（默认 50 档 → 顶部约 30% 白 / 底部约 23% 白）。
                val topA = GlassSettingsPolicy.glassTopAlpha(Prefs.bgOpacity(this@ImeService))
                val botA = GlassSettingsPolicy.glassBottomAlpha(Prefs.bgOpacity(this@ImeService))
                colors = intArrayOf(
                    (topA shl 24) or KeyboardPalette.LIGHT_PLATTER_RGB,
                    (botA shl 24) or KeyboardPalette.LIGHT_PLATTER_RGB,
                )
                orientation = GradientDrawable.Orientation.TOP_BOTTOM
            } else {
                setColor(panelColor())
            }
        }
    }

    /** 透明度 / 圆角 / 模糊强度变化后刷新面板外观（返回输入法时调用） */
    private fun applyAppearance() {
        val glass = glassEnabled
        containerRef?.background = panelDrawable()
        hairRef?.setBackgroundColor(hairColor())
        inputView?.setGlassMode(glass)
        inputView?.setGlassOpacity(Prefs.bgOpacity(this))
        inputView?.setBackdropBlur(GlassSettingsPolicy.blurRadiusPx(Prefs.blurPx(this)))
        if (!glass) {
            val rounded = Prefs.corners(this)
            val opaque = Prefs.bgOpacity(this) >= 100
            val childBg = when {
                // 深色：按不透明度滑杆给半透明暗底（模糊兜底时由 policy 压到可读底线）
                darkTheme -> panelColor()
                rounded || !opaque -> Color.TRANSPARENT
                else -> COLOR_PANEL_SOLID
            }
            inputView?.setPanelBg(childBg)
        }
        syncGlassBlur()
        clipboardPanel?.setDarkMode(darkTheme)
    }

    /** 面板顶部发丝线颜色：只有磨砂玻璃板才画；实色 #060606 时与参考截图一样没有线 */
    private fun hairColor(): Int = 0x00000000

    /**
     * 透明液态玻璃：面板与键帽都是半透明玻璃体，背后 App 清晰透出来。
     *
     * 这里刻意**不用**系统的窗口模糊（FLAG_BLUR_BEHIND / setBackgroundBlurRadius）：
     * 这两个 API 按整个输入法窗口计算，而 Android 15+ 的输入法窗口铺满全屏，
     * 一开就会把键盘上方整块屏幕一起糊掉。宁可要清晰的玻璃，也不要整屏起雾。
     */
    private fun systemNightMode(config: Configuration = resources.configuration): Boolean =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** 系统深浅色切换时实时刷新（键盘正在显示也能立即换肤） */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转/进入全屏时系统可能重新布局 IME 窗口，延迟一帧纠正
        mainHandler.post { enforceBottomWrapWindow("onConfigurationChanged") }
        val night = systemNightMode(newConfig)
        if (night == darkTheme) return
        setupGlass(night)
        applyAppearance()
        inputView?.invalidate()
    }

    private fun setupGlass(night: Boolean = systemNightMode()) {
        darkTheme = night
        // glassEnabled 只选择键帽/候选的配色主题：浅色走玻璃体（白键深字），深色走扁平深灰键白字。
        // 面板透明度与背后毛玻璃不再由这里短路，统一由 applyAppearance/syncGlassBlur +
        // GlassSettingsPolicy 按深浅色、opacity、blurPx 与模糊可用性计算。
        glassEnabled = !night
        // 关键三件套：窗口本身必须是「透明格式 + 透明背景 + 不压暗」，否则面板再怎么半透明，
        // 底下也只是一块系统给的不透明窗口底，看不到 App。
        val win = window?.window
        if (win != null) {
            try {
                win.setFormat(PixelFormat.TRANSLUCENT)
                win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                val lp = win.attributes
                lp.dimAmount = 0f
                win.attributes = lp
            } catch (t: Throwable) {
                Log.w(TAG, "设置透明窗口失败", t)
            }
        }
        glassBlurActive = false
        logv { "透明玻璃面板，准备毛玻璃子窗口" }
    }

    /**
     * 真·毛玻璃：在输入法窗口下面挂一块只盖住键盘卡片的子窗口（TYPE_APPLICATION_MEDIA），
     * 对它调 setBackgroundBlurRadius。模糊只落在这块矩形里，键盘上方完全不受影响。
     * 深浅色都走这条路径；模糊强度为 0、系统不支持或被帧时间降级时回退半透明暗底。
     * 细节与兜底见 GlassBlurWindow。
     */
    private fun syncGlassBlur() {
        val blurPx = Prefs.blurPx(this)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || blurPx <= 0) {
            glassBlurWindow?.setVisible(false)
            glassBlurActive = false
            return
        }
        val container = containerRef ?: return
        if (container.width <= 0 || container.height <= 0 || !container.isAttachedToWindow) return
        // 输入法主窗口是全屏的，取容器（键盘卡片）在窗口坐标系里的矩形
        val loc = tmpLoc
        container.getLocationInWindow(loc)
        val bounds = glassBounds
        bounds.set(loc[0], loc[1], loc[0] + container.width, loc[1] + container.height)
        // 防御：万一容器被拉成全屏（高度接近屏幕），宁可不开模糊也不整屏糊
        if (bounds.height() >= resources.displayMetrics.heightPixels * 3 / 5) {
            glassBlurWindow?.setVisible(false)
            if (glassBlurActive) {
                glassBlurActive = false
                applyGlassState()
            }
            return
        }
        val blur = glassBlurWindow ?: GlassBlurWindow(this) { window?.window?.decorView }
            .also { glassBlurWindow = it }
        blur.configure(
            radiusPx = GlassSettingsPolicy.blurRadiusPx(blurPx).toInt(),
            cornerTopPx = 0f,
            cornerBottomPx = 0f
        )
        blur.setDegradeLevel(GlassPerfBridge.level)
        blur.setBounds(bounds)
        blur.setVisible(true)
        val active = blur.isActive
        if (active != glassBlurActive) {
            glassBlurActive = active
            logv { "毛玻璃子窗口 active=$active bounds=$bounds" }
            applyGlassState()
        }
    }

    private val syncGlassRunnable = Runnable { syncGlassBlur() }

    private val glassPrefsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_GLASS_PREFS_CHANGED) {
                refreshCachedPrefs()
                applyAppearance()
            }
        }
    }
    private var glassReceiverRegistered = false

    override fun onWindowShown() {
        super.onWindowShown()
        // 兜底纠正：窗口刚显示时再确认一次不是 MATCH_PARENT 全屏高度
        enforceBottomWrapWindow("onWindowShown")
        // 每次呼出键盘都重读透明度/模糊并刷新面板（跨进程设置改动即时生效，无需重开键盘）
        applyAppearance()
        inputView?.setWindowVisible(true)
        attachFrameMetrics()
        // Android 17 QPR2：请求与米兰键盘动效匹配的显隐时长（仅影响系统 IME 窗口过渡，不改应用侧 Insets 动画语义）
        try {
            (window?.window?.decorView ?: inputView)?.let { ImeInsetsAnimationCompat.applyDurationOverrides(it) }
        } catch (t: Throwable) {
            // 该路径在低版本会命中 Build.VERSION.SDK_INT_FULL 之类的链接错误：只记现场，不影响弹键盘
            CrashJournal.record(applicationContext, t, "onWindowShown.insetsAnimation")
        }
        // 窗口刚显示时子窗口的 token 才可用；稍等一帧让布局稳定
        mainHandler.removeCallbacks(syncGlassRunnable)
        mainHandler.postDelayed(syncGlassRunnable, 60L)
    }

    override fun onWindowHidden() {
        cancelHealthCheck()
        detachFrameMetrics()
        GlassPerfBridge.reset()
        mainHandler.removeCallbacks(syncGlassRunnable)
        mainHandler.removeCallbacks(autoCapsRunnable)
        mainHandler.removeCallbacks(actionStateRunnable)
        inputView?.setWindowVisible(false)
        inputView?.cancelPendingInput()
        // 键盘隐藏说明用户已离开当前输入态：丢弃尚未回放的冷启动按键，避免下次弹出时突然插入旧字符
        pendingEngineKeys.clear()
        // 键盘隐藏只停异步重排任务，保留已加载模型暖缓存（UI_HIDDEN 不是内存压力）
        cancelPredictionRefill()
        clearPresentation()
        if (localPredictorInitialized) localPredictor.flush()
        if (typedHistoryInitialized) typedHistoryStore.flush()
        clearInlineSuggestions()
        closeClipboard()
        glassBlurWindow?.setVisible(false)
        // 进程内首次隐藏时检查一次学习库容量（20 万条 / 20MB 上限）；超限才清理并重建会话，
        // 避免重活在按键路径或首次弹出时发生。post 到主线程队列，不阻塞 onWindowHidden 返回。
        if (!learningPruneChecked) {
            learningPruneChecked = true
            mainHandler.post {
                if (destroyed || !engineReady || privateInput || !Prefs.learningEnabled(this)) return@post
                enginePost {
                    try {
                        val removed = NativeBridge.pruneLearning()
                        mainHandler.post {
                            if (removed < 0) {
                                engineReady = false
                                engineStarting = false
                                Log.w(TAG, "学习库清理后重建会话失败")
                            } else if (removed > 0) {
                                logv { "学习库超限，已清理 $removed 条旧记录并重建会话" }
                            }
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "学习库容量维护失败", t)
                    }
                }
            }
        }
        super.onWindowHidden()
        if (glassBlurActive) {
            glassBlurActive = false
            applyGlassState()
        }
    }

    /** 把玻璃状态推到面板与两个自绘 View 上（含深色模式下的实色面板与文字配色） */
    private fun applyGlassState() {
        applyAppearance()
    }

    /**
     * Insets 动画中先挂起 padding 刷新，避免每帧 setPadding 触发输入视图重排；
     * 动画结束后由回调补一次最终刷新。
     */
    private fun refreshBottomPaddingIfIdle() {
        val gate = insetsGate
        if (gate.onInsetsApply()) updateBottomPadding()
    }

    /**
     * 底部导航栏避让：取「窗口底边与屏幕底边的重叠量」和「窗口 navigationBars insets」的较大值。
     * 二者都是 0 说明系统已经把输入法窗口抬到导航栏之上（例如 ColorOS 的键盘抬高），此时不加任何内边距。
     */
    private fun updateBottomPadding() {
        val container = containerRef ?: return
        val decor = window?.window?.decorView
        var overlap = 0
        if (decor != null && decor.height > 0 && decor.isAttachedToWindow) {
            val loc = tmpLoc
            decor.getLocationOnScreen(loc)
            val windowBottom = loc[1] + decor.height
            val screenBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                getSystemService(WindowManager::class.java)?.currentWindowMetrics?.bounds?.bottom ?: 0
            } else {
                @Suppress("DEPRECATION")
                resources.displayMetrics.heightPixels
            }
            if (screenBottom > 0) overlap = (screenBottom - windowBottom).coerceAtLeast(0)
        }
        // 系统导航栏高度（忽略可见性）：窗口是全屏时视图 inset 可能拿不到，这里直接读 WindowMetrics
        val sysNav = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getSystemService(WindowManager::class.java)
                ?.currentWindowMetrics
                ?.windowInsets
                ?.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                ?.bottom ?: 0
        } else {
            navInset
        }
        // 系统资源里的导航栏高度：部分 ROM（ColorOS）上输入法窗口的 windowInsets 恒为 0，
        // 只能靠这个资源值让最后一排键避开三键导航的返回 / 隐藏键盘图标。
        val navRes = legacyNavigationBarHeightPx()
        val lift = (LIFT_DP * resources.displayMetrics.density).toInt()
        val pad = bottomPaddingPx(overlap, navInset, sysNav, navRes, lift)
        if (container.paddingBottom != pad) {
            container.setPadding(0, 0, 0, pad)
            logv { "底部避让 overlap=$overlap inset=$navInset sysNav=$sysNav navRes=$navRes -> padding=$pad" }
        }
    }

    /**
     * 系统导航栏高度资源兜底：部分 ROM（ColorOS）上输入法窗口的 windowInsets 恒为 0，
     * 只能读取框架资源 `navigation_bar_height` 让最后一排键避开三键导航。该读取仅作无 inset 时的兜底，
     * 正常路径仍优先使用 WindowInsets/WindowMetrics，因此在此局部抑制内部资源与反射 API 的 Lint 提示。
     */
    @SuppressLint("DiscouragedApi", "InternalInsetResource")
    private fun legacyNavigationBarHeightPx(): Int {
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else (32f * resources.displayMetrics.density).toInt()
    }

    /** KeyboardView 的按键回调入口：所有按键都在主线程，与 native 调用同线程 */
    private fun onKey(key: String) {
        HidePolicy.onUserInteraction()
        logv { "onKey len=${key.length}" }
        clearInlineSuggestions()
        if (toolsOpen) closeTools()
        // 任何按键都退出空闲助手候选；若输入后仍满足条件（如继续打邮箱域名），commit/快照后再刷新
        clearAuxState()
        val wasSpace = key == KeyboardUi.KEY_SPACE
        val smartPunctuationKey = PunctuationPolicy.isSmartKey(key)
        if (!wasSpace) {
            lastSpaceAt = 0L
            // 任何非空格按键都会让「刚上屏的中文标点」不再是最后一个动作；标点键会在上屏后重新 arm
            clearSpaceConvert()
            // 重复标点只对紧接着再次按下的同一个 `, . :` 生效；候选键留给下方 tryRepeatPunctuation 判断
            if (!smartPunctuationKey) clearRepeatPunctuation()
        }
        if (clipboardOpen) closeClipboard()

        // 中/英切换（不依赖引擎，冷启动期间也立即生效）
        if (key == KeyboardUi.KEY_LANG) {
            toggleLanguage()
            return
        }
        // 动作键：发送 / 搜索 / 前往 / 完成…
        if (key == KeyboardUi.KEY_ACTION) {
            performActionKey()
            return
        }
        if (!NativeBridge.isLoaded || !engineReady) {
            if (NativeBridge.isLoaded && pendingEngineKeys.size < maxPendingEngineKeys &&
                (key == KeyboardUi.KEY_SPACE || key == KeyboardUi.KEY_BACKSPACE || key.length == 1)
            ) {
                pendingEngineKeys.addLast(key)
                logv { "引擎启动中，按键入队 len=${key.length} queue=${pendingEngineKeys.size}" }
            } else {
                logv { "引擎未就绪，忽略按键 len=${key.length}" }
            }
            return
        }
        // 重复标点转中文：2 秒内再次按同一个 `, . :`，且光标前仍是上次输出的半角标点
        if (smartPunctuationKey) {
            if (tryRepeatPunctuation(key[0])) return
            clearRepeatPunctuation()
        }
        // 空格：中文且组字中 = 首选上屏；中文空闲且刚上屏中文标点 = 空格转换（需设置开启）；
        // 空闲时 500ms 内双击空格：英文始终补 `. `，中文需设置开启补 `。`；否则上屏半角空格
        if (key == KeyboardUi.KEY_SPACE) {
            clearRepeatPunctuation()
            if (chineseMode && composingNow) {
                lastSpaceAt = 0L
                selectCandidate(0)
            } else {
                val converted = convertArmedPunctuationOnSpace()
                if (converted != null) {
                    lastSpaceAt = 0L
                    logv { "空格转换 ${converted.length} chars" }
                    return
                }
                val now = SystemClock.uptimeMillis()
                if (lastSpaceAt > 0L) {
                    val before = readTextBeforeCursor(2)
                    val replaceable = DoubleSpacePolicy.isReplaceableSpaceContext(before)
                    val enabled = !chineseMode || Prefs.doubleSpacePeriodEnabled(this)
                    val replacement = DoubleSpacePolicy.replacement(
                        enabled = enabled,
                        nowMs = now,
                        armedAtMs = lastSpaceAt,
                        replaceableContext = replaceable,
                        english = !chineseMode,
                    )
                    if (replacement != null) {
                        val ic = currentInputConnection
                        if (ic != null && ic.deleteSurroundingText(1, 0)) {
                            lastSpaceAt = 0L
                            if (lastSelStart > 0) lastSelStart--
                            if (!privateInput && contextHistory.isNotEmpty() && contextHistory.last() == ' ') {
                                contextHistory.setLength(contextHistory.length - 1)
                            }
                            commitText(replacement)
                            logv { "双击空格补句号" }
                            return
                        }
                    }
                }
                lastSpaceAt = 0L
                commitText(" ")
                lastSpaceAt = if (DoubleSpacePolicy.canArm(" ")) now else 0L
            }
            return
        }
        // 退格：中文且组字中 = 交给引擎删拼音；否则删光标前一个字符
        if (key == KeyboardUi.KEY_BACKSPACE) {
            if (PredictionMergePolicy.shouldDismissPredictionOnBackspace(
                    chineseMode, inputView?.isPredictionShowing() == true, composingNow)) {
                // 联想态首次退格：仅退出联想、不删输入框已有文字；第二次退格才走正常删字
                inputView?.dismissPrediction()
                lastCommittedToken = ""
                return
            }
            if (chineseMode && composingNow) {
                popRecentTouch()
                pushSnapshotAsync(key)
            } else {
                deleteBackward()
            }
            return
        }

        // 以下只处理单字符（字母 / 数字 / 标点 / 符号）
        if (key.length != 1) {
            if (VERBOSE) Log.w(TAG, "未知按键（长度 ${key.length}）")
            return
        }
        val c = key[0]

        // 字母键
        if (c in 'a'..'z' || c in 'A'..'Z') {
            if (!chineseMode) {
                // v0.9.97 精简英文核心：英文模式仅字母直上屏（Shift 保留大写），无候选/纠错/自动替换。
                commitText(key)
                return
            }
            if (c in 'A'..'Z') {
                // 中文模式下按了 Shift：
                // - 没有组字：作为大写字母直接上屏（如 Wi-Fi 的 W）
                // - 正在组字：忽略 Shift，按小写字母继续拼拼音，避免把拼音打断
                if (!composingNow) {
                    commitText(key)
                    return
                }
                pushLetter(c.lowercaseChar())
            } else {
                pushLetter(c)
            }
            return
        }

        // 数字 / 标点 / 符号：中文模式映射全角中文标点；英文模式直接提交最基础字符。
        commitPunctuation(key)
    }

    /** 把一个字母推给引擎，并刷新候选栏与日志 */
    /** 把一个字母推给引擎：词典查询/解码在 milanime-engine 线程异步完成，主线程不等待 */
    private fun pushLetter(c: Char) {
        // 乐观标记组字态，保证紧接着的空格/退格/标点按键能按组字语义进入引擎队列（顺序由单线程队列保证）
        if (chineseMode) composingNow = true
        pushSnapshotAsync(LETTER_KEYS[c - 'a'])
    }

    /**
     * 上屏标点 / 数字 / 符号等辅助文本：若中文模式正在组字，先一次 JNI 选中首选上屏并收拢组字，
     * 再提交辅助文本，避免「标点跑到首选词前面」或拼音组字一直悬挂。
     */
    private fun commitAuxiliaryText(
        text: String,
        armSpaceConvert: Boolean = false,
        pairedClosing: String? = null,
    ) {
        if (chineseMode && composingNow) {
            val preeditBefore = currentPreedit
            val session = inputSessionToken
            val first = engineIndex(0).coerceAtLeast(0)
            invalidateEngineSnapshots()
            // 异步收拢：selectSnapshot 与此前已接收按键严格 FIFO；若仍有剩余字母同任务内 reset，再回主线程上屏标点
            enginePostResult({ res ->
                if (session != inputSessionToken) return@enginePostResult
                var staleDiscarded = false
                res.onSuccess { s ->
                    if (s.isNotEmpty()) {
                        if (s[0].isNotEmpty()) {
                            rememberTyped(preeditBefore, s[0])
                            commitText(s[0])
                        }
                        // s[1]=="1" 表示选首选后仍有剩余字母，引擎已在任务内 reset 丢弃；
                        // 此时旧快照仍带剩余组字，不能回写到候选栏，否则标点之后会残留过期拼音候选
                        staleDiscarded = s.size > 1 && s[1] == "1"
                        if (!staleDiscarded) applySnapshot(s, 1)
                    }
                }.onFailure { t ->
                    Log.w(TAG, "收拢组字失败", t)
                    staleDiscarded = true
                    enginePost { try { NativeBridge.reset() } catch (_: Throwable) {} }
                }
                if (staleDiscarded) {
                    composingNow = false
                    currentPreedit = ""
                    displayMap = null
                    localWordsByDisplay = null
                    clearPresentation()
                    inputView?.setState("", emptyList())
                    updateActionEnabled()
                }
                composingNow = false
                commitText(text)
                if (pairedClosing != null) appendPairedClosing(pairedClosing, session)
                else if (armSpaceConvert) armSpaceConvertIfPunctuation(text, session)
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
        commitText(text)
        if (pairedClosing != null) appendPairedClosing(pairedClosing, inputSessionToken)
        else if (armSpaceConvert) armSpaceConvertIfPunctuation(text, inputSessionToken)
    }

    /**
     * v0.9.231：智能标点上下文（水杉 0.11.0）与成对标点、重复标点的统一入口。
     * 优先级：成对闭合跨过 → 智能半角 `, . :` → 成对打开自动补后半 → 普通标点映射。
     */
    private fun commitPunctuation(key: String) {
        val pairedEnabled = chineseMode && Prefs.pairedPunctuationEnabled(this)
        if (!pairedEnabled) pairedPunctuationStack.clear()
        val mapped = if (chineseMode) mapChinesePunctuation(key) else mapEnglishPunctuation(key)
        // 1) 成对：空闲时按闭合符号，尝试跨过光标右侧刚补的后半个
        if (pairedEnabled && !composingNow && PairedPunctuationPolicy.isClosingSymbol(mapped)) {
            if (stepOverPairedClosing(mapped)) return
        }
        // 2) 智能标点：中文空闲、ASCII 数字/字母后 `, . :` 保持半角（3.14 / 12:30 / v1.2）
        if (chineseMode && !composingNow && PunctuationPolicy.isSmartKey(key) &&
            Prefs.smartPunctuationEnabled(this) &&
            PunctuationPolicy.shouldUseAscii(
                chineseMode = true,
                smartPunctuation = true,
                composing = false,
                key = key,
                beforeCursor = readTextBeforeCursor(2),
            )
        ) {
            commitSmartAsciiPunctuation(key)
            return
        }
        // 3) 成对：输入前半个后补后半个，光标停在两半之间；自动闭合时不 arm 空格转换
        val completion = if (pairedEnabled) {
            PairedPunctuationPolicy.completion(mapped, enabled = true)
        } else {
            null
        }
        if (completion != null) {
            commitAuxiliaryText(mapped, armSpaceConvert = false, pairedClosing = completion.closing)
        } else {
            commitAuxiliaryText(mapped, armSpaceConvert = chineseMode)
        }
    }

    /** 智能标点成功输出半角 `, . :` 后立即 arm 2 秒重复标点快照。 */
    private fun commitSmartAsciiPunctuation(key: String) {
        if (currentInputConnection == null) return
        val session = inputSessionToken
        commitText(key)
        repeatPunctuation = RepeatPunctuationPolicy.arm(
            key = key[0],
            committedText = key,
            session = session,
            nowMs = SystemClock.uptimeMillis(),
        )
    }

    /** 2 秒内再次按同一键且光标前仍是上次半角标点：删掉它并改回中文标点。 */
    private fun tryRepeatPunctuation(ascii: Char): Boolean {
        val snapshot = repeatPunctuation ?: return false
        val ic = currentInputConnection ?: return false
        val before = try { ic.getTextBeforeCursor(1, 0)?.toString() } catch (_: Throwable) { null }
        val chinese = RepeatPunctuationPolicy.replacement(
            snapshot = snapshot,
            key = ascii,
            session = inputSessionToken,
            nowMs = SystemClock.uptimeMillis(),
            enabled = Prefs.smartPunctuationEnabled(this),
            chineseMode = chineseMode,
            composing = composingNow,
            candidatesVisible = inputView?.isPredictionShowing() == true,
            beforeCursor = before,
        ) ?: return false
        clearRepeatPunctuation()
        if (!ic.deleteSurroundingText(1, 0)) return false
        if (lastSelStart > 0) lastSelStart--
        if (!privateInput && contextHistory.isNotEmpty() && contextHistory.last() == ascii) {
            contextHistory.setLength(contextHistory.length - 1)
        }
        commitText(chinese.toString())
        logv { "重复标点转中文" }
        return true
    }

    /** 成对：自动补上后半个。newCursorPosition=0 让光标留在刚上屏的前半个后面。 */
    private fun appendPairedClosing(closing: String, session: Long) {
        if (session != inputSessionToken || !chineseMode) return
        val ic = currentInputConnection ?: return
        val committed = try {
            ic.commitText(closing, 0)
        } catch (_: Throwable) {
            false
        }
        if (!committed) return
        // 后半个在光标右侧，不影响光标前上下文，不写入 contextHistory；跨过时才补记。
        pairedPunctuationStack.push(closing, session)
        HidePolicy.onUserInteraction()
        logv { "成对标点自动补后半" }
    }

    /** 成对：光标后仍是最内层后半个时，删后重写一次让光标跨过去（不改变可见文本）。 */
    private fun stepOverPairedClosing(closing: String): Boolean {
        if (pairedPunctuationStack.isEmpty()) return false
        val ic = currentInputConnection ?: return false
        val following = readTextAfterCursor(closing.length)
        if (!pairedPunctuationStack.stepOver(closing, inputSessionToken, following)) return false
        val previousCursor = lastSelStart
        try {
            ic.beginBatchEdit()
            try {
                if (!ic.deleteSurroundingText(0, 1)) return false
                if (previousCursor >= 0) {
                    selectionEchoTracker.expectCursorAfterCommit(previousCursor, preeditLength = 0, committedLength = closing.length)
                }
                if (!ic.commitText(closing, 1)) return false
            } finally {
                ic.endBatchEdit()
            }
        } catch (_: Throwable) {
            return false
        }
        if (lastSelStart >= 0) lastSelStart += closing.length
        lastCommittedToken = ""
        appendContextHistoryText(closing)
        syncRescoringContextToEngine()
        HidePolicy.onUserInteraction()
        logv { "成对标点跨过后半" }
        return true
    }

    /** 读取光标前最多 maxChars 个 UTF-16 单元；异常/无连接返回 null，由策略回退。 */
    private fun readTextBeforeCursor(maxChars: Int): CharSequence? {
        val ic = currentInputConnection ?: return null
        return try { ic.getTextBeforeCursor(maxChars, 0) } catch (_: Throwable) { null }
    }

    /** 读取光标后最多 maxChars 个 UTF-16 单元；异常/无连接返回 null，成对标点不跨过。 */
    private fun readTextAfterCursor(maxChars: Int): CharSequence? {
        val ic = currentInputConnection ?: return null
        return try { ic.getTextAfterCursor(maxChars, 0) } catch (_: Throwable) { null }
    }

    private fun mapEnglishPunctuation(key: String): String = when (key) {
        "，" -> ","
        "。" -> "."
        "？" -> "?"
        "！" -> "!"
        "、" -> ","
        "：" -> ":"
        "；" -> ";"
        "（" -> "("
        "）" -> ")"
        "《" -> "<"
        "》" -> ">"
        "〈" -> "<"
        "〉" -> ">"
        "【", "〖" -> "["
        "】", "〗" -> "]"
        "“", "”", "『", "』" -> "\""
        "‘", "’", "「", "」" -> "'"
        "￥" -> "¥"
        else -> key
    }

    /** 常见半角标点到中文全角标点的映射（中文模式）；v0.9.232 支持可选直角引号样式。 */
    private fun mapChinesePunctuation(key: String): String =
        PunctuationStylePolicy.mapChinese(key, Prefs.cornerQuotesEnabled(this))

    /** 中/英切换：切换时丢弃未完成的拼音，避免中文拼音串带进英文模式 */
    private fun toggleLanguage() {
        chineseMode = !chineseMode
        lastAppliedSnapshotDigestValid = false
        composingNow = false
        lastCommittedToken = ""
        lastSpaceAt = 0L
        clearSpaceConvert()
        clearRepeatPunctuation()
        clearPairedPunctuation()
        clearAuxState()
        if (NativeBridge.isLoaded) {
            invalidateEngineSnapshots()
            val predictionWant = predictionAllowed()
            enginePost {
                try {
                    NativeBridge.reset()
                    // 英文模式/敏感输入框/手动关闭时关掉下一词预测（预测只对上屏汉字有意义），普通中文再开
                    NativeBridge.setPredictionAllowed(predictionWant)
                } catch (t: Throwable) { Log.w(TAG, "切换语言 reset 失败", t) }
            }
        }
        mainHandler.removeCallbacks(auxRefreshRunnable)
        mainHandler.post { if (!destroyed) { if (auxMode != 0) clearAuxState(); restoreIdleCandidateBar() } }
        inputView?.setChineseMode(chineseMode)
        lastSelStart = -1
        updateAutoCaps()
        refreshCandidateBar()
        logv { "输入语言: ${if (chineseMode) "中文(全拼)" else "英文"}" }
    }

    /**
     * 动作键：先把未上屏预编辑原文上屏（commitText 必须发生在任何 reset/动作之前），再触发编辑器动作。
     * v0.9.85 P0 修复：未选候选点发送时提交的是空串——改为按 ActionKeyCommitPolicy 显式快照原文并先行提交，
     * 无 EditorInfo action 时提交原文后再补换行。
     */
    private fun performActionKey() {
        val ic = currentInputConnection
        if (ic == null) {
            Log.w(TAG, "performEditorAction: 无输入连接")
            return
        }
        // 可见预编辑原文快照：currentPreedit 可能被异步快照竞态清空，兜底读候选栏当前展示的 preedit
        val preeditNow = effectivePreedit()
        val composingEffective = composingNow || preeditNow.isNotBlank()
        val needSurrounding = preeditNow.isBlank() && !composingNow
        val plan = ActionKeyCommitPolicy.plan(
            preedit = preeditNow,
            composingNow = composingEffective,
            actionId = actionId,
            actionNeedsText = actionNeedsText,
            hasSurroundingText = needSurrounding && hasInputText()
        )
        if (plan == null) {
            // 空输入框的发送键为禁用态：不触发发送
            updateActionEnabled()
            return
        }
        val token = ++pendingActionToken
        ActionKeyCommitPolicy.execute(plan, object : ActionKeyCommitPolicy.Sink {
            override fun beginPendingCommit() {
                // 打开门控并作废在途快照代次（不 clear currentPreedit / 不 reset 引擎）
                actionCommitPending = true
                invalidateEngineSnapshots()
            }

            override fun commitPending(text: String) {
                // 必须走 commitText(原文)：原样字母/拼音串不被首选候选替换
                commitText(text)
                logv { "action 先上屏预编辑 len=${text.length}" }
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
                logv { "上屏换行" }
            }

            override fun performEditorAction(actionId: Int) {
                if (destroyed || token != pendingActionToken) return
                if (currentInputConnection !== ic) {
                    logv { "action 取消：输入连接已切换" }
                    return
                }
                ic.performEditorAction(actionId)
                logv { "performEditorAction($actionId)" }
            }

            override fun finishPendingCommit() {
                if (token == pendingActionToken) actionCommitPending = false
                composingNow = false
                currentPreedit = ""
                clearPresentation()
                inputView?.setState("", emptyList())
                updateActionEnabled()
            }

            override fun resetEngine() {
                if (NativeBridge.isLoaded && engineReady) {
                    enginePost { try { NativeBridge.reset() } catch (_: Throwable) {} }
                    // 必须在 reset 之后再取快照（引擎队列 FIFO），避免旧组字快照把预编辑写回来
                    refreshCandidateBar()
                }
            }

            override fun schedule(delayMs: Long, block: () -> Unit) {
                // 主线程 postDelayed(24~48ms)：等编辑器把 commitText 写进自身文本缓冲之后再发动作
                mainHandler.postDelayed({
                    if (token == pendingActionToken) block()
                }, delayMs)
            }
        })
    }

    /** 从 EditorInfo 取动作并同步到键盘右下角按钮 */
    private fun applyEditorAction(attribute: EditorInfo?) {
        val raw = (attribute?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val type = attribute?.inputType ?: 0
        multiline = (type and EditorInfo.TYPE_MASK_CLASS) == EditorInfo.TYPE_CLASS_TEXT &&
            (type and EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        // 多行输入框或未指定动作：动作键变成「换行」，插入换行符
        if (multiline || raw == EditorInfo.IME_NULL) {
            actionId = EditorInfo.IME_NULL
            actionNeedsText = false
            inputView?.setActionLabel(getString(R.string.action_enter))
            inputView?.setActionEnabled(true)
            return
        }
        actionId = when (raw) {
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_NEXT,
            EditorInfo.IME_ACTION_PREVIOUS,
            EditorInfo.IME_ACTION_DONE -> raw
            // 未指定 / NONE 一律按「完成」处理
            else -> EditorInfo.IME_ACTION_DONE
        }
        actionNeedsText = actionId == EditorInfo.IME_ACTION_SEND && !multiline
        inputView?.setActionLabel(resolveActionLabel(actionId))
        scheduleActionState()
    }

    /** 动作 id → 按钮文案 */
    private fun resolveActionLabel(action: Int): String = when (action) {
        EditorInfo.IME_ACTION_SEND -> getString(R.string.action_send)
        EditorInfo.IME_ACTION_SEARCH -> getString(R.string.action_search)
        EditorInfo.IME_ACTION_GO -> getString(R.string.action_go)
        EditorInfo.IME_ACTION_NEXT -> getString(R.string.action_next)
        EditorInfo.IME_ACTION_PREVIOUS -> getString(R.string.action_previous)
        else -> getString(R.string.action_done)
    }

    /** CandidateBar 的点击回调：选中第 index 个候选并上屏 */
    private fun onSelect(index: Int) {
        if (clipboardOpen) closeClipboard()
        if (toolsOpen) closeTools()
        // v0.9.232：空闲助手候选（邮箱后缀 / 算式结果）先于中文引擎候选处理
        if (auxMode == AUX_EMAIL) { selectAuxEmail(index); return }
        if (auxMode == AUX_ARITH) { selectAuxArithmetic(index); return }
        // v0.9.97：英文模式无候选栏，仅直上屏，不接受英文候选选择。
        if (!chineseMode) return
        if (!NativeBridge.isLoaded || !engineReady) return
        selectCandidate(index)
    }

    /** 异步取出 select 结果与选后快照：排在此前全部已接收按键之后，结果回主线程再上屏 */
    private fun selectCandidate(displayIndex: Int) {
        if (!NativeBridge.isLoaded || !engineReady || selectInFlight) return
        val preeditForHistory = currentPreedit
        val session = inputSessionToken
        val index = engineIndex(displayIndex)
        if (index < 0) {
            val localWord = localWordAt(displayIndex)
            if (localWord != null) {
                rememberTyped(preeditForHistory, localWord)
                commitText(localWord)
                // 引擎里没有这条本地联想，选后丢弃旧联想态；随后按新词展示本地可衔接的下一词
                if (NativeBridge.isLoaded && engineReady) {
                    invalidateEngineSnapshots()
                    val ctx = contextHistory.toString()
                    enginePost {
                        try {
                            NativeBridge.reset()
                            NativeBridge.setRescoringContext(ctx)
                        } catch (_: Throwable) {}
                    }
                }
                composingNow = false
                showLocalPredictions()
                return
            }
            refreshCandidateBar()
            return
        }
        selectInFlight = true
        invalidateEngineSnapshots()
        enginePostResult({ res ->
            selectInFlight = false
            // 输入框/会话已切换：放弃旧会话选择结果，不把词错上屏到新输入框
            if (session != inputSessionToken) return@enginePostResult
            res.onFailure { t ->
                Log.w(TAG, "selectSnapshot 失败", t)
                refreshCandidateBar()
                return@enginePostResult
            }
            val s = res.getOrNull()
            if (s.isNullOrEmpty()) {
                refreshCandidateBar()
                return@enginePostResult
            }
            val text = s[0]
            if (text.isNotEmpty()) {
                rememberTyped(preeditForHistory, text)
                commitText(text)
            }
            applySnapshot(s, 1)
        }) { NativeBridge.selectSnapshot(index) }
    }

    /** 纯本地联想展示：无引擎快照时直接按最近上屏词给出学习到的下一词 */
    private fun localPredictions(limit: Int): List<String> {
        if (lastCommittedToken.isEmpty()) return emptyList()
        return localPredictor.predict(lastCommittedToken, limit)
    }

    /** 展示组字候选的统一入口：记录当前列表快照，并安排长句空闲回填（hint 来自 Rust 快照） */
    private fun presentComposingCandidates(preedit: String, words: List<String>, map: IntArray?, local: Array<String?>?, hint: String) {
        // 发送键等待窗口：旧快照/异步结果不得覆盖正在上屏的预编辑状态
        if (actionCommitPending) return
        displayMap = map
        localWordsByDisplay = local
        presentationSeq++
        if (preedit.isNotEmpty()) currentPreedit = preedit
        inputView?.setState(preedit, words, false, hint)
        // 快照到达后立刻按最新预编辑重算发送键可用态（修 v0.9.85 首键 16ms 计时先到导致发送键一直灰）
        updateActionEnabled()
        scheduleSentenceRefill(preedit)
    }

    private fun cancelSentenceRefill() {
        if (sentenceRefillSeq < 0L) return
        mainHandler.removeCallbacks(sentencePollTask)
        sentenceRefillSeq = -1L
        sentenceRefillPreedit = ""
    }

    /**
     * 长句句模型是空闲后台任务：Rust 负责停键 80ms 防抖、缓存/后台推理判断与 2s 超时；
     * 宿主只每 20ms 问一次 `pollRescoring()`，返回 1 时才刷新候选栏。
     * 轮询只读当前快照，不改输入状态，也不在按键线程等待模型。
     */
    private fun scheduleSentenceRefill(preedit: String) {
        cancelSentenceRefill()
        if (preedit.length < 5 || destroyed) return
        sentenceRefillSeq = presentationSeq
        sentenceRefillPreedit = preedit
        mainHandler.postDelayed(sentencePollTask, sentencePollIntervalMs)
    }

    private fun pollSentenceRefill() {
        if (destroyed || sentenceRefillSeq != presentationSeq || !composingNow || !chineseMode || actionCommitPending) return
        if (sentenceRefillPreedit.isEmpty() || currentPreedit != sentenceRefillPreedit) return
        val seq = sentenceRefillSeq
        enginePost {
            val status = try {
                if (!NativeBridge.isLoaded || !engineReady) -1 else NativeBridge.pollRescoring()
            } catch (t: Throwable) {
                Log.w(TAG, "整句重排轮询失败", t)
                -1
            }
            mainHandler.post {
                if (destroyed || sentenceRefillSeq != seq || seq != presentationSeq) return@post
                if (!composingNow || !chineseMode || actionCommitPending || currentPreedit != sentenceRefillPreedit) return@post
                when (status) {
                    1 -> refreshCandidateBar()
                    0 -> mainHandler.postDelayed(sentencePollTask, sentencePollIntervalMs)
                    else -> Unit
                }
            }
        }
    }

    /** 清空当前候选展示代际并取消未执行的长句回填（隐藏/切换输入框/上屏时调用） */
    private fun clearPresentation() {
        cancelSentenceRefill()
        presentationSeq++
    }

    private fun showLocalPredictions() {
        val bar = inputView ?: return
        clearRecentTouches()
        clearPresentation()
        currentPreedit = ""
        val preds = if (predictionAllowed()) localPredictions(12) else emptyList()
        if (preds.isEmpty()) {
            displayMap = null
            localWordsByDisplay = null
            currentPreedit = ""
            bar.setState("", emptyList())
            updateActionEnabled()
            return
        }
        displayMap = IntArray(preds.size) { -1 }
        localWordsByDisplay = Array<String?>(preds.size) { preds[it] }
        bar.setState("", preds, true)
        updateActionEnabled()
    }

    /** 用引擎当前快照刷新候选栏；未组字或未就绪时清空（自动隐藏） */
    private fun refreshCandidateBar() {
        val bar = inputView ?: return
        if (!chineseMode) {
            if (auxMode == 0) bar.setState("", emptyList(), false)
            updateActionEnabled()
            return
        }
        if (!NativeBridge.isLoaded || !engineReady) {
            displayMap = null
            localWordsByDisplay = null
            composingNow = false
            currentPreedit = ""
            clearPresentation()
            bar.setState("", emptyList())
            updateActionEnabled()
            return
        }
        val gen = engineInputGeneration
        enginePost {
            val snap = try { NativeBridge.snapshot() } catch (t: Throwable) {
                Log.w(TAG, "读取引擎快照失败", t); null
            }
            if (snap == null) return@enginePost
            mainHandler.post {
                if (destroyed || gen != engineInputGeneration) return@post
                applySnapshot(snap)
            }
        }
    }

    private fun typedHistoryAllowed(): Boolean = !privateInput && cachedLearning

    /** 记录本次上屏的字/词：仅非敏感输入框且开启学习时记录 */
    private fun rememberTyped(preedit: String, text: String) {
        if (preedit.isEmpty() || text.isEmpty() || !typedHistoryAllowed()) return
        typedHistoryStore.remember(preedit, text)
        if (NativeBridge.isLoaded && engineReady) {
            enginePost {
                try { NativeBridge.rememberTypedHistory(preedit, text) } catch (t: Throwable) {
                    Log.w(TAG, "同步已上屏记忆失败", t)
                }
            }
        }
    }

    private var predictionRefill1: Runnable? = null
    private var predictionRefill2: Runnable? = null
    private var predictionRefill3: Runnable? = null

    /** v0.9.122：切输入框/离开输入框/窗口隐藏时立即取消尚未执行的联想回填，避免为旧会话后台唤醒。 */
    private fun cancelPredictionRefill() {
        predictionRefill1?.let { mainHandler.removeCallbacks(it) }
        predictionRefill2?.let { mainHandler.removeCallbacks(it) }
        predictionRefill3?.let { mainHandler.removeCallbacks(it) }
        predictionRefill1 = null
        predictionRefill2 = null
        predictionRefill3 = null
    }

    /** v0.9.138：异步联想就绪后回填候选栏（32ms/96ms/240ms 三次；同快照摘要命中时自动跳过，不闪不跳位）。 */
    private fun schedulePredictionRefill() {
        if (!NativeBridge.isLoaded || !engineReady) return
        val token = inputSessionToken
        cancelPredictionRefill()
        val r1 = Runnable {
            if (!destroyed && token == inputSessionToken && !composingNow && chineseMode) refreshCandidateBar()
        }
        val r2 = Runnable {
            if (!destroyed && token == inputSessionToken && !composingNow && chineseMode) refreshCandidateBar()
        }
        val r3 = Runnable {
            if (!destroyed && token == inputSessionToken && !composingNow && chineseMode) refreshCandidateBar()
        }
        predictionRefill1 = r1
        predictionRefill2 = r2
        predictionRefill3 = r3
        mainHandler.postDelayed(r1, 32L)
        mainHandler.postDelayed(r2, 96L)
        mainHandler.postDelayed(r3, 240L)
    }

    /** 解析 native 打包快照（从 offset 起 [composing, preedit, prediction, hint, 候选...]）并推给候选栏 */
    private fun applySnapshot(s: Array<String>, offset: Int = 0) {
        val bar = inputView ?: return
        // 英文模式不复用中文引擎快照，避免异步旧快照覆盖英文候选栏/预编辑
        if (!chineseMode) return
        // 发送键等待窗口：作废的旧快照禁止回写（避免 currentPreedit/composingNow 被冲掉）
        if (actionCommitPending) return
        if (s.size < offset + 4) {
            displayMap = null
            localWordsByDisplay = null
            composingNow = false
            currentPreedit = ""
            clearPresentation()
            bar.setState("", emptyList())
            updateActionEnabled()
            return
        }
        val composing = s[offset] == "1"
        if (!composing) clearRecentTouches()
        val preeditForDigest = s[offset + 1]
        if (chineseMode) {
            var extra = if (predictionAllowed()) 1L else 0L
            extra = 31 * extra + (if (privateInput) 1 else 0)
            extra = 31 * extra + lastCommittedToken.hashCode()
            extra = 31 * extra + correctionPreedit.hashCode()
            extra = 31 * extra + correctionWords.hashCode()
            if (typedHistoryAllowed()) extra = 31 * extra + (typedHistoryStore.lookup(preeditForDigest)?.hashCode() ?: 0)
            val digest = SnapshotDigest.of(s, offset, extra)
            if (lastAppliedSnapshotDigestValid && digest == lastAppliedSnapshotDigest) return
            lastAppliedSnapshotDigest = digest
            lastAppliedSnapshotDigestValid = true
        }
        composingNow = composing
        val preedit = s[offset + 1]
        currentPreedit = if (composing) preedit else ""
        val predicting = s[offset + 2] == "1" && predictionAllowed()
        // 第 4 槽（offset+3）：Rust 引擎线程按 preedit + 首选词算好的错音/错字提示，无则空串
        val hint = s[offset + 3]
        val localPreds = if (!composing && predictionAllowed()) localPredictions(12) else emptyList()
        if (PredictionHygienePolicy.shouldScheduleRefill(composing, predictionAllowed(), predicting)) {
            schedulePredictionRefill()
        }
        if (!composing && !predicting && localPreds.isEmpty()) {
            displayMap = null
            localWordsByDisplay = null
            currentPreedit = ""
            clearPresentation()
            bar.setState("", emptyList())
            updateActionEnabled()
            if (auxMode != 0) clearAuxState()
            scheduleIdleAssistRefresh()
            return
        }
        // v0.9.149：候选卫生过滤、候选重排、来源配额、纠错合并、已上屏记忆提升全部迁入 Rust
        // 引擎快照尾声；Kotlin 这里只解码候选词面并展示，不再做任何候选排序/合并/提升。
        val start = offset + 4
        val rawCount = (s.size - start).coerceAtLeast(0)
        // v0.9.129：快照候选用只读切片视图直接引用 JNI 数组，避免每键集合分配。
        val list: List<String> = if (rawCount == 0) emptyList() else SnapshotWords(s, start, rawCount)
        val baseMap: IntArray? = null
        // 联想态：把本地学到的下一词排到前面；纯本地词用 map=-1 + localWordsByDisplay 记录，点选时直接上屏
        if (!composing && localPreds.isNotEmpty()) {
            val merged = PredictionMergePolicy.merge(list, baseMap, localPreds)
            clearPresentation()
            displayMap = merged.map
            localWordsByDisplay = merged.localWords
            bar.setState("", merged.words, true)
            updateActionEnabled()
            scheduleIdleAssistRefresh()
            return
        }
        if (composing) {
            // 触发异步纠错探测（结果经 setCorrectionWords 同步给 Rust，由 Rust 合并进快照）；
            // 纠错/记忆提升已由 Rust 完成，Kotlin 不再合并或重排，Rust 合成的候选用显示下标直接交给 selectSnapshot。
            correctionWordsFor(preedit)
            presentComposingCandidates(preedit, list, baseMap, null, hint)
        } else {
            clearPresentation()
            displayMap = baseMap
            localWordsByDisplay = null
            bar.setState("", list, (predicting || localPreds.isNotEmpty()) && !composing)
            updateActionEnabled()
        }
        if (!composing) scheduleIdleAssistRefresh()
    }

    /** 最近上屏的文字（最多保留 64 字符），供引擎做整句联想重排的上下文 */
    private val contextHistory = StringBuilder()

    /**
     * 展示下标 → 引擎候选下标 的映射：本地联想词以 -1 标记（直接上屏本地词），
     * 其余候选按下标对应引擎快照，避免点选错位。
     */
    private var displayMap: IntArray? = null

    /** 最近字母键的触点偏移（归一化到键宽/键高），与组字字母对齐，用于触点预解码纠错 */
    private val recentTouchDx = ArrayDeque<Float>()
    private val recentTouchDy = ArrayDeque<Float>()
    /** 上次纠错探测对应的 preedit 与结果，避免重绘/重复刷新时反复 JNI 探测 */
    private var correctionPreedit: String = ""
    private var correctionWords: List<String> = emptyList()
    /** 异步预计算的 TFLite 纠错结果（仅内存、最多 64 条；null 也缓存，避免反复调度） */
    private val modelHintCache = object : LinkedHashMap<String, String?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?): Boolean = size > 64
    }
    private val modelHintInFlight = HashSet<String>()

    private fun onLetterTouch(key: String, dx: Float, dy: Float) {
        if (key.length != 1) return
        val c = key[0].lowercaseChar()
        if (c !in 'a'..'z') return
        if (!chineseMode) {
            clearRecentTouches()
            return
        }
        recentTouchDx.addLast(dx)
        recentTouchDy.addLast(dy)
        while (recentTouchDx.size > 32) {
            recentTouchDx.removeFirst()
            recentTouchDy.removeFirst()
        }
    }

    private fun clearRecentTouches() {
        recentTouchDx.clear()
        recentTouchDy.clear()
        if (correctionWords.isNotEmpty()) syncCorrectionStateToEngine("", emptyList())
        correctionPreedit = ""
        correctionWords = emptyList()
    }

    private fun popRecentTouch() {
        if (recentTouchDx.isNotEmpty()) {
            recentTouchDx.removeLast()
            recentTouchDy.removeLast()
        }
        if (correctionWords.isNotEmpty()) syncCorrectionStateToEngine("", emptyList())
        correctionPreedit = ""
        correctionWords = emptyList()
    }

    /**
     * 取模型纠错结果：有缓存直接返回；否则安排到后台线程预计算，完成后再刷新当前候选。
     * 按键路径只走内存查表，TFLite 推理不占用主线程。
     */
    private fun pinyinModelHint(preedit: String): String? {
        if (modelHintCache.containsKey(preedit)) return modelHintCache[preedit]
        if (preedit !in modelHintInFlight) {
            if (modelHintInFlight.size >= MAX_MODEL_HINT_IN_FLIGHT) {
                // 低优先级模型提示满载：跳过本次预计算，按键路径继续走引擎/规则纠错，绝不阻塞输入。
                return null
            }
            modelHintInFlight.add(preedit)
            val appCtx = applicationContext
            try {
                correctionWorker.execute {
                    val hint = try {
                        PinyinSeq2SeqCorrector.get(appCtx).correct(preedit)
                    } catch (t: Throwable) {
                        Log.w(TAG, "异步拼音纠错失败", t)
                        null
                    }
                    mainHandler.post {
                        modelHintInFlight.remove(preedit)
                        if (destroyed) return@post
                        modelHintCache[preedit] = hint
                        if (currentPreedit == preedit) {
                            val hadCorrections = correctionWords.isNotEmpty()
                            correctionPreedit = ""
                            correctionWords = emptyList()
                            if (hadCorrections) syncCorrectionStateToEngine(preedit, emptyList())
                            refreshCandidateBar()
                        }
                    }
                }
            } catch (t: Throwable) {
                modelHintInFlight.remove(preedit)
                Log.w(TAG, "提交异步拼音纠错失败", t)
            }
        }
        return null
    }

    /**
     * 上下文感知拼音纠错：仅当当前 preedit 不是合法全拼/简拼时，生成含噪纠错候选串交给引擎原会话试算，
     * 结合词频、本机上下文与触点预解码结果选出更优纠错词（map=-1 合成候选）。结果按 preedit 缓存。
     *
     * 纠错是低优先级补充：主线程先返回空列表用引擎首选上屏，探测在引擎线程异步执行；
     * 结果回到主线程时校验代次与 preedit 仍一致才回填缓存并刷新候选栏，避免旧纠错串覆盖新组字。
     */
    private fun correctionWordsFor(preedit: String): List<String> {
        if (privateInput || preedit.isEmpty()) return emptyList()
        if (preedit == correctionPreedit) return correctionWords
        val hadCorrections = correctionWords.isNotEmpty()
        correctionPreedit = preedit
        correctionWords = emptyList()
        if (hadCorrections) syncCorrectionStateToEngine(preedit, emptyList())
        scheduleCorrectionProbe(preedit)
        return emptyList()
    }

    /** v0.9.149：纠错合并已迁入 Rust；把宿主探测到的纠错结果同步给 native（引擎线程 FIFO 执行） */
    private fun syncCorrectionStateToEngine(preedit: String, words: List<String>) {
        if (!NativeBridge.isLoaded || !engineReady) return
        val arr = words.toTypedArray()
        enginePost {
            try { NativeBridge.setCorrectionWords(preedit, arr) } catch (t: Throwable) {
                Log.w(TAG, "同步纠错状态失败", t)
            }
        }
    }

    private fun scheduleCorrectionProbe(preedit: String) {
        if (!NativeBridge.isLoaded || !engineReady || !cachedAutocorrect) return
        // 内置注意力 Seq2Seq 拼音纠错：只读预计算缓存，未命中时后台计算并在完成后刷新候选
        val modelHint = pinyinModelHint(preedit).orEmpty()
        val gen = engineInputGeneration
        val predict = predictionAllowed()
        val committedToken = lastCommittedToken
        enginePost {
            if (destroyed || gen != engineInputGeneration) return@enginePost
            val arr = try {
                // v0.9.151：变体生成（含一处编辑/代价排序）与探测都已迁入 Rust，Kotlin 不再主线程生成变体。
                NativeBridge.probeAutoCorrection(modelHint)
            } catch (t: Throwable) {
                Log.w(TAG, "异步纠错探测失败", t)
                null
            }
            mainHandler.post {
                if (destroyed || gen != engineInputGeneration || currentPreedit != preedit) return@post
                val out = ArrayList<String>(4)
                if (arr != null && arr.size > 1) {
                    for (i in 1 until arr.size) {
                        val w = arr[i]
                        if (w.isNotEmpty() && w !in out) out.add(w)
                        if (out.size >= 4) break
                    }
                }
                // 上下文感知：上一词的本机联想预测命中纠错候选时，把它提到纠错候选最前
                if (out.size > 1 && predict && committedToken.isNotEmpty()) {
                    val predicted = localPredictor.predict(committedToken, 12)
                    if (predicted.isNotEmpty()) {
                        var hit = -1
                        for (i in out.indices) if (out[i] in predicted) { hit = i; break }
                        if (hit > 0) {
                            val w = out.removeAt(hit)
                            out.add(0, w)
                        }
                    }
                }
                correctionPreedit = preedit
                correctionWords = out
                syncCorrectionStateToEngine(preedit, out)
                refreshCandidateBar()
            }
        }
    }
    /** 本地联想专属候选（不在引擎列表里）：display 下标 → 词；引擎候选位置为 null */
    private var localWordsByDisplay: Array<String?>? = null

    private fun engineIndex(display: Int): Int {
        val map = displayMap ?: return display
        return if (display in map.indices) map[display] else -1
    }

    private fun localWordAt(display: Int): String? {
        val arr = localWordsByDisplay ?: return null
        return if (display in arr.indices) arr[display] else null
    }

    private val localPredictorLazy = lazy { LocalPredictor(this) }
    private val localPredictor by localPredictorLazy
    private val localPredictorInitialized: Boolean get() = localPredictorLazy.isInitialized()
    /** 首次使用时懒初始化（主线程只做 ≤300 条内存映射读取），避免后台预热竞态导致首次上屏记忆被丢弃 */
    private val typedHistoryLazy = lazy { TypedHistoryStore(this) }
    private val typedHistoryStore: TypedHistoryStore get() = typedHistoryLazy.value
    private val typedHistoryInitialized: Boolean get() = typedHistoryLazy.isInitialized()

    /** 当前组字的拼音（applySnapshot 同步），选候选上屏时用来记住「拼音→已打过的字」 */
    private var currentPreedit = ""

    /** 最近上屏的汉语词（用于本地联想查找）；遇到标点/空格/英文或切换输入框时清空 */
    private var lastCommittedToken = "" 

    /** 上一次空格键的按下时刻（英文/中文双击空格补句号） */
    private var lastSpaceAt = 0L

    /**
     * v0.9.230：中文标点后按空格转换的快照（学习水杉 0.11.0）。
     * 只记录刚通过标点键上屏的单个中文标点及其 ASCII 目标与输入会话 token；
     * 任何其他按键、上屏、切换输入框或真实光标移动都会清掉，空格时还要校验编辑器光标前真实字符。
     */
    private var spaceConvertMark: Char = '\u0000'
    private var spaceConvertAscii: Char = '\u0000'
    private var spaceConvertSession: Long = -1L

    /** v0.9.231：智能标点输出半角 `, . :` 后的 2 秒重复标点转中文快照。 */
    private var repeatPunctuation: RepeatPunctuationPolicy.Snapshot? = null

    /** v0.9.231：成对标点补在光标右侧的后半个栈（按输入会话隔离，最多 16 层）。 */
    private val pairedPunctuationStack = PairedPunctuationPolicy.Stack()

    private fun clearSpaceConvert() {
        spaceConvertMark = '\u0000'
        spaceConvertAscii = '\u0000'
        spaceConvertSession = -1L
    }

    private fun clearRepeatPunctuation() {
        repeatPunctuation = null
    }

    private fun clearPairedPunctuation() {
        pairedPunctuationStack.clear()
    }

    /** 标点真正上屏后再 arm，确保只有「刚上屏的单个中文标点」能触发空格转换。 */
    private fun armSpaceConvertIfPunctuation(text: String, session: Long) {
        clearSpaceConvert()
        if (!chineseMode || session != inputSessionToken) return
        if (!Prefs.spaceConvertEnabled(this)) return
        if (text.length != 1) return
        val mark = text[0]
        val ascii = SpaceConvertPolicy.asciiFor(mark) ?: return
        spaceConvertMark = mark
        spaceConvertAscii = ascii
        spaceConvertSession = session
    }

    /**
     * 空格键触发中文标点转换：删除刚上屏的中文标点并写回 ASCII 标点（句读后带一个空格）。
     * 若即将编辑的输入框读不到真实前字符，或光标前已不是那个标点，则放弃转换，按普通空格处理。
     */
    private fun convertArmedPunctuationOnSpace(): String? {
        val mark = spaceConvertMark
        val ascii = spaceConvertAscii
        val session = spaceConvertSession
        clearSpaceConvert()
        if (mark == '\u0000' || ascii == '\u0000') return null
        if (composingNow || !Prefs.spaceConvertEnabled(this)) return null
        val ic = currentInputConnection ?: return null
        val before = try {
            ic.getTextBeforeCursor(1, 0)?.toString()
        } catch (_: Throwable) {
            null
        }
        val replacement = SpaceConvertPolicy.replacement(
            mark = mark,
            ascii = ascii,
            armedSession = session,
            currentSession = inputSessionToken,
            enabled = true,
            chineseMode = chineseMode,
            composing = composingNow,
            beforeCursor = before,
        ) ?: return null
        if (!ic.deleteSurroundingText(1, 0)) return null
        // 删除标点后光标前移 1 格，同步修正上次记录的选区位置，避免 commitText 的预期回声错位
        if (lastSelStart > 0) lastSelStart--
        if (!privateInput && contextHistory.isNotEmpty() &&
            contextHistory[contextHistory.length - 1] == mark) {
            contextHistory.setLength(contextHistory.length - 1)
        }
        lastSpaceAt = 0L
        commitText(replacement)
        return replacement
    }

    /** 候选重排已迁入 Rust；引擎就绪时把当前上下文预测候选同步给 native */
    private fun syncContextPredictionsToEngine() {
        if (!NativeBridge.isLoaded || !engineReady) return
        val preds = if (predictionAllowed() && lastCommittedToken.isNotEmpty()) {
            localPredictor.predict(lastCommittedToken, 12)
        } else {
            emptyList()
        }
        val arr = preds.toTypedArray()
        enginePost {
            try { NativeBridge.setContextPredictions(arr) } catch (t: Throwable) {
                Log.w(TAG, "同步上下文预测失败", t)
            }
        }
    }

    /** v0.9.149：已上屏记忆提升已迁入 Rust；把 memory 表全量同步给 native */
    private fun syncTypedHistoryToEngine() {
        if (!NativeBridge.isLoaded || !engineReady) return
        val entries = try { typedHistoryStore.entries() } catch (t: Throwable) {
            Log.w(TAG, "读取已上屏记忆失败", t)
            emptyArray()
        }
        enginePost {
            try { NativeBridge.setTypedHistory(entries) } catch (t: Throwable) {
                Log.w(TAG, "同步已上屏记忆表失败", t)
            }
        }
    }

    /** 把文本提交到当前输入框，并同步上屏历史给引擎 */
    private fun commitText(text: String) {
        lastSpaceAt = 0L
        clearSpaceConvert()
        clearRepeatPunctuation()
        HidePolicy.onUserInteraction()
        val ic = currentInputConnection ?: return
        // 录制本次提交的预期光标：编辑器里的光标只受 commitText 影响（拼音显示在候选栏，不写入编辑器）
        if (lastSelStart >= 0) {
            selectionEchoTracker.expectCursorAfterCommit(lastSelStart, preeditLength = 0, committedLength = text.length)
        }
        ic.commitText(text, 1)
        if (actionNeedsText) scheduleActionState()
        if (text.isNotEmpty() && !privateInput) {
            // 本地下一词学习：仅记录连续汉语词对；标点/空格/英文等会断开上下文
            val curTok = LocalPredictor.normToken(text)
            if (curTok.isNotEmpty()) {
                val prevTok = lastCommittedToken
                if (prevTok.isNotEmpty() && cachedLearning) localPredictor.learn(prevTok, curTok)
                lastCommittedToken = curTok
            } else {
                lastCommittedToken = ""
            }
            appendContextHistoryText(text)
            syncRescoringContextToEngine()
        }
        logv { "上屏 chars=${text.length}" }
        // 空闲态重新判断邮箱后缀/算式结果；组字中由选词后的快照刷新接管
        if (!composingNow) scheduleIdleAssistRefresh()
    }

    /** 追加光标前上下文并裁剪到 64 个 UTF-16 单元（不切开代理对）。 */
    private fun appendContextHistoryText(text: String) {
        if (privateInput || text.isEmpty()) return
        contextHistory.append(text)
        if (contextHistory.length > 64) {
            var cut = contextHistory.length - 64
            // 不把代理对（emoji 等）从中间切开，保证重排上下文是合法 UTF-16
            if (cut > 0 && Character.isLowSurrogate(contextHistory[cut])) cut++
            contextHistory.delete(0, cut)
        }
    }

    /** 把当前光标前上下文与下一词预测同步给 Rust 重排器。 */
    private fun syncRescoringContextToEngine() {
        if (privateInput || !NativeBridge.isLoaded || !engineReady) return
        val ctx = contextHistory.toString()
        enginePost { NativeBridge.setRescoringContext(ctx) }
        syncContextPredictionsToEngine()
    }

    /** 无组字时退格：优先删除光标前 1 个字符，个别编辑器不支持时退回发送 DEL 按键 */
    private fun deleteBackward() {
        lastSpaceAt = 0L
        clearPairedPunctuation()
        val ic = currentInputConnection ?: return
        // sendDownUpKeyEvents 是 InputMethodService 自身的方法（不是 InputConnection 的）
        if (!ic.deleteSurroundingText(1, 0)) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        }
        // 通知 Rust 学习状态机：刚上屏的文字被退格删除，删光后重打同一拼音换词可撤销上次学习。
        if (NativeBridge.isLoaded && engineReady && !privateInput) {
            enginePost {
                try { NativeBridge.noteBackspace() } catch (t: Throwable) {
                    Log.w(TAG, "通知退格撤销失败", t)
                }
            }
        }
        if (actionNeedsText) scheduleActionState()
        if (!privateInput && contextHistory.isNotEmpty()) {
            // 按码点删除：光标前是 emoji 等代理对时整体删掉两个 char
            var n = 1
            val last = contextHistory.length - 1
            if (last > 0 && Character.isLowSurrogate(contextHistory[last]) &&
                Character.isHighSurrogate(contextHistory[last - 1])) {
                n = 2
            }
            contextHistory.setLength(contextHistory.length - n)
            // 退格后重算末尾汉语词，避免本地联想还停留在已删除的词上
            var end = contextHistory.length
            var begin = end
            while (begin > 0 && end - begin < 6) {
                val ch = contextHistory[begin - 1]
                if (ch.code !in 0x4E00..0x9FFF) break
                begin--
            }
            lastCommittedToken = if (begin < end) {
                LocalPredictor.normToken(contextHistory.substring(begin, end))
            } else ""
            if (NativeBridge.isLoaded && engineReady) {
                val ctx = contextHistory.toString()
                enginePost { NativeBridge.setRescoringContext(ctx) }
                syncContextPredictionsToEngine()
            }
        }
        if (!composingNow) scheduleIdleAssistRefresh()
    }

    // ---------- 本地助手与本地工具 / 文本编辑面板（v0.9.232） ----------

    private fun clearAuxState() {
        auxMode = 0
        auxEmailMatch = null
        auxArith = null
    }

    private fun scheduleIdleAssistRefresh() {
        mainHandler.removeCallbacks(auxRefreshRunnable)
        mainHandler.post(auxRefreshRunnable)
    }

    /**
     * 空闲态本地助手：只读光标前 ≤64 字符，纯 Kotlin 策略计算邮箱后缀 / 算式结果；
     * 命中时把候选栏临时切到辅助候选，点选由 [onSelect] 拦截；不写盘、不联网，密码框不触发。
     * 未命中且当前不是辅助态时绝不触碰候选栏，保留原本的联想候选。
     */
    private fun refreshIdleAssist() {
        val bar = inputView ?: return
        if (destroyed || actionCommitPending || composingNow || clipboardOpen || toolsOpen) {
            if (auxMode != 0) { clearAuxState(); restoreIdleCandidateBar() }
            return
        }
        if (privateInput) {
            if (auxMode != 0) { clearAuxState(); restoreIdleCandidateBar() }
            return
        }
        val before = readTextBeforeCursor(EmailSuffixPolicy.MAX_CONTEXT)
        if (Prefs.emailSuffixEnabled(this)) {
            val match = EmailSuffixPolicy.match(before)
            if (match != null) {
                auxMode = AUX_EMAIL
                auxEmailMatch = match
                auxArith = null
                displayMap = null
                localWordsByDisplay = null
                currentPreedit = ""
                clearPresentation()
                bar.setState("", match.suffixes, false)
                updateActionEnabled()
                return
            }
        }
        if (Prefs.arithmeticResultEnabled(this)) {
            val result = ArithmeticResultPolicy.evaluate(before)
            if (result != null) {
                auxMode = AUX_ARITH
                auxArith = result
                auxEmailMatch = null
                displayMap = null
                localWordsByDisplay = null
                currentPreedit = ""
                clearPresentation()
                bar.setState("", listOf(result.label()), false)
                updateActionEnabled()
                return
            }
        }
        if (auxMode != 0) {
            clearAuxState()
            restoreIdleCandidateBar()
        }
    }

    private fun restoreIdleCandidateBar() {
        if (chineseMode) {
            refreshCandidateBar()
        } else {
            inputView?.setState("", emptyList(), false)
            updateActionEnabled()
        }
    }

    private fun selectAuxEmail(index: Int) {
        val match = auxEmailMatch ?: return
        val suffix = match.suffixes.getOrNull(index) ?: return
        val rep = EmailSuffixPolicy.replacement(match, suffix) ?: return
        val ic = currentInputConnection ?: return
        clearAuxState()
        try {
            if (rep.deleteCount > 0) ic.deleteSurroundingText(rep.deleteCount, 0)
        } catch (_: Throwable) {}
        trimContextHistory(rep.deleteCount)
        commitText(rep.insert)
        scheduleIdleAssistRefresh()
        logv { "邮箱后缀上屏 suffix=$suffix delete=${rep.deleteCount}" }
    }

    private fun selectAuxArithmetic(index: Int) {
        val result = auxArith ?: return
        if (index != 0) return
        clearAuxState()
        commitText(result.commitText())
        scheduleIdleAssistRefresh()
        logv { "算式结果上屏 len=${result.value.length}" }
    }

    private fun trimContextHistory(count: Int) {
        if (privateInput || count <= 0 || contextHistory.isEmpty()) return
        var n = count.coerceAtMost(contextHistory.length)
        // 避免把代理对切成孤立高位
        if (n < contextHistory.length && n > 0 && Character.isHighSurrogate(contextHistory[n - 1])) n++
        contextHistory.setLength(contextHistory.length - n)
    }

    /** 退格上滑快删：不读文本内容，只按 4096 字符一批删除光标前文本，最多 256 轮。 */
    private fun quickDeleteBeforeCursor() {
        if (!Prefs.quickDeleteEnabled(this)) return
        val ic = currentInputConnection ?: return
        HidePolicy.onUserInteraction()
        if (composingNow) {
            invalidateEngineSnapshots()
            enginePost { try { NativeBridge.reset() } catch (_: Throwable) {} }
            composingNow = false
            currentPreedit = ""
        }
        clearAuxState()
        lastSpaceAt = 0L
        clearSpaceConvert()
        clearRepeatPunctuation()
        clearPairedPunctuation()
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
            lastSelStart = -1
            if (actionNeedsText) scheduleActionState()
            if (NativeBridge.isLoaded && engineReady && !privateInput) {
                enginePost {
                    try { NativeBridge.noteBackspace() } catch (_: Throwable) {}
                }
            }
            scheduleRescoringContext("")
            logv { "上滑快删完成" }
        }
        restoreIdleCandidateBar()
    }

    private fun scheduleRescoringContext(ctx: String) {
        if (!NativeBridge.isLoaded || !engineReady) return
        enginePost {
            try { NativeBridge.setRescoringContext(ctx) } catch (_: Throwable) {}
        }
    }

    /** 文本编辑面板动作：只通过 InputConnection 执行，不读取/不保存编辑器文本。 */
    private fun performTextEditAction(action: String) {
        val ic = currentInputConnection ?: return
        HidePolicy.onUserInteraction()
        // 敏感框禁止把内容复制/剪切到系统剪贴板
        if (privateInput && (action == "copy" || action == "cut" || action == "select_all")) {
            Toast.makeText(this, "当前输入框限制复制/剪切", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            when (action) {
                "left" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT)
                "right" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT)
                "up" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_UP)
                "down" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_DOWN)
                "select_left" -> sendSelectKey(KeyEvent.KEYCODE_DPAD_LEFT)
                "select_right" -> sendSelectKey(KeyEvent.KEYCODE_DPAD_RIGHT)
                "select_up" -> sendSelectKey(KeyEvent.KEYCODE_DPAD_UP)
                "select_down" -> sendSelectKey(KeyEvent.KEYCODE_DPAD_DOWN)
                "home" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_MOVE_HOME)
                "end" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_MOVE_END)
                "backspace" -> {
                    if (composingNow) {
                        onKey(KeyboardUi.KEY_BACKSPACE)
                    } else {
                        deleteBackward()
                    }
                }
                "delete" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_FORWARD_DEL)
                "select_all" -> ic.performContextMenuAction(android.R.id.selectAll)
                "copy" -> ic.performContextMenuAction(android.R.id.copy)
                "cut" -> {
                    ic.performContextMenuAction(android.R.id.cut)
                    collapseSelection(ic)
                }
                "paste" -> {
                    ic.performContextMenuAction(android.R.id.paste)
                    collapseSelection(ic)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "文本编辑动作失败 action=$action", t)
        }
        updateActionEnabled()
    }

    private fun sendSelectKey(keyCode: Int) {
        val ic = currentInputConnection ?: return
        val now = android.os.SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, KeyEvent.META_SHIFT_ON)
        val up = KeyEvent(now, now + 1, KeyEvent.ACTION_UP, keyCode, 0, KeyEvent.META_SHIFT_ON)
        ic.sendKeyEvent(down)
        ic.sendKeyEvent(up)
    }

    private fun collapseSelection(ic: android.view.inputmethod.InputConnection) {
        try {
            val now = android.os.SystemClock.uptimeMillis()
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, 0))
            ic.sendKeyEvent(KeyEvent(now, now + 1, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT, 0))
        } catch (_: Throwable) {}
    }

    private fun toggleTools() {
        if (toolsOpen) closeTools() else openTools()
    }

    private fun ensureToolsPanel(): ToolsPanel? {
        toolsPanel?.let { return it }
        val input = inputView ?: return null
        val panel = ToolsPanel(this).apply {
            visibility = View.GONE
            onClose = { closeTools() }
            onCommitText = { text ->
                if (currentInputConnection != null) {
                    if (composingNow) {
                        invalidateEngineSnapshots()
                        enginePost { try { NativeBridge.reset() } catch (_: Throwable) {} }
                        composingNow = false
                        currentPreedit = ""
                        clearAuxState()
                    }
                    commitText(text)
                    scheduleIdleAssistRefresh()
                }
            }
            onEditAction = { action -> performTextEditAction(action) }
        }
        toolsPanel = panel
        input.attachOverlay(panel)
        return panel
    }

    private fun openTools() {
        HidePolicy.onUserInteraction()
        val input = inputView ?: return
        if (clipboardOpen) closeClipboard()
        val panel = try { ensureToolsPanel() } catch (t: Throwable) {
            Log.e(TAG, "工具面板创建失败", t)
            null
        } ?: return
        try {
            panel.setDarkMode(darkTheme)
            input.attachOverlay(panel)
            panel.onPanelShown()
            panel.visibility = View.VISIBLE
            panel.bringToFront()
            input.setKeyboardHiddenForClipboard(true)
            panel.requestLayout()
            panel.invalidate()
            input.requestLayout()
            mainHandler.post {
                panel.requestLayout()
                panel.invalidate()
                input.requestLayout()
                input.invalidate()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "工具面板显示失败", t)
            return
        }
        toolsOpen = true
        clearAuxState()
        mainHandler.post { syncGlassBlur() }
    }

    private fun closeTools() {
        val panel = toolsPanel ?: return
        if (!toolsOpen) return
        toolsOpen = false
        panel.visibility = View.GONE
        inputView?.setKeyboardHiddenForClipboard(false)
        scheduleIdleAssistRefresh()
        mainHandler.post { syncGlassBlur() }
    }

    // ---------- 剪贴板 ----------

    /** 读取系统剪贴板并记入历史（输入法有焦点时可读，不需要权限） */
    private fun captureClipboard() {
        // 后台也持续采集剪贴板（不依赖键盘可见性）；仅在历史加载完成前跳过，避免空列表覆盖旧数据
        if (!clipLoaded) return
        // 隐私红线：密码/验证码等敏感输入框里，用户很可能刚复制过凭据，这一段不采集也不落盘
        if (privateInput) return
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip = cm.primaryClip ?: return
            if (clip.itemCount <= 0) return
            val text = clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()
            if (text.isEmpty() || !ClipboardStore.isStorable(text)) return
            // 已在首条：每次弹键盘都重复写入同一条只会徒增 SharedPreferences 写盘与 generation 变更
            if (clipHistory.firstOrNull()?.text == text) return
            if (ClipboardStore.add(clipHistory, text, System.currentTimeMillis())) {
                ClipboardStore.save(this, clipHistory)
                clipGen = ClipboardStore.generation
                if (clipboardOpen) refreshClipboardPanel()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "读取剪贴板失败", t)
        }
    }

    /** 设置页清空剪贴板历史后，重新弹出键盘时把内存副本与本地存储对齐 */
    private fun syncClipboardFromStore() {
        if (clipGen == ClipboardStore.generation) return
        clipHistory.clear()
        clipHistory.addAll(ClipboardStore.load(this))
        clipGen = ClipboardStore.generation
        if (clipboardOpen) refreshClipboardPanel()
    }

    private fun refreshClipboardPanel() {
        clipboardPanel?.refresh(clipHistory)
    }

    /** 候选栏右上角剪贴板图标：开/关剪贴板面板（盖在键盘区域上，高度和键盘一致） */
    private fun toggleClipboard() {
        if (clipboardOpen) closeClipboard() else openClipboard()
    }

    /** 剪贴板面板首次打开时才创建（非核心模块懒加载，减轻键盘首帧的视图构建） */
    private fun ensureClipboardPanel(): ClipboardPanel? {
        clipboardPanel?.let { return it }
        val input = inputView ?: return null
        val panel = ClipboardPanel(this).apply {
            visibility = View.GONE
            onPick = { text -> pickClipboard(text) }
            onClose = { closeClipboard() }
            onClear = {
                ClipboardStore.clear(clipHistory)
                ClipboardStore.save(this@ImeService, clipHistory)
                clipGen = ClipboardStore.generation
                refreshClipboardPanel()
            }
            onDelete = { idx ->
                if (idx in clipHistory.indices) {
                    ClipboardStore.removeAt(clipHistory, idx)
                    ClipboardStore.save(this@ImeService, clipHistory)
                    clipGen = ClipboardStore.generation
                    refreshClipboardPanel()
                }
            }
            onPin = { idx ->
                if (idx in clipHistory.indices) {
                    ClipboardStore.togglePin(clipHistory, idx)
                    ClipboardStore.save(this@ImeService, clipHistory)
                    clipGen = ClipboardStore.generation
                    refreshClipboardPanel()
                }
            }
        }
        clipboardPanel = panel
        input.attachOverlay(panel)
        return panel
    }

    private fun openClipboard() {
        HidePolicy.onUserInteraction()
        if (toolsOpen) closeTools()
        clearAuxState()
        val input = inputView ?: run {
            Log.e(TAG, "openClipboard 失败：inputView 为空")
            return
        }
        val panel = try {
            ensureClipboardPanel()
        } catch (t: Throwable) {
            Log.e(TAG, "剪贴板面板创建失败", t)
            try { Toast.makeText(this, "剪贴板打开失败：" + (t.message ?: t.javaClass.simpleName), Toast.LENGTH_SHORT).show() } catch (_: Throwable) { }
            null
        } ?: return
        try { captureClipboard() } catch (t: Throwable) { Log.w(TAG, "剪贴板采集失败", t) }
        try { panel.setDarkMode(darkTheme) } catch (t: Throwable) { Log.w(TAG, "剪贴板配色失败", t) }
        refreshClipboardPanel()
        try {
            // 每次打开都确保 panel 挂在当前 inputView 的 overlay 上，再 VISIBLE/bringToFront/打开覆盖层
            input.attachOverlay(panel)
            panel.visibility = View.VISIBLE
            panel.bringToFront()
            input.setKeyboardHiddenForClipboard(true)
            panel.requestLayout()
            panel.invalidate()
            input.requestLayout()
            mainHandler.post {
                panel.requestLayout()
                panel.invalidate()
                input.requestLayout()
                input.invalidate()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "剪贴板面板显示失败", t)
            try { Toast.makeText(this, "剪贴板显示失败：" + (t.message ?: t.javaClass.simpleName), Toast.LENGTH_SHORT).show() } catch (_: Throwable) { }
            return
        }
        clipboardOpen = true
        mainHandler.post { syncGlassBlur() }
        logv { "剪贴板面板打开，共 ${clipHistory.size} 条" }
    }

    private fun closeClipboard() {
        val panel = clipboardPanel ?: return
        if (!clipboardOpen) return
        clipboardOpen = false
        panel.visibility = View.GONE
        inputView?.setKeyboardHiddenForClipboard(false)
        scheduleIdleAssistRefresh()
        mainHandler.post { syncGlassBlur() }
    }

    /** 点一条剪贴板内容：收回面板并把文字上屏到当前输入框 */
    private fun pickClipboard(text: String) {
        closeClipboard()
        if (currentInputConnection == null) return
        if (NativeBridge.isLoaded && composingNow) {
            invalidateEngineSnapshots()
            enginePost { try { NativeBridge.reset() } catch (_: Throwable) {} }
            composingNow = false
            refreshCandidateBar()
        }
        commitText(text)
        logv { "剪贴板上屏 chars=${text.length}" }
    }

    private fun registerClipboardListener() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            clipboardManager = cm
            val l = ClipboardManager.OnPrimaryClipChangedListener {
                mainHandler.post { captureClipboard() }
            }
            clipListener = l
            cm.addPrimaryClipChangedListener(l)
        } catch (t: Throwable) {
            Log.w(TAG, "监听剪贴板失败", t)
        }
    }

    private fun unregisterClipboardListener() {
        val cm = clipboardManager
        val l = clipListener
        clipListener = null
        if (cm != null && l != null) {
            try {
                cm.removePrimaryClipChangedListener(l)
            } catch (_: Throwable) {
            }
        }
    }

    /** 仅隐藏按钮可进入：时间窗抑制 + 隐藏窗口 + InputConnection.closeConnection() 断开编辑器取消焦点。 */
    private fun hideKeyboard() {
        cancelHealthCheck()
        HidePolicy.onUserHide()
        guarded("hideKeyboard") {
            if (clipboardOpen) closeClipboard()
            if (toolsOpen) closeTools()
            val ic = currentInputConnection
            try { ic?.finishComposingText() } catch (_: Throwable) { }
            requestHideSelf(0)
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(window?.window?.decorView?.windowToken, 0)
            } catch (t: Throwable) { Log.w(TAG, "hideSoftInput 失败", t) }
            try { ic?.closeConnection() } catch (t: Throwable) { Log.w(TAG, "closeConnection 失败", t) }
        }
    }

    /** 打开极简关于页：输入法是 Service，必须带 NEW_TASK 才能启动 Activity */
    private fun openSettings() {
        cancelHealthCheck()
        HidePolicy.onUserInteraction()
        try {
            CrashJournal.markStage(applicationContext, "ImeService.openSettings")
            Log.d(TAG, "openSettings: startActivity SettingsActivity")
            startActivity(
                Intent(this, SettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Throwable) {
            Log.w(TAG, "打开关于页失败", e)
            CrashJournal.record(applicationContext, e, "openSettings")
            try { Toast.makeText(this, "打开设置失败：" + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_SHORT).show() } catch (_: Throwable) { }
        }
    }

    /** 键盘收起停止展示代际与未执行的长句回填；系统内存吃紧/退后台时释放 native 纯查询缓存。 */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (TrimMemoryPolicy.isHidden(level)) {
            clearPresentation()
        }
        if (TrimMemoryPolicy.shouldTrimNativeCaches(level) && engineReady && !destroyed && !engineWorker.isShutdown) {
            try {
                engineWorker.execute {
                    if (!destroyed && NativeBridge.isLoaded) {
                        try {
                            NativeBridge.trimMemory()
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

    enum class LearningResetDispatch { ACCEPTED, SERVICE_NOT_READY, NO_SERVICE }

    /**
     * 在拥有 native Session 的引擎线程执行重置：Rust 会先释放当前会话/共享租约，再取独占维护租约清空学习库并重建会话。
     * 设置页绝不能在自己的主线程直接调用 NativeBridge.init/resetLearning，否则会创建第二个 Engine 并因租约互斥失败。
     */
    private fun queueLearningReset(onResult: (Boolean) -> Unit): Boolean {
        if (destroyed || !engineReady || !NativeBridge.isLoaded || engineWorker.isShutdown) return false
        return try {
            engineWorker.execute {
                val ok = try {
                    NativeBridge.resetLearning()
                } catch (t: Throwable) {
                    Log.w(TAG, "重置学习数据失败", t)
                    false
                }
                mainHandler.post {
                    if (ok && !destroyed) {
                        composingNow = false
                        currentPreedit = ""
                        correctionPreedit = ""
                        correctionWords = emptyList()
                        clearPresentation()
                        refreshCandidateBar()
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
    private fun applyExternalLearningReset() {
        if (destroyed) return
        try { if (localPredictorInitialized) localPredictor.reload() } catch (t: Throwable) { Log.w(TAG, "重载本地预测失败", t) }
        try { if (typedHistoryInitialized) typedHistoryStore.reload() } catch (t: Throwable) { Log.w(TAG, "重载已上屏记忆失败", t) }
        lastCommittedToken = ""
        contextHistory.setLength(0)
        syncTypedHistoryToEngine()
        syncContextPredictionsToEngine()
        refreshCandidateBar()
    }

    override fun onDestroy() {
        destroyed = true
        if (activeInstance === this) activeInstance = null
        if (localPredictorInitialized) localPredictor.flush()
        if (typedHistoryInitialized) typedHistoryStore.flush()
        unregisterClipboardListener()
        if (glassReceiverRegistered) {
            try { unregisterReceiver(glassPrefsReceiver) } catch (_: Throwable) { }
            glassReceiverRegistered = false
        }
        glassBlurWindow?.dispose()
        glassBlurWindow = null
        insetsAnimationCleanup?.invoke()
        insetsAnimationCleanup = null
        detachFrameMetrics()
        decorLayoutListener?.let { decorBoundView?.removeOnLayoutChangeListener(it) }
        decorLayoutListener = null
        decorBoundView = null
        clipboardPanel = null
        clipboardOpen = false
        containerRef = null
        hairRef = null
        inputView = null
        clearPresentation()
        mainHandler.removeCallbacksAndMessages(null)
        correctionWorker.shutdownNow()
        modelHintInFlight.clear()
        modelHintCache.clear()
        initWorker.shutdownNow()
        try {
            // 给后台 prepare/预热一个短等待窗口，尽量避免 native shutdown 与后台任务竞态
            correctionWorker.awaitTermination(100, TimeUnit.MILLISECONDS)
            initWorker.awaitTermination(300, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        if (NativeBridge.isLoaded) {
            // 丢弃会话（写下学习）并停掉引擎后台写线程；必须在专用引擎线程上执行，用有界 latch 而非主线程 FutureTask.get
            val done = java.util.concurrent.CountDownLatch(1)
            try {
                if (!engineWorker.isShutdown) {
                    engineWorker.execute {
                        try { NativeBridge.shutdown() } catch (t: Throwable) { Log.w(TAG, "关闭引擎失败", t) }
                        finally { done.countDown() }
                    }
                    engineWorker.shutdown()
                    done.await(400, TimeUnit.MILLISECONDS)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "关闭引擎失败", t)
            }
        }
        engineWorker.shutdownNow()
        super.onDestroy()
        logv { "onDestroy" }
    }

    companion object {
        private const val TAG = "milanime"
        const val ACTION_GLASS_PREFS_CHANGED = "com.milanime.ACTION_GLASS_PREFS_CHANGED"
        private const val AUX_NONE = 0
        private const val AUX_EMAIL = 1
        private const val AUX_ARITH = 2

        /** 同进程内当前存活的输入法服务实例；设置页重置学习数据只允许路由到它的引擎线程。 */
        @Volatile
        private var activeInstance: ImeService? = null

        /**
         * 设置页请求重置学习数据。返回 ACCEPTED 表示已投递到服务引擎线程（结果经回调返回）；
         * NO_SERVICE 表示服务未存活，可由调用方在独立后台线程 init→reset→shutdown。
         */
        fun requestLearningReset(onResult: (Boolean) -> Unit): LearningResetDispatch {
            val svc = activeInstance ?: return LearningResetDispatch.NO_SERVICE
            return if (svc.queueLearningReset(onResult)) LearningResetDispatch.ACCEPTED
            else LearningResetDispatch.SERVICE_NOT_READY
        }

        /** 设置页清掉隐藏词并递增版本后调用，让服务内存缓存与 native 侧同步失效。 */
        fun notifyLearningReset() {
            activeInstance?.applyExternalLearningReset()
        }

        /** 不透明面板底色 */
        private val COLOR_PANEL_SOLID = 0xFF060606.toInt()

        /** 透明玻璃（模糊生效时）：面板只压一层很淡的暗 */
        private val COLOR_PANEL_CLEAR = 0x33000000
        private val COLOR_HAIR_GLASS = 0x33FFFFFF

        /** 键盘抬高：在导航栏避让之外，再给底部留出的空隙（dp），等同系统的「键盘抬高」 */
        private const val LIFT_DP = 20f

        /** 引擎会话启动兜底等待（ms）：首帧回调异常时也会在建视图后启动 */
        private const val ENGINE_START_FALLBACK_MS = 500L

        /** 低优先级纠错模型在途任务上限：与有界队列一致，满载跳过而不阻塞输入 */
        private const val MAX_MODEL_HINT_IN_FLIGHT = EngineExecutor.MODEL_QUEUE_CAPACITY

        /** 26 个小写字母键的编码字符串缓存：按键热路径不再为每个字母新建 String */
        private val LETTER_KEYS = Array(26) { ('a' + it).toString() }
        private const val VERBOSE = false

        /** 玻璃面板的上圆角（dp），做出悬浮玻璃板的观感 */
        private const val PANEL_CORNER_DP = 26f
        private const val COLOR_PANEL_GLASS = 0xFFF5F5F5.toInt()

    }
}