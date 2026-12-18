package com.example.miniime

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * 最小输入法服务（阶段 8：液态玻璃键盘 + 两行候选栏 + 全拼模糊音 + 中英切换 + 动作键）。
 *
 * 视图结构：ComposeInputView = Compose 候选栏（上拼音/下候选，空时显示工具栏）+ Compose 键盘表面，展开候选为覆盖层。
 *
 * 初始化流程（阶段 5）：
 * 1. onCreate 时若词典未安装 → 后台线程把 assets/dict 解压到 filesDir/dict
 * 2. 解压完成后回到主线程调用 NativeBridge.init(filesDir/dict)
 *    （适配层用 thread_local 保存引擎，所有 native 调用都必须在主线程）
 * 3. 已安装时二次启动跳过解压，直接在主线程 init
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

    /** 单线程后台执行器：只做词典解压，不碰 native */
    private val initWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "MiniIME-init") }
    /** 单线程后台执行器：按键之外的拼音纠错模型预计算（不碰 native、不记录输入内容） */
    private val correctionWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "MiniIME-correct") }
    /**
     * msime-engine 的 Session 是线程亲和的（thread_local + !Send），因此所有 NativeBridge 引擎调用
     * 统一串行到这个独立线程执行：主线程不再直接跑词典查询/解码。主线程只负责触摸分发与帧提交。
     */
    private val engineWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "MiniIME-engine") }
    /** 预计先解码的按键序号：异步快照只应用最新一代，避免慢任务覆盖新输入 */
    private var engineInputGeneration = 0L
    /** 端侧性能基线（内存环形缓冲，不落盘、不记录输入内容） */
    private val performanceMetrics = PerformanceMetrics()
    private var frameMetricsListener: Window.OnFrameMetricsAvailableListener? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { r -> mainHandler.post(r) }

    /** 可选小 LLM 增强包：独立 MiniIME-llm 线程，停顿后异步重排；默认关闭、无包自动跳过 */
    private var llmEnhancer: LlmEnhancer? = null
    private var llmConfiguredStamp: String = ""
    private var llmBindRunnable: Runnable? = null
    private var llmPackUsable: Boolean = false
    private var llmSeq: Long = 0L
    private var llmDebounce: Runnable? = null
    private var llmPresentedPreedit: String = ""
    private var llmPresentedWords: List<String> = emptyList()
    private var llmPresentedMap: IntArray? = null
    private var llmPresentedLocal: Array<String?>? = null

    /** 防止服务销毁后回主线程继续 init */
    @Volatile
    private var destroyed = false

    /** 引擎是否初始化成功；未就绪时按键直接忽略（不崩溃） */
    @Volatile
    private var engineReady = false

    /** 候选栏与键盘引用；onCreateInputView 之前为 null */
    private var composeInput: ImeInputView? = null

    /** 英文滑行/神经校对状态：完全本机运行，不联网 */
    private var swipeCandidates: List<String>? = null
    private val englishWord = StringBuilder()
    // 显式后台预热 + volatile 引用：后台初始化未完成时主线程直接降级跳过，绝不等 lazy 锁
    @Volatile private var neuralProofreader: NeuralProofreader? = null
    @Volatile private var swipeDecoder: SwipeDecoder? = null
    /** 英文滑行词表 / ONNX 校对器是否已在后台预热，避免首次英文空格或滑行卡主线程 */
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

    /** 当前引擎会话的学习开关状态（与 privateInput 相反，只在变化时重建会话） */
    private var learningOn = true
    /** 当前引擎会话的神经整句重排开关（null 表示尚未与引擎同步） */
    private var neuralRerankOn: Boolean? = null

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

    /** 输入框是否多行（动作键显示「换行」并插入换行符） */
    private var multiline = false

    /** 剪贴板面板与历史 */
    private var clipboardPanel: ClipboardPanel? = null
    private val clipHistory = ArrayList<String>()
    private var clipGen = -1
    private var clipLoaded = false
    private var clipboardOpen = false
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null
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

    override fun onCreate() {
        super.onCreate()
        loadHiddenWords()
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

        // 小 LLM 增强包绝不在 onCreate 构造/绑定：升级安全迁移先关闭旧版遗留的“已启用”，
        // 真正需要时在键盘显示后再懒创建；这样启动阶段不接触 :llm 进程与 libminiime_llm.so。
        try { LlmPack.applySafetyMigration(this) } catch (_: Throwable) {}
        llmPackUsable = false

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
            var installed = DictInstaller.isInstalled(applicationContext)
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

    /** 在专用引擎线程同步执行并等待结果（仅用于 init/select 等低频控制路径，按键热路径走异步） */
    private fun <T> engineCall(block: () -> T): T {
        val task = FutureTask(Callable { block() })
        engineWorker.execute(task)
        try {
            return task.get()
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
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

    /** 作废尚未回主线程的旧按键快照（选择/重置/切换输入框后避免旧结果覆盖新状态） */
    private fun invalidateEngineSnapshots() {
        engineInputGeneration++
    }

    /**
     * 按键热路径异步解码：词典查询与候选打分在 MiniIME-engine 线程执行，主线程立即返回。
     * 结果回主线程时只接受最新一代，保证快速连打不会出现旧快照回写。
     */
    private fun pushSnapshotAsync(key: String, sequence: Boolean = false) {
        val gen = ++engineInputGeneration
        val enqueuedNs = System.nanoTime()
        try {
            engineWorker.execute {
                val decodeStartNs = System.nanoTime()
                val snap = try {
                    if (sequence) NativeBridge.pushSequenceSnapshot(key) else NativeBridge.pushKeySnapshot(key)
                } catch (t: Throwable) {
                    Log.w(TAG, "异步解码失败", t)
                    null
                }
                performanceMetrics.recordDecode((System.nanoTime() - decodeStartNs) / 1_000_000.0)
                if (snap == null) return@execute
                mainHandler.post {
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
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                try {
                    val totalMs = metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000.0
                    performanceMetrics.recordFrame(totalMs)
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
        // 建会话前先把学习开关偏好传给引擎（未 init 时只记偏好），避免密码框首次弹出时
        // 先建 learning=true 会话又立刻重建一次
        val wantLearning = learningAllowed()
        val wantNeural = Prefs.neuralRerankEnabled(this)
        CrashJournal.markStage(applicationContext, "engine.init.start")
        try {
            engineWorker.execute {
                var ok = false
                try {
                    try {
                        NativeBridge.setLearningEnabled(wantLearning)
                        NativeBridge.setNeuralRerankEnabled(wantNeural)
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
                        applyLearningMode()
                        syncHiddenWordsIfChanged()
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
     * 后台预热英文滑行与神经校对组件：SQLite 词表读取 + ONNX Runtime 会话创建都放到
     * initWorker，首次在英文模式按空格/滑行时不再临时构造导致掉帧。
     */
    private fun warmAuxiliaryDecoders() {
        if (auxWarmed || destroyed) return
        auxWarmed = true
        try {
            initWorker.execute {
                if (destroyed) return@execute
                try {
                    if (neuralProofreader == null) {
                        val p = NeuralProofreader.get(applicationContext)
                        if (!destroyed) neuralProofreader = p
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "预热神经校对器失败", t)
                }
                if (destroyed) return@execute
                try {
                    if (swipeDecoder == null) {
                        val d = SwipeDecoder(applicationContext)
                        if (!destroyed) swipeDecoder = d
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "预热滑行解码器失败", t)
                }
                if (destroyed) return@execute
                try {
                    // 预热内置拼音纠错模型：加载 TFLite 解释器并跑一次无效样例，避免首次按键时临时初始化
                    PinyinSeq2SeqCorrector.get(applicationContext).correct("zzz")
                } catch (t: Throwable) {
                    Log.w(TAG, "预热拼音纠错模型失败", t)
                }
                if (destroyed) return@execute
                try {
                    localPredictor
                } catch (t: Throwable) {
                    Log.w(TAG, "预热本地联想词对失败", t)
                }
                if (destroyed) return@execute
                try {
                    if (typedHistoryStore == null) {
                        val store = TypedHistoryStore(applicationContext)
                        if (!destroyed) typedHistoryStore = store
                    }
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

    /** 按当前输入框类型切换学习开关（密码等敏感输入框关闭学习与联想） */
    private fun applyLearningMode() {
        if (!NativeBridge.isLoaded || !engineReady) return
        val want = learningAllowed()
        if (learningOn != want) {
            val ok = try {
                engineCall { NativeBridge.setLearningEnabled(want) }
            } catch (t: Throwable) {
                Log.w(TAG, "切换学习开关失败", t)
                false
            }
            if (ok) learningOn = want else Log.w(TAG, "切换学习开关未生效 want=$want")
        }
        engineCall { NativeBridge.setPredictionAllowed(predictionAllowed()) }
    }

    /** 同步设置页的神经整句重排开关；变化时重建会话（保留个人短语），模型缺失时引擎自动回退 */
    private fun applyNeuralRerankMode() {
        if (!NativeBridge.isLoaded || !engineReady) return
        val want = Prefs.neuralRerankEnabled(this)
        if (neuralRerankOn == want) return
        val ok = try {
            engineCall { NativeBridge.setNeuralRerankEnabled(want) }
        } catch (t: Throwable) {
            Log.w(TAG, "切换神经整句重排失败", t)
            false
        }
        if (ok) {
            neuralRerankOn = want
            refreshCandidateBar()
            logv { "神经整句重排 -> $want" }
        } else {
            Log.w(TAG, "神经整句重排切换未生效 want=$want")
        }
    }

    /** 当前是否允许学习：非敏感输入框 + 设置页未关闭「自动学习」 */
    private fun learningAllowed(): Boolean = !privateInput && Prefs.learningEnabled(this)

    /** 当前是否允许联想：中文模式 + 非敏感输入框 + 设置未关闭 */
    private fun predictionAllowed(): Boolean = chineseMode && !privateInput && Prefs.predictionEnabled(this)

    /** 判断输入框是否属于不应学习/联想的敏感类型（密码、IME_FLAG_NO_PERSONALIZED_LEARNING） */
    private fun isSensitiveInput(attribute: EditorInfo?): Boolean {
        if (attribute == null) return false
        if ((attribute.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) return true
        val type = attribute.inputType
        val cls = type and EditorInfo.TYPE_MASK_CLASS
        val variation = type and EditorInfo.TYPE_MASK_VARIATION
        if (cls == EditorInfo.TYPE_CLASS_TEXT) {
            return variation == EditorInfo.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == EditorInfo.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        if (cls == EditorInfo.TYPE_CLASS_NUMBER) {
            return variation == EditorInfo.TYPE_NUMBER_VARIATION_PASSWORD
        }
        return false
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
        composingNow = false
        swipeCandidates = null
        englishWord.setLength(0)
        composeInput?.setChineseMode(chineseMode)
        logv { "hintLocales 预切换: ${if (chineseMode) "中文(全拼)" else "英文"}" }
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // 敏感输入框（密码等）：关闭引擎学习与联想，且不上报任何上下文
        privateInput = isSensitiveInput(attribute)
        // 新输入框：按 hintLocales 预切换语言（手动切换后同输入框 restart 不会被覆盖）
        applyHintedLanguage(attribute, restarting)
        // 切换输入框时丢弃上一次的未完成组字与联想上下文，避免拼音串/上下文带到新输入框
        contextHistory.setLength(0)
        lastCommittedToken = ""
        localWordsByDisplay = null
        pendingEngineKeys.clear()
        // 已初始化时只做轻量版本检查；首次加载已放到 initWorker 预热，避免 onStartInput 主线程读盘。
        if (localPredictorInitialized) localPredictor.reload()
        typedHistoryStore?.reload()
        lastSelStart = -1
        selectionEchoTracker.reset()
        composingNow = false
        swipeCandidates = null
        englishWord.setLength(0)
        clearRecentTouches()
        clearLlmPresentation()
        llmConfiguredStamp = ""
        syncLlmPack()
        if (NativeBridge.isLoaded) {
            invalidateEngineSnapshots()
            engineCall {
                NativeBridge.reset()
                if (engineReady) NativeBridge.setRescoringContext("")
            }
            applyLearningMode()
        }
        // 根据输入框的 imeOptions 决定右下角动作键的文字与动作
        applyEditorAction(attribute)
        refreshCandidateBar()
        logv { "onStartInput restarting=$restarting action=$actionId" }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        // 离开输入框：丢弃未完成组字、上下文与候选栏
        contextHistory.setLength(0)
        lastCommittedToken = ""
        lastSelStart = -1
        selectionEchoTracker.reset()
        composingNow = false
        pendingEngineKeys.clear()
        clearLlmPresentation()
        if (localPredictorInitialized) localPredictor.flush()
        typedHistoryStore?.flush()
        currentPreedit = ""
        if (NativeBridge.isLoaded) {
            invalidateEngineSnapshots()
            engineCall {
                NativeBridge.reset()
                if (engineReady) NativeBridge.setRescoringContext("")
            }
        }
        clearInlineSuggestions()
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
        val host = composeInput ?: return true
        val gen = ++inlineGeneration
        host.beginInlineSuggestions()
        if (suggestions.isEmpty()) return true
        for (suggestion in suggestions) {
            InlineSuggestionCompat.inflate(this, suggestion, mainExecutor) { view ->
                if (destroyed || gen != inlineGeneration || host !== composeInput) return@inflate
                host.addInlineSuggestionView(view)
            }
        }
        return true
    }

    /** 清空内联建议并作废尚未完成的膨胀回调 */
    private fun clearInlineSuggestions() {
        inlineGeneration++
        composeInput?.clearInlineSuggestions()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        clearInlineSuggestions()
        // 合并为一条主线程消息：视图挂到窗口后再量底部避让、同步词库与外观（少两次消息调度）
        mainHandler.post {
            refreshBottomPaddingIfIdle()
            syncClipboardFromStore()
            captureClipboard()
            applyLearningMode()
            applyNeuralRerankMode()
            refreshCandidateBar()
            val night = systemNightMode()
            if (night != darkTheme) setupGlass(night)
            applyAppearance()
            composeInput?.applyPrefs()
            composeInput?.setMaxVisible(Prefs.candMax(this))
            composeInput?.setCandTextSize(Prefs.candFontSp(this))
            applyInputType(info?.inputType)
            updateAutoCaps()
            updateActionEnabled()
            if (!engineReady && !engineStarting) containerRef?.let { scheduleEngineStart(it) }
        }
    }

    /** 输入框类型联动：纯数字/电话输入框自动切到九宫格数字键盘，其余回 26 键 */
    private fun applyInputType(type: Int?) {
        val kb = composeInput ?: return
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
        val echo = selectionEchoTracker.isEcho(newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (actionNeedsText) scheduleActionState()
        val prevSelStart = lastSelStart
        if (newSelStart == newSelEnd) lastSelStart = newSelStart
        // 命中预期回声：这是输入法自己编辑的迟到回报，直接忽略，绝不能让它取消刚开始的新组字
        if (echo) return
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
        logv { "光标移出组字范围，已取消组字" }
    }

    private fun updateAutoCaps() {
        val kb = composeInput ?: return
        if (chineseMode) {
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
        val kb = composeInput ?: return
        kb.setActionEnabled(!actionNeedsText || hasInputText())
    }

    /** 空格滑动移光标：每次一格（左右方向键） */
    private fun moveCursor(dir: Int) {
        try {
            sendDownUpKeyEvents(if (dir < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
        } catch (_: Throwable) {
        }
    }

    /** 系统请求输入视图时创建 Compose 键盘表面（候选栏 + 键盘 + 展开层由 ComposeInputView 统一承载） */
    override fun onCreateInputView(): View {
        return try {
            CrashJournal.markStage(applicationContext, "ImeService.onCreateInputView.start")
            val view = createInputViewInternal()
            CrashJournal.markStage(applicationContext, "ImeService.onCreateInputView.end")
            view
        } catch (t: Throwable) {
            CrashJournal.record(this, t, "ImeService.onCreateInputView")
            buildFallbackInputView(t)
        }
    }

    /**
     * 完整外观首帧自愈：Compose 视图若因运行时问题测出 0 高度或不可见，
     * 说明本机渲染不出来，立刻退回安全键盘并记住（下次启动直接安全模式）。
     */
    private fun verifyInputViewHeight(input: ComposeInputView) {
        input.postDelayed({
            if (destroyed || composeInput !== input) return@postDelayed
            val ok = input.height > 0 && input.width > 0 && input.isShown
            CrashJournal.markStage(applicationContext, "compose.firstFrame ok=$ok ${input.width}x${input.height}")
            if (!ok) {
                Prefs.setFullKeyboardEnabled(applicationContext, false)
                try {
                    val safe = buildNativeInputView()
                    composeInput = safe
                    containerRef = safe
                    setInputView(safe)
                    applyAppearance()
                } catch (t: Throwable) {
                    CrashJournal.record(applicationContext, t, "fallback.toSafeInputView")
                }
            }
        }, 600L)
    }

    /** 仅构建原生自绘输入视图（不触碰 Compose 路径）。 */
    private fun buildNativeInputView(): NativeInputView = NativeInputView(this).also {
        it.onKeyListener = { key -> onKey(key) }
        it.onKeyTouchListener = { key, dx, dy -> onLetterTouch(key, dx, dy) }
        it.onLongPressListener = { openSettings() }
        it.onCursorMoveListener = { dir -> moveCursor(dir) }
        it.onSwipeListener = { trace -> handleSwipe(trace) }
        it.onSelectListener = { index -> onSelect(index) }
        it.onCandidateLongPressListener = { index -> handleCandidateLongPress(index) }
        it.onToolbarListener = { tool ->
            when (tool) {
                CandidateUi.TOOL_SETTINGS -> openSettings()
                CandidateUi.TOOL_CLIPBOARD -> toggleClipboard()
                CandidateUi.TOOL_HIDE -> requestHideSelf(0)
            }
        }
        it.setChineseMode(chineseMode)
        it.setActionLabel(resolveActionLabel(actionId))
        it.applyPrefs()
        it.setMaxVisible(Prefs.candMax(this))
        it.setCandTextSize(Prefs.candFontSp(this))
    }

    /** onCreateInputView 兜底：即使输入视图初始化抛出异常，也让系统仍能弹出一个可读的错误面板并进入设置页。 */
    private fun buildFallbackInputView(t: Throwable): View {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 72, 48, 72)
            setBackgroundColor(0xFF101010.toInt())
        }
        val tv = android.widget.TextView(this).apply {
            text = "MiniIME 输入法界面初始化失败\n" + t.javaClass.simpleName + ": " + (t.message ?: "") +
                "\n\n" + t.stackTrace.take(4).joinToString("\n") { it.toString() }
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextIsSelectable(true)
        }
        box.addView(tv)
        val btn = android.widget.Button(this).apply {
            text = "打开 MiniIME 设置 / 查看日志"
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
        clearInlineSuggestions()
        decorLayoutListener?.let { decorBoundView?.removeOnLayoutChangeListener(it) }
        decorBoundView = null
        decorLayoutListener = null
        insetsAnimationCleanup?.invoke()
        insetsAnimationCleanup = null

        val density = resources.displayMetrics.density
        // 默认先给安全键盘：它只用系统原生 View，绝不依赖 Compose/自绘/皮肤线程，
        // 保证「键盘一定能弹出来」。用户主动选择或已确认可用的机器才走完整外观。
        // 渲染顺序：原生自绘（默认，外观与 Compose 版一致且不需要 View 树生命周期宿主）
        // → Compose 液态玻璃（用户手动开启的实验项）→ 纯原生安全键盘（最后兜底）。
        val wantCompose = Prefs.fullKeyboardEnabled(this)
        val input: ImeInputView = when {
            !wantCompose -> NativeInputView(this)
            else -> try {
                ComposeInputView(this)
            } catch (t: Throwable) {
                CrashJournal.record(this, t, "ComposeInputView.create")
                Prefs.setFullKeyboardEnabled(this, false)
                NativeInputView(this)
            }
        }
        input.also {
            it.onKeyListener = { key -> onKey(key) }
            it.onKeyTouchListener = { key, dx, dy -> onLetterTouch(key, dx, dy) }
            it.onLongPressListener = { openSettings() }
            it.onCursorMoveListener = { dir -> moveCursor(dir) }
            it.onSwipeListener = { trace -> handleSwipe(trace) }
            it.onSelectListener = { index -> onSelect(index) }
            it.onCandidateLongPressListener = { index -> handleCandidateLongPress(index) }
            it.onToolbarListener = { tool ->
                when (tool) {
                    CandidateUi.TOOL_SETTINGS -> {
                        if (clipboardOpen) closeClipboard()
                        openSettings()
                    }
                    CandidateUi.TOOL_CLIPBOARD -> toggleClipboard()
                    CandidateUi.TOOL_HIDE -> requestHideSelf(0)
                }
            }
            it.setChineseMode(chineseMode)
            it.setActionLabel(resolveActionLabel(actionId))
            it.applyPrefs()
            it.setMaxVisible(Prefs.candMax(this))
            it.setCandTextSize(Prefs.candFontSp(this))
            it.setBackdropBlur((Prefs.blurDp(this) * 0.55f * density).coerceIn(8f * density, 32f * density))
        }
        composeInput = input
        containerRef = input
        hairRef = null
        scheduleActionState()
        if (input is ComposeInputView) verifyInputViewHeight(input)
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
     * 面板底色三种状态：
     * - 拿不到跨窗口模糊 → 不透明黑（保证可读）；
     * - 有模糊 → 只压 18% 黑（磨砂玻璃）；
     * - 窗口是全屏、模糊会把整屏糊掉 → 关掉模糊，用 30% 黑的透明玻璃（背后画面是清晰的）。
     */
    private fun panelColor(): Int {
        // 系统黑夜模式：实色 #050505 不透明面板（像系统深色键盘，保证暗底上白字清晰）
        if (darkTheme) return COLOR_PANEL_SOLID
        val alpha = (Prefs.bgOpacity(this) * 255 / 100).coerceIn(0, 255)
        return (alpha shl 24) or (COLOR_PANEL_SOLID and 0x00FFFFFF)
    }

    /**
     * 面板背景：
     * - 真毛玻璃生效（glassBlurActive）→ 上圆角的磨砂玻璃板（半透明黑渐变，透出糊掉的背景）；
     * - 毛玻璃不可用 → 与参考输入法截图完全一致的实色 #050505 方底（无圆角、无渐变、无发丝线）。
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
                val t = (Prefs.bgOpacity(this@ImeService) / 100f).coerceIn(0f, 1f)
                val topA = ((0.03f + 0.54f * t) * 255f).toInt().coerceIn(0, 255)
                val botA = ((0.02f + 0.42f * t) * 255f).toInt().coerceIn(0, 255)
                colors = intArrayOf(
                    (topA shl 24) or 0x00F7F7F7,
                    (botA shl 24) or 0x00F2F2F2,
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
        composeInput?.setGlassMode(glass)
        composeInput?.setGlassOpacity(Prefs.bgOpacity(this))
        composeInput?.setBackdropBlur(
            (Prefs.blurDp(this) * 0.55f * resources.displayMetrics.density)
                .coerceIn(8f * resources.displayMetrics.density, 32f * resources.displayMetrics.density)
        )
        if (!glass) {
            val rounded = Prefs.corners(this)
            val opaque = Prefs.bgOpacity(this) >= 100
            val childBg = if (darkTheme) COLOR_PANEL_SOLID
            else if (rounded || !opaque) Color.TRANSPARENT else COLOR_PANEL_SOLID
            composeInput?.setPanelBg(childBg)
        }
        syncGlassBlur()
    }

    /** 面板顶部发丝线颜色：只有磨砂玻璃板才画；实色 #050505 时与参考截图一样没有线 */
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
        val night = systemNightMode(newConfig)
        if (night == darkTheme) return
        setupGlass(night)
        applyAppearance()
        composeInput?.invalidate()
    }

    private fun setupGlass(night: Boolean = systemNightMode()) {
        darkTheme = night
        // 系统深色模式：使用实色黑夜键盘（面板 #050505 / 深灰键帽 / 白字蓝首选），不启用浅色玻璃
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
     * 细节与兜底见 GlassBlurWindow。
     */
    private fun syncGlassBlur() {
        if (!glassEnabled) {
            glassBlurWindow?.setVisible(false)
            glassBlurActive = false
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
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
        val density = resources.displayMetrics.density
        val blur = glassBlurWindow ?: GlassBlurWindow(this) { window?.window?.decorView }
            .also { glassBlurWindow = it }
        blur.configure(
            radiusPx = (Prefs.blurDp(this) * density).toInt(),
            cornerTopPx = 0f,
            cornerBottomPx = 0f
        )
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

    override fun onWindowShown() {
        super.onWindowShown()
        composeInput?.setWindowVisible(true)
        attachFrameMetrics()
        // Android 17 QPR2：请求与 MiniIME 动效匹配的显隐时长（仅影响系统 IME 窗口过渡，不改应用侧 Insets 动画语义）
        (window?.window?.decorView ?: composeInput)?.let { ImeInsetsAnimationCompat.applyDurationOverrides(it) }
        // 窗口刚显示时子窗口的 token 才可用；稍等一帧让布局稳定
        mainHandler.removeCallbacks(syncGlassRunnable)
        mainHandler.postDelayed(syncGlassRunnable, 60L)
        // 小 LLM 增强包：若之前因真实内存压力释放了模型，窗口可见后按需重载；失败自动回落基线候选
        syncLlmPack()
    }

    override fun onWindowHidden() {
        detachFrameMetrics()
        mainHandler.removeCallbacks(syncGlassRunnable)
        composeInput?.setWindowVisible(false)
        composeInput?.cancelPendingInput()
        // 键盘隐藏说明用户已离开当前输入态：丢弃尚未回放的冷启动按键，避免下次弹出时突然插入旧字符
        pendingEngineKeys.clear()
        // 键盘隐藏只停异步重排任务，保留已加载模型暖缓存（UI_HIDDEN 不是内存压力）
        clearLlmPresentation()
        if (localPredictorInitialized) localPredictor.flush()
        typedHistoryStore?.flush()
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
        val navRes = run {
            val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else (32f * resources.displayMetrics.density).toInt()
        }
        val lift = (LIFT_DP * resources.displayMetrics.density).toInt()
        val pad = bottomPaddingPx(overlap, navInset, sysNav, navRes, lift)
        if (container.paddingBottom != pad) {
            container.setPadding(0, 0, 0, pad)
            logv { "底部避让 overlap=$overlap inset=$navInset sysNav=$sysNav navRes=$navRes -> padding=$pad" }
        }
    }

    /** KeyboardView 的按键回调入口：所有按键都在主线程，与 native 调用同线程 */
    private fun onKey(key: String) {
        logv { "onKey len=${key.length}" }
        clearInlineSuggestions()
        swipeCandidates = null
        val wasSpace = key == KeyboardUi.KEY_SPACE
        if (!wasSpace) lastSpaceAt = 0L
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
        // 空格：中文且组字中 = 首选上屏；英文连续两次空格（700ms 内）= 补句号，其余上屏半角空格
        if (key == KeyboardUi.KEY_SPACE) {
            if (chineseMode && composingNow) {
                lastSpaceAt = 0L
                selectCandidate(0)
            } else {
                val now = SystemClock.uptimeMillis()
                val before = if (!chineseMode && lastSpaceAt > 0L && now - lastSpaceAt <= 700L)
                    currentInputConnection?.getTextBeforeCursor(1, 0) else null
                val doubleSpace = before == " "
                if (!chineseMode && !doubleSpace) maybeProofreadEnglishWord()
                if (doubleSpace) {
                    lastSpaceAt = 0L
                    currentInputConnection?.deleteSurroundingText(1, 0)
                    if (!privateInput && contextHistory.isNotEmpty() && contextHistory[contextHistory.length - 1] == ' ') {
                        contextHistory.setLength(contextHistory.length - 1)
                    }
                    commitText(". ")
                } else {
                    lastSpaceAt = now
                    commitText(" ")
                }
            }
            return
        }
        // 退格：中文且组字中 = 交给引擎删拼音；否则删光标前一个字符
        if (key == KeyboardUi.KEY_BACKSPACE) {
            if (chineseMode && composingNow) {
                popRecentTouch()
                pushSnapshotAsync(key)
            } else {
                if (!chineseMode && englishWord.isNotEmpty()) englishWord.setLength(englishWord.length - 1)
                deleteBackward()
            }
            return
        }

        // 表情：直接上屏（若中文组字中先把首选上屏，避免表情插在拼音前）
        if (key.startsWith("emoji:")) {
            commitAuxiliaryText(key.removePrefix("emoji:"))
            return
        }

        // 数字键盘的小数点：中文模式下也固定输出半角「.」（不映射成句号）
        if (key == KeyboardUi.KEY_NUM_DOT) {
            commitAuxiliaryText(".")
            return
        }

        // 以下只处理单字符（字母 / 数字 / 标点 / 符号）
        if (key.length != 1) {
            Log.w(TAG, "未知按键（长度 ${key.length}）")
            return
        }
        val c = key[0]

        // 字母键
        if (c in 'a'..'z' || c in 'A'..'Z') {
            if (!chineseMode) {
                // 英文模式：直接上屏（Shift 产生的就是大写），记录当前单词供端侧神经校对
                commitText(key)
                if (englishWord.length < 24) englishWord.append(c.lowercaseChar())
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

        // 数字 / 标点 / 符号：中文模式下把常见半角标点映射成全角中文标点
        if (!chineseMode) englishWord.setLength(0)
        commitPunctuation(key)
    }

    /** 把一个字母推给引擎，并刷新候选栏与日志 */
    /** 把一个字母推给引擎：词典查询/解码在 MiniIME-engine 线程异步完成，主线程不等待 */
    private fun pushLetter(c: Char) {
        // 乐观标记组字态，保证紧接着的空格/退格/标点按键能按组字语义进入引擎队列（顺序由单线程队列保证）
        if (chineseMode) composingNow = true
        pushSnapshotAsync(LETTER_KEYS[c - 'a'])
    }

    /**
     * 上屏标点 / 数字 / 表情等辅助文本：若中文模式正在组字，先一次 JNI 选中首选上屏并收拢组字，
     * 再提交辅助文本，避免「标点跑到首选词前面」或拼音组字一直悬挂。
     */
    private fun commitAuxiliaryText(text: String) {
        if (chineseMode && composingNow) {
            invalidateEngineSnapshots()
            try {
                val first = engineIndex(0).coerceAtLeast(0)
                val s = engineCall { NativeBridge.selectSnapshot(first) }
                var stillComposing = false
                if (s.isNotEmpty()) {
                    if (s[0].isNotEmpty()) commitText(s[0])
                    stillComposing = s.size > 1 && s[1] == "1"
                    applySnapshot(s, 1)
                }
                if (stillComposing) {
                    // 选首选后仍有剩余字母：丢弃余下拼音，避免组字悬挂到标点之后
                    engineCall { NativeBridge.reset() }
                    composingNow = false
                    refreshCandidateBar()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "收拢组字失败", t)
                engineCall { NativeBridge.reset() }
                composingNow = false
                refreshCandidateBar()
            }
        }
        commitText(text)
    }

    /** 提交数字 / 标点 / 符号：中文模式半角→全角，英文模式全角→半角（符号页的键在英文下也顺手） */
    private fun commitPunctuation(key: String) {
        val text = if (chineseMode) mapChinesePunctuation(key) else mapEnglishPunctuation(key)
        commitAuxiliaryText(text)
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
        "“", "”" -> "\""
        "‘", "’" -> "'"
        "￥" -> "¥"
        else -> key
    }

    /** 常见半角标点到中文全角标点的映射（中文模式） */
    private fun mapChinesePunctuation(key: String): String = when (key) {
        "," -> "，"
        "." -> "。"
        "?" -> "？"
        "!" -> "！"
        ":" -> "："
        ";" -> "；"
        "(" -> "（"
        ")" -> "）"
        "~" -> "～"
        else -> key
    }

    /** 中/英切换：切换时丢弃未完成的拼音，避免中文拼音串带进英文模式 */
    private fun toggleLanguage() {
        chineseMode = !chineseMode
        composingNow = false
        swipeCandidates = null
        englishWord.setLength(0)
        lastCommittedToken = ""
        if (NativeBridge.isLoaded) {
            invalidateEngineSnapshots()
            engineCall {
                NativeBridge.reset()
                // 英文模式/敏感输入框/手动关闭时关掉下一词预测（预测只对上屏汉字有意义），普通中文再开
                NativeBridge.setPredictionAllowed(predictionAllowed())
            }
        }
        composeInput?.setChineseMode(chineseMode)
        lastSelStart = -1
        updateAutoCaps()
        refreshCandidateBar()
        logv { "输入语言: ${if (chineseMode) "中文(全拼)" else "英文"}" }
    }

    /** 动作键：有未完成拼音先按首选上屏，再触发编辑器动作（搜索/发送等） */
    private fun performActionKey() {
        if (chineseMode && composingNow) {
            selectCandidate(0)
        }
        val ic = currentInputConnection
        if (ic == null) {
            Log.w(TAG, "performEditorAction: 无输入连接")
            return
        }
        // 空输入框的发送键为禁用态：不触发发送
        if (actionNeedsText && !hasInputText()) {
            updateActionEnabled()
            return
        }
        if (actionId == EditorInfo.IME_NULL) {
            ic.commitText("\n", 1)
            logv { "上屏换行" }
            return
        }
        ic.performEditorAction(actionId)
        logv { "performEditorAction($actionId)" }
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
            composeInput?.setActionLabel(getString(R.string.action_enter))
            composeInput?.setActionEnabled(true)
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
        composeInput?.setActionLabel(resolveActionLabel(actionId))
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
        val swiped = swipeCandidates
        if (swiped != null) {
            val word = swiped.getOrNull(index) ?: run { refreshCandidateBar(); return }
            swipeCandidates = null
            commitText(word + " ")
            refreshCandidateBar()
            return
        }
        if (!NativeBridge.isLoaded || !engineReady) return
        selectCandidate(index)
    }

    /** 一次 JNI 取出 select 结果与选后快照：把返回文本上屏并刷新候选栏（可能还有剩余字母在组字） */
    private fun selectCandidate(displayIndex: Int) {
        val preeditForHistory = currentPreedit
        val index = engineIndex(displayIndex)
        if (index < 0) {
            val localWord = localWordAt(displayIndex)
            if (localWord != null) {
                rememberTyped(preeditForHistory, localWord)
                commitText(localWord)
                // 引擎里没有这条本地联想，选后丢弃旧联想态；随后按新词展示本地可衔接的下一词
                if (NativeBridge.isLoaded && engineReady) {
                    invalidateEngineSnapshots()
                    engineCall {
                        NativeBridge.reset()
                        NativeBridge.setRescoringContext(contextHistory.toString())
                    }
                }
                composingNow = false
                showLocalPredictions()
                return
            }
            refreshCandidateBar()
            return
        }
        invalidateEngineSnapshots()
        val s = try {
            engineCall { NativeBridge.selectSnapshot(index) }
        } catch (t: Throwable) {
            Log.w(TAG, "selectSnapshot 失败", t)
            refreshCandidateBar()
            return
        }
        if (s.isEmpty()) {
            refreshCandidateBar()
            return
        }
        val text = s[0]
        if (text.isNotEmpty()) {
            rememberTyped(preeditForHistory, text)
            commitText(text)
        }
        applySnapshot(s, 1)
    }

    /** 纯本地联想展示：无引擎快照时直接按最近上屏词给出学习到的下一词 */
    /** 取本地联想预测并按隐藏词过滤：无隐藏命中时直接复用缓存列表，避免逐键 filter 分配 */
    private fun localPredictions(limit: Int): List<String> {
        if (lastCommittedToken.isEmpty()) return emptyList()
        val raw = localPredictor.predict(lastCommittedToken, limit)
        if (raw.isEmpty() || hiddenWords.isEmpty()) return raw
        var filtered: ArrayList<String>? = null
        for (i in raw.indices) {
            val w = raw[i]
            if (w in hiddenWords) {
                if (filtered == null) {
                    filtered = ArrayList(raw.size)
                    for (j in 0 until i) filtered.add(raw[j])
                }
            } else if (filtered != null) {
                filtered.add(w)
            }
        }
        return filtered ?: raw
    }

    /** 同步增强包开关/模型文件到独立 :llm 推理进程；任何异常都只关闭增强，不影响键盘启动 */
    private fun syncLlmPack() {
        try {
            val enabled = LlmPack.enabled(this)
            val info = LlmPack.info(this)
            val usable = enabled && info.valid
            llmPackUsable = usable
            val stamp = if (usable) "${LlmPack.modelFile(this).absolutePath}|${info.sizeBytes}" else ""
            if (stamp == llmConfiguredStamp) return
            llmConfiguredStamp = stamp
            llmBindRunnable?.let { mainHandler.removeCallbacks(it) }
            llmBindRunnable = null
            if (!usable) {
                llmEnhancer?.configure(false, null)
                return
            }
            val path = LlmPack.modelFile(this).absolutePath
            // 绑定/加载放在键盘首帧之后延迟执行，避免启动路径被服务绑定阻塞或牵连
            val task = Runnable {
                if (destroyed || !llmPackUsable || llmConfiguredStamp != stamp) return@Runnable
                val enhancer = llmEnhancer ?: try {
                    LlmEnhancer(applicationContext, mainHandler) { seq, scores -> onLlmScores(seq, scores) }
                        .also { llmEnhancer = it }
                } catch (_: Throwable) {
                    llmPackUsable = false
                    null
                }
                try { enhancer?.configure(true, path) } catch (_: Throwable) {
                    llmPackUsable = false
                }
            }
            llmBindRunnable = task
            mainHandler.postDelayed(task, 900L)
        } catch (_: Throwable) {
            llmPackUsable = false
            llmConfiguredStamp = ""
        }
    }

    /** 展示组字候选的统一入口：记录当前列表快照，并在停顿后触发小 LLM 语义重排 */
    private fun presentComposingCandidates(preedit: String, words: List<String>, map: IntArray?, local: Array<String?>?) {
        displayMap = map
        localWordsByDisplay = local
        llmSeq++
        cancelLlmDebounce()
        llmPresentedPreedit = preedit
        llmPresentedWords = words
        llmPresentedMap = map
        llmPresentedLocal = local
        composeInput?.setState(preedit, words, false)
        scheduleLlmRerank(preedit, words)
    }

    private fun clearLlmPresentation() {
        llmSeq++
        cancelLlmDebounce()
        llmEnhancer?.cancel()
        llmPresentedPreedit = ""
        llmPresentedWords = emptyList()
        llmPresentedMap = null
        llmPresentedLocal = null
    }

    private fun cancelLlmDebounce() {
        llmDebounce?.let { mainHandler.removeCallbacks(it) }
        llmDebounce = null
    }

    /** 只有普通输入框、已启用且本地包有效时才调度；敏感框/关闭时直接跳过，零网络零落盘 */
    private fun scheduleLlmRerank(preedit: String, words: List<String>) {
        if (privateInput || !chineseMode || preedit.isEmpty() || words.size < 2) return
        if (!llmPackUsable) return
        val enhancer = llmEnhancer ?: return
        val seq = llmSeq
        val context = contextHistory.toString().takeLast(48)
        val prompt = "上文：${context.ifEmpty { "（无）" }}\n拼音：$preedit\n最合适的候选词是："
        val candidates = words.take(LlmRerankPolicy.MAX_CANDIDATES)
        val task = Runnable {
            if (seq != llmSeq || privateInput || destroyed) return@Runnable
            enhancer.submit(seq, prompt, candidates)
        }
        llmDebounce = task
        mainHandler.postDelayed(task, 380L)
    }

    /** MiniIME-llm 打分回到主线程：序号/拼音/敏感态任一变化即丢弃，仅重排当前展示，不改引擎与词库 */
    private fun onLlmScores(seq: Long, scores: List<Float>) {
        if (destroyed || privateInput || seq != llmSeq) return
        val words = llmPresentedWords
        if (words.size < 2 || llmPresentedPreedit.isEmpty() || llmPresentedPreedit != currentPreedit) return
        val order = LlmRerankPolicy.reorder(scores.toFloatArray(), words.size)
        if (order.indices.all { order[it] == it }) return
        val newWords = order.map { words[it] }
        val newMap = llmPresentedMap?.let { m -> IntArray(order.size) { m[order[it]] } }
        val newLocal = llmPresentedLocal?.let { l -> Array<String?>(order.size) { l[order[it]] } }
        llmPresentedWords = newWords
        llmPresentedMap = newMap
        llmPresentedLocal = newLocal
        displayMap = newMap
        localWordsByDisplay = newLocal
        llmSeq++ // 防止同一结果重复应用；下一次按键快照会重新递增序号
        composeInput?.setState(llmPresentedPreedit, newWords, false)
        logv { "小 LLM 候选重排已应用" }
    }

    private fun showLocalPredictions() {
        val bar = composeInput ?: return
        clearRecentTouches()
        clearLlmPresentation()
        currentPreedit = ""
        val preds = if (predictionAllowed()) localPredictions(8) else emptyList()
        if (preds.isEmpty()) {
            displayMap = null
            localWordsByDisplay = null
            currentPreedit = ""
            bar.setState("", emptyList())
            return
        }
        displayMap = IntArray(preds.size) { -1 }
        localWordsByDisplay = Array<String?>(preds.size) { preds[it] }
        bar.setState("", preds, true)
    }

    /** 候选栏长按：个人词库已取消，改为本地隐藏该候选（「不再推荐」），不改自学习数据 */
    private fun handleCandidateLongPress(displayIndex: Int) {
        if (clipboardOpen || !NativeBridge.isLoaded || !engineReady) return
        // 滑行候选是临时解码列表，与引擎联想映射无关，长按不能按旧下标隐藏
        if (swipeCandidates != null) return
        val word = composeInput?.candidateAt(displayIndex) ?: return
        val index = engineIndex(displayIndex)
        if (index < 0 && localWordAt(displayIndex) == null) return
        if (word.length <= 1) {
            Toast.makeText(this, "单字不可删除", Toast.LENGTH_SHORT).show()
            return
        }
        if (hiddenWords.size >= 300) hiddenWords.clear()
        hiddenWords.add(word)
        persistHiddenWords()
        Toast.makeText(this, "不再推荐：$word", Toast.LENGTH_SHORT).show()
        val snap = try { engineCall { NativeBridge.snapshot() } } catch (_: Throwable) { null }
        if (snap != null) applySnapshot(snap) else refreshCandidateBar()
    }

    /** 用引擎当前快照刷新候选栏；未组字或未就绪时清空（自动隐藏） */
    private fun refreshCandidateBar() {
        val bar = composeInput ?: return
        if (!NativeBridge.isLoaded || !engineReady) {
            displayMap = null
            localWordsByDisplay = null
            composingNow = false
            currentPreedit = ""
            clearLlmPresentation()
            bar.setState("", emptyList())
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

    private fun typedHistoryAllowed(): Boolean = !privateInput && Prefs.learningEnabled(this)

    /** 记录本次上屏的字/词：仅非敏感输入框且开启学习时记录 */
    private fun rememberTyped(preedit: String, text: String) {
        if (preedit.isEmpty() || text.isEmpty() || !typedHistoryAllowed()) return
        typedHistoryStore?.remember(preedit, text)
    }

    /** 同拼音再次输入时取上次上屏文本并提到候选最前；无记录/已隐藏/敏感输入时返回 null */
    private fun promoteRemembered(preedit: String, words: List<String>, map: IntArray?): TypedHistory.Promoted? {
        if (preedit.isEmpty() || !typedHistoryAllowed()) return null
        val remembered = typedHistoryStore?.lookup(preedit) ?: return null
        if (remembered in hiddenWords) return null
        return TypedHistory.promote(remembered, words, map)
    }

    /** 解析 native 打包快照（从 offset 起 [composing, preedit, prediction, 候选...]）并推给候选栏 */
    private fun applySnapshot(s: Array<String>, offset: Int = 0) {
        val bar = composeInput ?: return
        if (s.size < offset + 3) {
            displayMap = null
            localWordsByDisplay = null
            composingNow = false
            currentPreedit = ""
            clearLlmPresentation()
            bar.setState("", emptyList())
            return
        }
        val composing = s[offset] == "1"
        composingNow = composing
        if (!composing) clearRecentTouches()
        val preedit = s[offset + 1]
        currentPreedit = if (composing) preedit else ""
        val predicting = s[offset + 2] == "1" && predictionAllowed()
        val localPreds = if (!composing && predictionAllowed()) localPredictions(8) else emptyList()
        if (!composing && !predicting && localPreds.isEmpty()) {
            displayMap = null
            localWordsByDisplay = null
            currentPreedit = ""
            clearLlmPresentation()
            bar.setState("", emptyList())
            return
        }
        // 组字态：只过滤用户主动隐藏的词，不再按音节数硬删合理长词/短语；
        // 中英混输、重复尾字母纠错与搭配提升统一交给 CandidateRanker 排序。
        val plan = if (composing) CandidateRanker.plan(preedit) else null
        val start = offset + 3
        val filtered = CandidateFilter.filter(s.asList().subList(start, s.size), hiddenWords, if (composing) preedit else "")
        val list = filtered.words
        val baseMap = filtered.baseMap
        // 组字态候选重排：整词英文置顶、中英混输补全、笔误纠错提升、本机上下文搭配提升
        if (composing && list.isNotEmpty()) {
            // 复用逐键草稿数组：CandidateRanker 只读取前 list.size 个引擎下标，避免每键分配 IntArray
            if (rankEngineIds.size < list.size) rankEngineIds = IntArray(list.size)
            val engineIds = rankEngineIds
            for (i in list.indices) engineIds[i] = baseMap?.get(i) ?: i
            val predicted = if (predictionAllowed() && lastCommittedToken.isNotEmpty()) {
                localPredictor.predict(lastCommittedToken, 8)
            } else emptyList()
            val ranked = if (plan != null) CandidateRanker.rerank(plan, preedit, list, engineIds, predicted)
                else CandidateRanker.rerank(preedit, list, engineIds, predicted)
            if (ranked != null) {
                var identity = ranked.words.size == list.size
                if (identity) {
                    for (i in ranked.words.indices) if (ranked.map[i] != i) { identity = false; break }
                }
                var outMap = if (identity) null else ranked.map
                var hasSynthetic = false
                for (id in ranked.map) if (id < 0) { hasSynthetic = true; break }
                var outLocal = if (hasSynthetic) {
                    Array(ranked.words.size) { if (ranked.map[it] < 0) ranked.words[it] else null }
                } else null
                var outWords = ranked.words
                // 上下文感知拼音纠错：非合法拼音的错拼串，把引擎试算择优后的纠错词放到最前
                val corrected = prependCorrections(correctionWordsFor(preedit), outWords, outMap, outLocal)
                if (corrected != null) {
                    outWords = corrected.words
                    outMap = corrected.map
                    outLocal = corrected.localWords
                }
                val promoted = promoteRemembered(preedit, outWords, outMap)
                if (promoted != null) {
                    outWords = promoted.words
                    outMap = promoted.map
                    outLocal = promoted.localWords
                }
                presentComposingCandidates(preedit, outWords, outMap, outLocal)
                return
            }
        }
        // 联想态：把本地学到的下一词排到前面；纯本地词用 map=-1 + localWordsByDisplay 记录，点选时直接上屏
        if (!composing && localPreds.isNotEmpty()) {
            val merged = ArrayList<String>(list.size + localPreds.size)
            val mergedMap = ArrayList<Int>(list.size + localPreds.size)
            val mergedLocal = ArrayList<String?>()
            for (lw in localPreds) {
                val enginePos = list.indexOf(lw)
                if (enginePos >= 0) {
                    merged.add(lw)
                    mergedMap.add(baseMap?.get(enginePos) ?: enginePos)
                    mergedLocal.add(null)
                } else {
                    merged.add(lw)
                    mergedMap.add(-1)
                    mergedLocal.add(lw)
                }
            }
            for (j in list.indices) {
                val w = list[j]
                if (w in localPreds) continue
                merged.add(w)
                mergedMap.add(baseMap?.get(j) ?: j)
                mergedLocal.add(null)
            }
            var identity = mergedMap.size == merged.size
            if (identity) {
                for (i in mergedMap.indices) {
                    if (mergedMap[i] != i) { identity = false; break }
                }
            }
            clearLlmPresentation()
            displayMap = if (identity) null else mergedMap.toIntArray()
            localWordsByDisplay = mergedLocal.toTypedArray()
            bar.setState("", merged, true)
            return
        }
        if (composing) {
            var words: List<String> = list
            var map: IntArray? = baseMap
            var local: Array<String?>? = null
            val corrected = prependCorrections(correctionWordsFor(preedit), words, map, local)
            if (corrected != null) {
                words = corrected.words
                map = corrected.map
                local = corrected.localWords
            }
            val promoted = promoteRemembered(preedit, words, map)
            if (promoted != null) {
                presentComposingCandidates(preedit, promoted.words, promoted.map, promoted.localWords)
                return
            }
            if (corrected != null) {
                presentComposingCandidates(preedit, words, map, local)
                return
            }
        }
        if (composing) {
            presentComposingCandidates(preedit, list, baseMap, null)
        } else {
            clearLlmPresentation()
            displayMap = baseMap
            localWordsByDisplay = null
            bar.setState("", list, (predicting || localPreds.isNotEmpty()) && !composing)
        }
    }

    /** 最近上屏的文字（最多保留 64 字符），供引擎做整句联想重排的上下文 */
    private val contextHistory = StringBuilder()

    /** 引擎不支持删除的候选（联想词/静态词）长按「不再推荐」时本地隐藏，并持久化 */
    private val hiddenWords = LinkedHashSet<String>()
    private var hiddenWordsVer = -1

    /**
     * 展示下标 → 引擎候选下标 的映射：仅在「不再推荐」过滤导致列表变化时非空。
     * 否则过滤后的候选栏下标会与引擎下标错位，点选会选中被隐藏的词或错词。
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
        correctionPreedit = ""
        correctionWords = emptyList()
    }

    private fun popRecentTouch() {
        if (recentTouchDx.isNotEmpty()) {
            recentTouchDx.removeLast()
            recentTouchDy.removeLast()
        }
        correctionPreedit = ""
        correctionWords = emptyList()
    }

    /** 本地合成/纠错候选到显示列表的合并结果：map=-1 的项直接按 localWords 上屏 */
    private class MergedDisplay(
        val words: List<String>,
        val map: IntArray?,
        val localWords: Array<String?>?
    )

    /**
     * 把上下文纠错候选放到候选列表最前（本地合成，map=-1）；已存在的词不重复添加。
     * 返回 null 表示没有新增，可继续走原分支避免不必要的数组分配。
     */
    private fun prependCorrections(
        corr: List<String>,
        words: List<String>,
        map: IntArray?,
        local: Array<String?>?
    ): MergedDisplay? {
        if (corr.isEmpty()) return null
        val seen = HashSet<String>(words.size + corr.size)
        seen.addAll(words)
        val adds = ArrayList<String>(corr.size)
        for (w in corr) {
            if (w.isNotEmpty() && seen.add(w)) adds.add(w)
        }
        if (adds.isEmpty()) return null
        val total = adds.size + words.size
        val outWords = ArrayList<String>(total)
        val outLocal = ArrayList<String?>(total)
        val outMap = IntArray(total)
        for (i in adds.indices) {
            val w = adds[i]
            outWords.add(w)
            outMap[i] = -1
            outLocal.add(w)
        }
        for (i in words.indices) {
            val w = words[i]
            outWords.add(w)
            val id = map?.getOrNull(i) ?: i
            outMap[adds.size + i] = id
            outLocal.add(if (id < 0) (local?.getOrNull(i) ?: w) else null)
        }
        return MergedDisplay(outWords, outMap, outLocal.toTypedArray())
    }

    /**
     * 取模型纠错结果：有缓存直接返回；否则安排到后台线程预计算，完成后再刷新当前候选。
     * 按键路径只走内存查表，TFLite 推理不占用主线程。
     */
    private fun pinyinModelHint(preedit: String): String? {
        if (modelHintCache.containsKey(preedit)) return modelHintCache[preedit]
        if (preedit !in modelHintInFlight) {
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
                            correctionPreedit = ""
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
     */
    private fun correctionWordsFor(preedit: String): List<String> {
        if (privateInput || preedit.isEmpty()) return emptyList()
        if (preedit == correctionPreedit) return correctionWords
        correctionPreedit = preedit
        var result: List<String> = emptyList()
        try {
            val rawLen = preedit.count { it in 'a'..'z' || it in 'A'..'Z' }
            val dx = FloatArray(rawLen) { Float.NaN }
            val dy = FloatArray(rawLen) { Float.NaN }
            val have = minOf(rawLen, recentTouchDx.size)
            if (have > 0) {
                val rawStart = rawLen - have
                val touchStart = recentTouchDx.size - have
                for (k in 0 until have) {
                    dx[rawStart + k] = recentTouchDx.elementAt(touchStart + k)
                    dy[rawStart + k] = recentTouchDy.elementAt(touchStart + k)
                }
            }
            val variants = PinyinCorrection.variants(preedit, dx, dy)
            // 内置注意力 Seq2Seq 拼音纠错：只读预计算缓存，未命中时后台计算并在完成后刷新候选
            val modelHint = pinyinModelHint(preedit)
            val probes = ArrayList<String>(variants.size + 1)
            if (!modelHint.isNullOrEmpty()) probes.add(modelHint)
            for (v in variants) if (v != modelHint) probes.add(v)
            if (probes.isNotEmpty() && NativeBridge.isLoaded && engineReady) {
                val probeKey = probes.take(PinyinCorrection.MAX_VARIANTS).joinToString(" ")
                val arr = engineCall { NativeBridge.probeCorrections(probeKey) }
                if (arr.size > 1) {
                    val out = ArrayList<String>(4)
                    for (i in 1 until arr.size) {
                        val w = arr[i]
                        if (w.isNotEmpty() && w !in hiddenWords && w !in out) out.add(w)
                        if (out.size >= 4) break
                    }
                    // 上下文感知：上一词的本机联想预测命中纠错候选时，把它提到纠错候选最前
                    if (out.size > 1 && predictionAllowed() && lastCommittedToken.isNotEmpty()) {
                        val predicted = localPredictor.predict(lastCommittedToken, 8)
                        if (predicted.isNotEmpty()) {
                            var hit = -1
                            for (i in out.indices) if (out[i] in predicted) { hit = i; break }
                            if (hit > 0) {
                                val w = out.removeAt(hit)
                                out.add(0, w)
                            }
                        }
                    }
                    result = out
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "拼音纠错探测失败", t)
        }
        correctionWords = result
        return result
    }
    /** 热路径复用：display 下标 → 引擎候选下标，避免逐键构造 IntArray */
    private var rankEngineIds = IntArray(0)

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
    @Volatile private var typedHistoryStore: TypedHistoryStore? = null

    /** 当前组字的拼音（applySnapshot 同步），选候选上屏时用来记住「拼音→已打过的字」 */
    private var currentPreedit = ""

    /** 最近上屏的汉语词（用于本地联想查找）；遇到标点/空格/英文或切换输入框时清空 */
    private var lastCommittedToken = "" 

    /** 英文模式下上一次空格键的按下时刻（用于双击空格补句号） */
    private var lastSpaceAt = 0L

    /** 「不再推荐」的本地持久化：仅存用户主动长按的词语，读取/写入均本地 SharedPreferences */
    private fun loadHiddenWords() {
        try {
            val sp = Prefs.prefs(this)
            hiddenWordsVer = sp.getInt("hidden_words_ver", 0)
            hiddenWords.clear()
            sp.getStringSet("hidden_words", null)?.let { hiddenWords.addAll(it) }
        } catch (_: Throwable) {}
    }

    /** 设置页重置学习数据会递增版本号，进入输入法时只在版本变化时重新读取 */
    private fun syncHiddenWordsIfChanged() {
        try {
            val ver = Prefs.prefs(this).getInt("hidden_words_ver", 0)
            if (ver != hiddenWordsVer) loadHiddenWords()
        } catch (_: Throwable) {}
    }

    private fun persistHiddenWords() {
        try {
            Prefs.prefs(this)
                .edit().putStringSet("hidden_words", LinkedHashSet(hiddenWords)).apply()
        } catch (_: Throwable) {}
    }

    /** 滑行输入：中文模式把轨迹字母喂给全拼引擎出候选；英文模式用本地词表解码出最多 8 个候选 */
    private fun handleSwipe(trace: String) {
        if (!NativeBridge.isLoaded || !engineReady) return
        if (clipboardOpen) closeClipboard()
        swipeCandidates = null
        englishWord.setLength(0)
        currentPreedit = ""
        clearRecentTouches()
        if (chineseMode) {
            try {
                invalidateEngineSnapshots()
                engineCall { NativeBridge.reset() }
                composingNow = false
                // 滑行轨迹整串一次性交给引擎线程，Rust 内部只喂字母、末尾取一次展示快照
                val letters = StringBuilder(trace.length)
                for (ch in trace) if (ch in 'a'..'z') letters.append(ch)
                if (letters.isNotEmpty()) {
                    composingNow = true
                    pushSnapshotAsync(letters.toString(), sequence = true)
                } else {
                    refreshCandidateBar()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "中文滑行输入失败", t)
            }
        } else {
            val decoder = swipeDecoder
            if (decoder == null) {
                // 后台词表预热尚未完成：不阻塞主线程，忽略本次滑行，就绪后下一次可用
                refreshCandidateBar()
                return
            }
            val list = try { decoder.decode(trace) } catch (t: Throwable) {
                Log.w(TAG, "英文滑行解码失败", t); emptyList()
            }
            if (list.isEmpty()) {
                Toast.makeText(this, "未识别滑行轨迹", Toast.LENGTH_SHORT).show()
                refreshCandidateBar()
                return
            }
            swipeCandidates = list
            composeInput?.setState("", list, true)
        }
    }

    /** 英文空格上屏前的端侧神经校对：只在非敏感输入框、模型有高置信度纠正时改写当前单词 */
    private fun maybeProofreadEnglishWord() {
        val w = englishWord.toString()
        englishWord.setLength(0)
        if (privateInput || w.length < 3) return
        val proofreader = neuralProofreader ?: return
        val fixed = try { proofreader.suggest(w) } catch (t: Throwable) {
            Log.w(TAG, "端侧校对失败，保持原文", t); null
        } ?: return
        if (fixed == w) return
        val ic = currentInputConnection ?: return
        val cased = if (w[0].isUpperCase()) fixed.replaceFirstChar { it.uppercaseChar() } else fixed
        ic.deleteSurroundingText(w.length, 0)
        if (contextHistory.length >= w.length &&
            contextHistory.substring(contextHistory.length - w.length).equals(w, ignoreCase = true)) {
            contextHistory.setLength(contextHistory.length - w.length)
        }
        commitText(cased)
    }

    /** 把文本提交到当前输入框，并同步上屏历史给引擎 */
    private fun commitText(text: String) {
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
                if (prevTok.isNotEmpty() && Prefs.learningEnabled(this)) localPredictor.learn(prevTok, curTok)
                lastCommittedToken = curTok
            } else {
                lastCommittedToken = ""
            }
            contextHistory.append(text)
            if (contextHistory.length > 64) {
                var cut = contextHistory.length - 64
                // 不把代理对（emoji 等）从中间切开，保证重排上下文是合法 UTF-16
                if (cut > 0 && Character.isLowSurrogate(contextHistory[cut])) cut++
                contextHistory.delete(0, cut)
            }
            if (NativeBridge.isLoaded && engineReady) {
                val ctx = contextHistory.toString()
                enginePost { NativeBridge.setRescoringContext(ctx) }
            }
        }
        logv { "上屏 chars=${text.length}" }
    }

    /** 无组字时退格：优先删除光标前 1 个字符，个别编辑器不支持时退回发送 DEL 按键 */
    private fun deleteBackward() {
        val ic = currentInputConnection ?: return
        // sendDownUpKeyEvents 是 InputMethodService 自身的方法（不是 InputConnection 的）
        if (!ic.deleteSurroundingText(1, 0)) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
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
            }
        }
    }

    // ---------- 剪贴板 ----------

    /** 读取系统剪贴板并记入历史（输入法有焦点时可读，不需要权限） */
    private fun captureClipboard() {
        // 后台也持续采集剪贴板（不依赖键盘可见性）；仅在历史加载完成前跳过，避免空列表覆盖旧数据
        if (!clipLoaded) return
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip = cm.primaryClip ?: return
            if (clip.itemCount <= 0) return
            val text = clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()
            if (text.isEmpty() || text.length > 20000) return
            if (ClipboardStore.add(clipHistory, text)) {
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
        val input = composeInput ?: return null
        val panel = ClipboardPanel(this).apply {
            visibility = View.GONE
            onPick = { text -> pickClipboard(text) }
            onClose = { closeClipboard() }
            onClear = {
                clipHistory.clear()
                ClipboardStore.save(this@ImeService, clipHistory)
                clipGen = ClipboardStore.generation
                refreshClipboardPanel()
            }
            onDelete = { idx ->
                if (idx in clipHistory.indices) {
                    clipHistory.removeAt(idx)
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
        val panel = ensureClipboardPanel() ?: return
        val input = composeInput ?: return
        captureClipboard()
        refreshClipboardPanel()
        input.setKeyboardHiddenForClipboard(true)
        panel.visibility = View.VISIBLE
        clipboardOpen = true
        mainHandler.post { syncGlassBlur() }
        logv { "剪贴板面板打开，共 ${clipHistory.size} 条" }
    }

    private fun closeClipboard() {
        val panel = clipboardPanel ?: return
        if (!clipboardOpen) return
        clipboardOpen = false
        panel.visibility = View.GONE
        composeInput?.setKeyboardHiddenForClipboard(false)
        mainHandler.post { syncGlassBlur() }
    }

    /** 点一条剪贴板内容：收回面板并把文字上屏到当前输入框 */
    private fun pickClipboard(text: String) {
        closeClipboard()
        if (currentInputConnection == null) return
        if (NativeBridge.isLoaded && composingNow) {
            invalidateEngineSnapshots()
            engineCall { NativeBridge.reset() }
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

    /** 打开极简关于页：输入法是 Service，必须带 NEW_TASK 才能启动 Activity */
    private fun openSettings() {
        try {
            startActivity(
                Intent(this, SettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "打开关于页失败", e)
        }
    }

    /** 区分 UI_HIDDEN 与真实内存压力：只有后者释放小 LLM 模型，避免每次切应用都冷加载 */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (TrimMemoryPolicy.isHidden(level)) {
            clearLlmPresentation()
            return
        }
        if (TrimMemoryPolicy.shouldReleaseLlm(level) && llmEnhancer != null) {
            clearLlmPresentation()
            llmConfiguredStamp = ""
            llmPackUsable = false
            llmBindRunnable?.let { mainHandler.removeCallbacks(it) }
            llmBindRunnable = null
            try { llmEnhancer?.configure(false, null) } catch (_: Throwable) {}
            logv { "内存压力 $level：释放小 LLM 模型（窗口可见时可按需重载）" }
        }
    }

    override fun onDestroy() {
        destroyed = true
        if (localPredictorInitialized) localPredictor.flush()
        typedHistoryStore?.flush()
        unregisterClipboardListener()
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
        composeInput = null
        clearLlmPresentation()
        llmBindRunnable?.let { mainHandler.removeCallbacks(it) }
        llmBindRunnable = null
        try { llmEnhancer?.shutdown() } catch (_: Throwable) {}
        llmEnhancer = null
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
            // 丢弃会话（写下学习）并停掉引擎后台写线程；必须在专用引擎线程上执行
            try {
                engineCall { NativeBridge.shutdown() }
            } catch (t: Throwable) {
                Log.w(TAG, "关闭引擎失败", t)
            }
        }
        engineWorker.shutdownNow()
        super.onDestroy()
        logv { "onDestroy" }
    }

    companion object {
        private const val TAG = "MiniIME"

        /** 不透明面板底色 */
        private val COLOR_PANEL_SOLID = 0xFF050505.toInt()

        /** 透明玻璃（模糊生效时）：面板只压一层很淡的暗 */
        private val COLOR_PANEL_CLEAR = 0x33000000
        private val COLOR_HAIR_GLASS = 0x33FFFFFF

        /** 键盘抬高：在导航栏避让之外，再给底部留出的空隙（dp），等同系统的「键盘抬高」 */
        private const val LIFT_DP = 20f

        /** 引擎会话启动兜底等待（ms）：首帧回调异常时也会在建视图后启动 */
        private const val ENGINE_START_FALLBACK_MS = 500L

        /** 26 个小写字母键的编码字符串缓存：按键热路径不再为每个字母新建 String */
        private val LETTER_KEYS = Array(26) { ('a' + it).toString() }
        private const val VERBOSE = false

        /** 玻璃面板的上圆角（dp），做出悬浮玻璃板的观感 */
        private const val PANEL_CORNER_DP = 26f
        private const val COLOR_PANEL_GLASS = 0xFFF5F5F5.toInt()

    }
}