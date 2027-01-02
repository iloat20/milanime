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
import android.view.inputmethod.InputConnection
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
 *    保存引擎，有状态解码/词典/学习 native 调用严格串行在该线程；错音提示随 Rust 快照第 4 槽返回。
 *    主线程仅同步调用轻量输入方案状态机 schemeKey/schemeReset/schemeCursorMoved/schemeExternalCommit，
 *    它们带 inputSessionToken 校验并计入 PerformanceMetrics 的 schemeJni 耗时，不再宣称「主线程零 JNI」）。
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
    /** 端侧性能基线（内存环形缓冲，不落盘、不记录输入内容） */
    private val performanceMetrics = PerformanceMetrics()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { r -> mainHandler.post(r) }

    /** 防止服务销毁后回主线程继续 init */
    @Volatile
    private var destroyed = false

    /** 候选栏与键盘引用；onCreateInputView 之前为 null */
    private var inputView: ImeInputView? = null

    // v0.9.97：英文专项优化（会话/候选/纠错/上下文/持久化）已按用户要求暂时移除，
    // 英文模式仅保留最基础字母直上屏；历史英文专项实现已删除。
    private var auxWarmed = false

    /** 是否中文模式（false = 英文直输模式） */
    private var chineseMode = true

    /** 选区回声跟踪：区分输入法自己提交后的迟到回报与用户真实移动光标 */
    private val selectionEchoTracker = SelectionEchoTracker()

    /** 当前输入框是否敏感（密码等）：关闭学习、联想与上下文提交 */
    private var privateInput = false

    /** v0.9.280：当前输入框是否强制英文直输（密码/邮箱/URI/FORCE_ASCII），锁定中英切换 */
    private var asciiLocked = false

    /** 引擎模式偏好（学习/联想/模糊音/纠错/神经重排开关同步）：实现见 ImePrefsController */

    /** 学习/联想偏好缓存：按键、上屏与候选刷新热路径只读字段，进入输入框时刷新一次，避免每键读 SharedPreferences */
    @Volatile private var cachedLearning = true
    @Volatile private var cachedPrediction = true
    @Volatile private var cachedAutocorrect = true
    @Volatile private var cachedSmartPunct = true
    @Volatile private var cachedPairedPunct = false
    @Volatile private var cachedCornerQuotes = false
    @Volatile private var cachedSpaceConvert = false
    @Volatile private var cachedDoubleSpace = false
    @Volatile private var cachedPhono = true

    /** 当前输入框期望的动作（发送/搜索/完成…）与发送键禁用态：状态归 ImeActionController */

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

    /** 输入法视图当前是否可见：隐藏后不采集、不保留剪贴板监听 */
    private var inputViewVisible = false

    /** 外观/窗口避让子系统（深浅色、面板、毛玻璃子窗口、insets 底部避让）：实现见 ImeAppearanceController */
    private val appearanceController: ImeAppearanceController by lazy {
        ImeAppearanceController(object : ImeAppearanceController.Host {
            override val context: Context get() = this@ImeService
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override val inputView: ImeInputView? get() = this@ImeService.inputView
            override val imeWindow: Window? get() = this@ImeService.window?.window
            override fun refreshCachedPrefs() { this@ImeService.refreshCachedPrefs() }
            override fun setClipboardDarkMode(dark: Boolean) { clipboardController.setDarkMode(dark) }
            override fun mainPost(block: () -> Unit) { mainHandler.post(block) }
            override fun mainPostDelayed(block: () -> Unit, delayMs: Long) { mainHandler.postDelayed(block, delayMs) }
            override fun removeMainCallbacks(runnable: Runnable) { mainHandler.removeCallbacks(runnable) }
            override fun logv(msg: () -> String) { this@ImeService.logv(msg) }
        })
    }
    private val darkTheme: Boolean get() = appearanceController.darkTheme
    private fun syncGlassBlur() = appearanceController.syncGlassBlur()

    /** 偏好开关同步子系统：实现见 ImePrefsController */
    private val prefsController: ImePrefsController by lazy {
        ImePrefsController(object : ImePrefsController.Host {
            override val context: Context get() = this@ImeService
            override val engineReady: Boolean get() = this@ImeService.engineReady
            override val inputSessionToken: Long get() = this@ImeService.inputSessionToken
            override val privateInput: Boolean get() = this@ImeService.privateInput
            override val cachedLearning: Boolean get() = this@ImeService.cachedLearning
            override fun learningAllowed(): Boolean = this@ImeService.learningAllowed()
            override fun predictionAllowed(): Boolean = this@ImeService.predictionAllowed()
            override fun setCachedAutocorrect(value: Boolean) { this@ImeService.cachedAutocorrect = value }
            override fun enginePost(block: () -> Unit) { this@ImeService.enginePost(block) }
            override fun <T> enginePostResult(onMain: (Result<T>) -> Unit, block: () -> T) {
                this@ImeService.enginePostResult(onMain, block)
            }
            override fun refreshCandidateBar() { this@ImeService.refreshCandidateBar() }
            override fun resetCorrectionCache() { correctionController.resetLocal() }
            override fun logv(msg: () -> String) { this@ImeService.logv(msg) }
        })
    }
    /** 输入会话/选区/动作键可用态子系统：实现见 ImeInputSessionController */
    private val inputSessionController: ImeInputSessionController by lazy {
        ImeInputSessionController(object : ImeInputSessionController.Host {
            override val context: Context get() = this@ImeService
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override val inputView: ImeInputView? get() = this@ImeService.inputView
            override val inputConnection: InputConnection? get() = this@ImeService.currentInputConnection
            override val engineReady: Boolean get() = this@ImeService.engineReady
            override val engineStarting: Boolean get() = this@ImeService.engineStarting
            override val contextHistory: StringBuilder get() = this@ImeService.contextHistory
            override val selectionEchoTracker: SelectionEchoTracker get() = this@ImeService.selectionEchoTracker
            override val localPredictor: LocalPredictor get() = this@ImeService.localPredictor
            override val localPredictorInitialized: Boolean get() = this@ImeService.localPredictorInitialized
            override val typedHistoryStore: TypedHistoryStore get() = this@ImeService.typedHistoryStore
            override val typedHistoryInitialized: Boolean get() = this@ImeService.typedHistoryInitialized
            override var privateInput: Boolean get() = this@ImeService.privateInput
                set(value) { this@ImeService.privateInput = value }
            override var inputViewVisible: Boolean get() = this@ImeService.inputViewVisible
                set(value) { this@ImeService.inputViewVisible = value }
            override var chineseMode: Boolean get() = this@ImeService.chineseMode
                set(value) { this@ImeService.chineseMode = value }
            override var asciiLocked: Boolean get() = this@ImeService.asciiLocked
                set(value) { this@ImeService.asciiLocked = value }
            override var composingNow: Boolean get() = this@ImeService.composingNow
                set(value) { this@ImeService.composingNow = value }
            override var currentPreedit: String get() = this@ImeService.currentPreedit
                set(value) { this@ImeService.currentPreedit = value }
            override var lastCommittedToken: String get() = this@ImeService.lastCommittedToken
                set(value) { this@ImeService.lastCommittedToken = value }
            override var actionId: Int get() = this@ImeService.actionId
                set(value) { this@ImeService.actionId = value }
            override var actionNeedsText: Boolean get() = this@ImeService.actionNeedsText
                set(value) { this@ImeService.actionNeedsText = value }
            override var actionCommitPending: Boolean get() = this@ImeService.actionCommitPending
                set(value) { this@ImeService.actionCommitPending = value }
            override var selectInFlight: Boolean get() = this@ImeService.selectInFlight
                set(value) { this@ImeService.selectInFlight = value }
            override var inputSessionToken: Long get() = this@ImeService.inputSessionToken
                set(value) { this@ImeService.inputSessionToken = value }
            override var localWordsByDisplay: Array<String?>? get() = this@ImeService.localWordsByDisplay
                set(value) { this@ImeService.localWordsByDisplay = value }
            override fun refreshCachedPrefs() { this@ImeService.refreshCachedPrefs() }
            override fun applyEditorAction(attribute: EditorInfo?) { this@ImeService.applyEditorAction(attribute) }
            override fun applyLearningMode() { this@ImeService.applyLearningMode() }
            override fun applyFuzzyMode() { this@ImeService.applyFuzzyMode() }
            override fun applyAutocorrectMode() { this@ImeService.applyAutocorrectMode() }
            override fun applyNeuralRerankMode() { this@ImeService.applyNeuralRerankMode() }
            override fun clearPendingKeys(resetOverflow: Boolean) { engineController.clearPendingKeys(resetOverflow) }
            override fun cancelPredictionRefill() { this@ImeService.cancelPredictionRefill() }
            override fun clearAuxState() { this@ImeService.clearAuxState() }
            override fun invalidatePendingAction() { pendingActionToken++ }
            override fun clearCorrectionState() { this@ImeService.clearCorrectionState() }
            override fun clearPresentation() { this@ImeService.clearPresentation() }
            override fun resetSchemeState() { this@ImeService.resetSchemeState() }
            override fun schemeCursorMovedState() { this@ImeService.schemeCursorMovedState() }
            override fun invalidateEngineSnapshots() { this@ImeService.invalidateEngineSnapshots() }
            override fun refreshCandidateBar() { this@ImeService.refreshCandidateBar() }
            override fun scheduleIdleAssistRefresh() { this@ImeService.scheduleIdleAssistRefresh() }
            override fun idleAssistActive(): Boolean = idleAssistController.isActive
            override fun unregisterClipboardListener() { this@ImeService.unregisterClipboardListener() }
            override fun syncClipboardListener() { this@ImeService.syncClipboardListener() }
            override fun clearInlineSuggestions() { this@ImeService.clearInlineSuggestions() }
            override fun refreshNativeDiagnostics() { this@ImeService.refreshNativeDiagnostics() }
            override fun syncTypedHistoryToEngine() { this@ImeService.syncTypedHistoryToEngine() }
            override fun enginePost(block: () -> Unit) { this@ImeService.enginePost(block) }
            override fun postMain(block: () -> Unit) { mainHandler.post(block) }
            override fun postMainDelayed(runnable: Runnable, delayMs: Long) { mainHandler.postDelayed(runnable, delayMs) }
            override fun removeMainCallbacks(runnable: Runnable) { mainHandler.removeCallbacks(runnable) }
            override fun requestHideSelf() { this@ImeService.requestHideSelf(0) }
            override fun suppressStartView(): Boolean = HidePolicy.shouldSuppressStartView()
            override fun ensureBottomPaddingIfIdle() { appearanceController.refreshBottomPaddingIfIdle() }
            override fun syncClipboardFromStore() { this@ImeService.syncClipboardFromStore() }
            override fun captureClipboard() { this@ImeService.captureClipboard() }
            override fun syncNightModeAndApply() { appearanceController.syncNightModeAndApply() }
            override fun applyInputPrefs(view: ImeInputView) {
                view.applyPrefs()
                view.setMaxVisible(Prefs.candMax(this@ImeService))
                view.setCandTextSize(Prefs.candFontSp(this@ImeService))
            }
            override fun startEngineIfNeeded() {
                if (!engineReady && !engineStarting) appearanceController.currentContainer()?.let { scheduleEngineStart(it) }
            }
            override fun sendCursorKey(direction: Int) {
                try {
                    sendDownUpKeyEvents(if (direction < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
                } catch (_: Throwable) {}
            }
            override fun logv(msg: () -> String) { this@ImeService.logv(msg) }
        })
    }
    /** 输入视图创建/首帧守门/窗口兜底子系统：实现见 ImeInputViewController */
    private val inputViewController: ImeInputViewController by lazy {
        ImeInputViewController(object : ImeInputViewController.Host {
            override val context: Context get() = this@ImeService
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override val isFullscreenMode: Boolean get() = this@ImeService.isFullscreenMode
            override val displayHeightPx: Int get() = resources.displayMetrics.heightPixels
            override val density: Float get() = resources.displayMetrics.density
            override val mainExecutor: java.util.concurrent.Executor get() = this@ImeService.mainExecutor
            override val imeWindow: Window? get() = this@ImeService.window?.window
            override var inputView: ImeInputView? get() = this@ImeService.inputView
                set(value) { this@ImeService.inputView = value }
            override fun markStage(stage: String) { CrashJournal.markStage(applicationContext, stage) }
            override fun wireInputView(view: ImeInputView) { this@ImeService.wireInputView(view) }
            override fun bindInputView(view: ImeInputView) { appearanceController.bindInputView(view) }
            override fun resetDecorBindings() { appearanceController.resetDecorBindings() }
            override fun resetClipboardPanel() { clipboardController.resetPanel() }
            override fun clearAuxState() { this@ImeService.clearAuxState() }
            override fun clearInlineSuggestions() { this@ImeService.clearInlineSuggestions() }
            override fun scheduleActionState() { this@ImeService.scheduleActionState() }
            override fun scheduleEngineStart(container: View) { this@ImeService.scheduleEngineStart(container) }
            override fun setContainer(view: View) { appearanceController.setContainer(view) }
            override fun applyAppearance() { appearanceController.applyAppearance() }
            override fun setInputView(view: View) { this@ImeService.inputView = view as ImeInputView }
            override fun diagToastFailure(message: String) { this@ImeService.diagToastFailure(message) }
            override fun openSettings() { this@ImeService.openSettings() }
            override fun fallbackInitError(t: Throwable): String = getString(R.string.fallback_init_error, t.javaClass.simpleName)
            override fun windowHeightAttr(): Int? = this@ImeService.window?.window?.attributes?.height
        })
    }

    /** 生命周期/销毁清理/壳层动作子系统：实现见 ImeLifecycleController */
    private val lifecycleController: ImeLifecycleController by lazy {
        ImeLifecycleController(object : ImeLifecycleController.Host {
            override val context: Context get() = this@ImeService
            override var destroyed: Boolean get() = this@ImeService.destroyed
                set(value) { this@ImeService.destroyed = value }
            override val engineReady: Boolean get() = this@ImeService.engineReady
            override val engineWorker: java.util.concurrent.ThreadPoolExecutor get() = this@ImeService.engineWorker
            override val initWorker: java.util.concurrent.ThreadPoolExecutor get() = this@ImeService.initWorker
            override val correctionWorker: java.util.concurrent.ThreadPoolExecutor get() = this@ImeService.correctionWorker
            override val inputConnection: InputConnection? get() = this@ImeService.currentInputConnection
            override val localPredictorInitialized: Boolean get() = this@ImeService.localPredictorInitialized
            override val typedHistoryInitialized: Boolean get() = this@ImeService.typedHistoryInitialized
            override val localPredictor: LocalPredictor get() = this@ImeService.localPredictor
            override val typedHistoryStore: TypedHistoryStore get() = this@ImeService.typedHistoryStore
            override val imeWindowToken: android.os.IBinder? get() = this@ImeService.window?.window?.decorView?.windowToken
            override val imeWindow: Window? get() = this@ImeService.window?.window
            override val mainHandler: Handler get() = this@ImeService.mainHandler
            override val performanceMetrics: PerformanceMetrics get() = this@ImeService.performanceMetrics
            override var composingNow: Boolean get() = this@ImeService.composingNow
                set(value) { this@ImeService.composingNow = value }
            override var currentPreedit: String get() = this@ImeService.currentPreedit
                set(value) { this@ImeService.currentPreedit = value }
            override var inputView: ImeInputView? get() = this@ImeService.inputView
                set(value) { this@ImeService.inputView = value }
            override fun clearActiveInstance() { if (activeInstance === this@ImeService) activeInstance = null }
            override fun resetCommittedToken() { lastCommittedToken = "" }
            override fun cancelHealthCheck() { inputViewController.cancelHealthCheck() }
            override fun clearPresentation() { this@ImeService.clearPresentation() }
            override fun refreshCandidateBar() { this@ImeService.refreshCandidateBar() }
            override fun refreshNativeDiagnostics() { this@ImeService.refreshNativeDiagnostics() }
            override fun invalidateEngineSnapshots() { this@ImeService.invalidateEngineSnapshots() }
            override fun resetCorrectionLocal() { correctionController.resetLocal() }
            override fun clearCorrectionCache() { correctionController.clearCache() }
            override fun destroyPhonoAssist() { phonoController.destroy() }
            override fun unregisterClipboardListener() { this@ImeService.unregisterClipboardListener() }
            override fun closeClipboard() { this@ImeService.closeClipboard() }
            override fun clipboardOpen(): Boolean = clipboardController.isOpen
            override fun disposeAppearance() { appearanceController.dispose() }
            override fun resetClipboardPanel() { clipboardController.resetPanel() }
            override fun clearMainCallbacks() { mainHandler.removeCallbacksAndMessages(null) }
            override fun enginePost(block: () -> Unit) { this@ImeService.enginePost(block) }
            override fun postMain(block: () -> Unit) { mainHandler.post(block) }
            override fun syncTypedHistoryToEngine() { this@ImeService.syncTypedHistoryToEngine() }
            override fun syncContextPredictionsToEngine() { this@ImeService.syncContextPredictionsToEngine() }
            override fun commitText(text: String) { this@ImeService.commitText(text) }
            override fun requestHideSelf() { this@ImeService.requestHideSelf(0) }
            override fun startSettingsActivity(intent: Intent) { this@ImeService.startActivity(intent) }
            override fun logv(msg: () -> String) { this@ImeService.logv(msg) }
        })
    }
    /** 剪贴板子系统（历史/面板/监听）：实现见 ImeClipboardController，仅在首次使用时创建 */
    private val clipboardController: ImeClipboardController by lazy {
        ImeClipboardController(this, mainHandler, object : ImeClipboardController.Host {
            override val inputView: ImeInputView? get() = this@ImeService.inputView
            override val inputViewVisible: Boolean get() = this@ImeService.inputViewVisible
            override val privateInput: Boolean get() = this@ImeService.privateInput
            override val darkTheme: Boolean get() = this@ImeService.darkTheme
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override val hasInputConnection: Boolean get() = currentInputConnection != null
            override fun clearAuxState() { this@ImeService.clearAuxState() }
            override fun scheduleIdleAssistRefresh() { this@ImeService.scheduleIdleAssistRefresh() }
            override fun syncGlassBlur() { this@ImeService.syncGlassBlur() }
            override fun commitClipboardText(text: String) { this@ImeService.commitClipboardText(text) }
            override fun logClipboardOpened(count: Int) {
                logv { "剪贴板面板打开，共 $count 条" }
            }
        })
    }
    /** 空闲态本地助手（邮箱后缀 / 算式结果）：实现见 ImeIdleAssistController */
    private val idleAssistController: ImeIdleAssistController by lazy {
        ImeIdleAssistController(this, mainHandler, object : ImeIdleAssistController.Host {
            override val inputView: ImeInputView? get() = this@ImeService.inputView
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override val actionCommitPending: Boolean get() = this@ImeService.actionCommitPending
            override val composingNow: Boolean get() = this@ImeService.composingNow
            override val clipboardOpen: Boolean get() = clipboardController.isOpen
            override val privateInput: Boolean get() = this@ImeService.privateInput
            override val chineseMode: Boolean get() = this@ImeService.chineseMode
            override val hasInputConnection: Boolean get() = currentInputConnection != null
            override fun readTextBeforeCursor(maxChars: Int): CharSequence? = this@ImeService.readTextBeforeCursor(maxChars)
            override fun showAuxCandidates(candidates: List<String>) { this@ImeService.showAuxCandidates(candidates) }
            override fun clearPresentation() { this@ImeService.clearPresentation() }
            override fun updateActionEnabled() { this@ImeService.updateActionEnabled() }
            override fun refreshCandidateBar() { this@ImeService.refreshCandidateBar() }
            override fun restoreIdleBar() { this@ImeService.restoreIdleCandidateBar() }
            override fun deleteBeforeCursor(count: Int) { this@ImeService.deleteBeforeCursor(count) }
            override fun trimContextHistory(count: Int) { this@ImeService.trimContextHistory(count) }
            override fun commitText(text: String) { this@ImeService.commitText(text) }
            override fun logAux(msg: String) { logv { msg } }
            override fun refreshAux() { guarded("aux.refresh") { idleAssistController.refresh() } }
        })
    }

    /** 发送键异步动作门控：commitText(原文) 之后、performEditorAction 之前的等待窗口内，旧引擎快照/光标回报不得冲掉预编辑态 */
    /** 拼音纠错子系统（纠错词缓存 / TFLite 提示预计算 / 异步探测）：实现见 ImeCorrectionController */
    private val correctionController: ImeCorrectionController by lazy {
        ImeCorrectionController(object : ImeCorrectionController.Host {
            override val appContext: Context get() = applicationContext
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override val privateInput: Boolean get() = this@ImeService.privateInput
            override val engineAvailable: Boolean get() = NativeBridge.isLoaded && engineReady
            override val cachedAutocorrect: Boolean get() = this@ImeService.cachedAutocorrect
            override val currentPreedit: String get() = this@ImeService.currentPreedit
            override val engineInputGeneration: Long get() = this@ImeService.engineInputGeneration
            override val lastCommittedToken: String get() = this@ImeService.lastCommittedToken
            override fun predictionAllowed(): Boolean = this@ImeService.predictionAllowed()
            override fun enginePost(block: () -> Unit) { this@ImeService.enginePost(block) }
            override fun mainPost(block: () -> Unit) { mainHandler.post(block) }
            override fun submitModelHint(block: () -> Unit) { correctionWorker.execute(block) }
            override fun syncCorrectionWords(preedit: String, words: Array<String>) {
                if (!NativeBridge.isLoaded || !engineReady) return
                enginePost {
                    try { NativeBridge.setCorrectionWords(preedit, words) } catch (t: Throwable) {
                        Log.w(TAG, "同步纠错状态失败", t)
                    }
                }
            }
            override fun refreshCandidateBar() { this@ImeService.refreshCandidateBar() }
            override fun predictLocal(token: String, limit: Int): List<String> = localPredictor.predict(token, limit)
            override fun logWarn(msg: String, t: Throwable) { Log.w(TAG, msg, t) }
        })
    }

    /** PhonoP2C 备选整句候选（arm64 实验路径，纯增量，失败静默降级）：实现见 PhonoAssistController */
    private val phonoController: PhonoAssistController by lazy {
        PhonoAssistController(this, object : PhonoAssistController.Host {
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override val chineseMode: Boolean get() = this@ImeService.chineseMode
            override val privateInput: Boolean get() = this@ImeService.privateInput
            override val inputSessionToken: Long get() = this@ImeService.inputSessionToken
            override fun phonoEnabled(): Boolean = this@ImeService.cachedPhono && !this@ImeService.privateInput
            override fun currentPreeditText(): String = this@ImeService.currentPreedit
            override fun historyContext(): String = contextHistory.toString()
            override fun mainPost(block: () -> Unit) { mainHandler.post(block) }
            override fun mainPostTask(task: Runnable, delayMs: Long) { mainHandler.postDelayed(task, delayMs) }
            override fun removeMainCallbacks(runnable: Runnable) { mainHandler.removeCallbacks(runnable) }
            override fun refreshCandidateBar() { this@ImeService.refreshCandidateBar() }
            override fun logWarn(msg: String, t: Throwable) { Log.w(TAG, msg, t) }
        })
    }

    /** 候选展示子系统（快照解码/展示代次/长句轮询/联想回填/组字态）：实现见 ImePresentationController */
    private val presentationController: ImePresentationController by lazy {
        ImePresentationController(object : ImePresentationController.Host {
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override val chineseMode: Boolean get() = this@ImeService.chineseMode
            override val engineReady: Boolean get() = this@ImeService.engineReady
            override val actionCommitPending: Boolean get() = this@ImeService.actionCommitPending
            override val privateInput: Boolean get() = this@ImeService.privateInput
            override val inputView: ImeInputView? get() = this@ImeService.inputView
            override val inputSessionToken: Long get() = this@ImeService.inputSessionToken
            override val lastCommittedToken: String get() = this@ImeService.lastCommittedToken
            override fun predictionAllowed(): Boolean = this@ImeService.predictionAllowed()
            override fun updateActionEnabled() { this@ImeService.updateActionEnabled() }
            override fun localPredictions(limit: Int): List<String> {
                val token = this@ImeService.lastCommittedToken
                return if (token.isEmpty()) emptyList() else localPredictor.predict(token, limit)
            }
            override fun clearCorrectionState() { this@ImeService.clearCorrectionState() }
            override fun correctionPreeditHash(): Int = correctionController.preedit.hashCode()
            override fun correctionWordsHash(): Int = correctionController.words.hashCode()
            override fun correctionWordsFor(preedit: String) { correctionController.wordsFor(preedit) }
            override fun phonoEnabled(): Boolean = this@ImeService.cachedPhono && !this@ImeService.privateInput
            override fun phonoWordsFor(preedit: String, context: String): List<String> =
                phonoController.wordsFor(preedit, context)
            override fun phonoWordsHashFor(preedit: String, context: String): Int =
                phonoController.versionFor(preedit, context)
            override fun historyContext(): String = contextHistory.toString()
            override fun typedHistoryAllowed(): Boolean = this@ImeService.typedHistoryAllowed()
            override fun typedHistoryLookup(preedit: String): String? = typedHistoryStore.lookup(preedit)
            override fun idleAssistActive(): Boolean = idleAssistController.isActive
            override fun clearAuxState() { this@ImeService.clearAuxState() }
            override fun scheduleIdleAssistRefresh() { this@ImeService.scheduleIdleAssistRefresh() }
            override fun enginePost(block: () -> Unit) { this@ImeService.enginePost(block) }
            override fun submitEngine(block: () -> Unit) { engineWorker.execute(block) }
            override fun mainPost(block: () -> Unit) { mainHandler.post(block) }
            override fun mainPostDelayed(block: () -> Unit, delayMs: Long) { mainHandler.postDelayed(block, delayMs) }
            override fun mainPostTask(task: Runnable, delayMs: Long) { mainHandler.postDelayed(task, delayMs) }
            override fun removeMainCallbacks(runnable: Runnable) { mainHandler.removeCallbacks(runnable) }
            override fun recordDecode(ms: Double) { performanceMetrics.recordDecode(ms) }
            override fun recordKeyLatency(ms: Double) { performanceMetrics.recordKeyLatency(ms) }
            override fun logWarn(msg: String, t: Throwable) { Log.w(TAG, msg, t) }
        })
    }
    // 展示状态薄委托：控制器持有真实状态，服务保留同名属性以兼容既有调用点
    private var engineInputGeneration: Long
        get() = presentationController.engineInputGeneration
        set(value) { presentationController.engineInputGeneration = value }
    /**
     * 当前是否处于引擎组字中：由每次快照的 composing 字段同步维护，
     * 让空格/退格/标点/动作键/Shift 判断不再额外发 isComposing JNI 往返（Rust 侧还会多一次 display_snapshot）。
     */
    private var composingNow: Boolean
        get() = presentationController.composingNow
        set(value) { presentationController.composingNow = value }
    /** 当前组字的拼音（applySnapshot 同步），选候选上屏时用来记住「拼音→已打过的字」 */
    private var currentPreedit: String
        get() = presentationController.currentPreedit
        set(value) { presentationController.currentPreedit = value }
    private var displayMap: IntArray?
        get() = presentationController.displayMap
        set(value) { presentationController.displayMap = value }
    private var localWordsByDisplay: Array<String?>?
        get() = presentationController.localWordsByDisplay
        set(value) { presentationController.localWordsByDisplay = value }

    /** 文本编辑与上下文子系统（上屏/退格/成对标点/本地记忆/重排同步）：实现见 ImeTextController */
    private val textController: ImeTextController by lazy {
        ImeTextController(object : ImeTextController.Host {
            override val context: Context get() = this@ImeService
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override val privateInput: Boolean get() = this@ImeService.privateInput
            override val cachedLearning: Boolean get() = this@ImeService.cachedLearning
            override val chineseMode: Boolean get() = this@ImeService.chineseMode
            override val engineReady: Boolean get() = this@ImeService.engineReady
            override val inputSessionToken: Long get() = this@ImeService.inputSessionToken
            override val actionNeedsText: Boolean get() = this@ImeService.actionNeedsText
            override val inputConnection: InputConnection? get() = this@ImeService.currentInputConnection
            override var lastSelStart: Int get() = this@ImeService.lastSelStart
                set(value) { this@ImeService.lastSelStart = value }
            override var composingNow: Boolean get() = this@ImeService.composingNow
                set(value) { this@ImeService.composingNow = value }
            override var currentPreedit: String get() = this@ImeService.currentPreedit
                set(value) { this@ImeService.currentPreedit = value }
            override fun predictionAllowed(): Boolean = this@ImeService.predictionAllowed()
            override fun expectCursorAfterCommit(cursor: Int, committedLength: Int) {
                selectionEchoTracker.expectCursorAfterCommit(cursor, preeditLength = 0, committedLength = committedLength)
            }
            override fun scheduleActionState() { this@ImeService.scheduleActionState() }
            override fun scheduleIdleAssistRefresh() { this@ImeService.scheduleIdleAssistRefresh() }
            override fun clearAuxState() { this@ImeService.clearAuxState() }
            override fun resetSchemeState() { this@ImeService.resetSchemeState() }
            override fun restoreIdleCandidateBar() { this@ImeService.restoreIdleCandidateBar() }
            override fun invalidateEngineSnapshots() { this@ImeService.invalidateEngineSnapshots() }
            override fun schemeExternalCommit() { schemeController.schemeExternalCommit() }
            override fun sendDeleteKeyEvent() { sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) }
            override fun enginePost(block: () -> Unit) { this@ImeService.enginePost(block) }
            override fun logv(msg: () -> String) { this@ImeService.logv(msg) }
        })
    }
    /** 文本上下文与本地记忆薄委托：控制器持有真实状态，服务保留同名属性以兼容既有调用点 */
    /** 辅助文本上屏/字母入队/编辑器动作子系统：实现见 ImeAuxTextController */
    private val auxTextController: ImeAuxTextController by lazy {
        ImeAuxTextController(object : ImeAuxTextController.Host {
            override val chineseMode: Boolean get() = this@ImeService.chineseMode
            override var composingNow: Boolean get() = this@ImeService.composingNow
                set(value) { this@ImeService.composingNow = value }
            override var currentPreedit: String get() = this@ImeService.currentPreedit
                set(value) { this@ImeService.currentPreedit = value }
            override val inputSessionToken: Long get() = this@ImeService.inputSessionToken
            override val inputView: ImeInputView? get() = this@ImeService.inputView
            override fun pushSnapshotAsync(key: String) { this@ImeService.pushSnapshotAsync(key) }
            override fun engineIndex(display: Int): Int = this@ImeService.engineIndex(display)
            override fun invalidateEngineSnapshots() { this@ImeService.invalidateEngineSnapshots() }
            override fun enginePost(block: () -> Unit) { this@ImeService.enginePost(block) }
            override fun <T> enginePostResult(onMain: (Result<T>) -> Unit, block: () -> T) {
                this@ImeService.enginePostResult(onMain, block)
            }
            override fun rememberTyped(preedit: String, text: String) { this@ImeService.rememberTyped(preedit, text) }
            override fun commitText(text: String, fromScheme: Boolean) { this@ImeService.commitText(text, fromScheme) }
            override fun applySnapshot(s: Array<String>, offset: Int) { this@ImeService.applySnapshot(s, offset) }
            override fun clearPresentation() { this@ImeService.clearPresentation() }
            override fun updateActionEnabled() { this@ImeService.updateActionEnabled() }
            override fun appendPairedClosing(closing: String, session: Long) {
                this@ImeService.appendPairedClosing(closing, session)
            }
            override fun scheduleActionState() { this@ImeService.scheduleActionState() }
            override fun setMultiline(value: Boolean) { this@ImeService.multiline = value }
            override fun setActionId(value: Int) { this@ImeService.actionId = value }
            override fun setActionNeedsText(value: Boolean) { this@ImeService.actionNeedsText = value }
            override fun actionLabel(action: Int): String = this@ImeService.resolveActionLabel(action)
            override fun logWarn(message: String, t: Throwable) { Log.w(TAG, message, t) }
        })
    }
    private val contextHistory: StringBuilder get() = textController.contextHistory
    private var lastCommittedToken: String
        get() = textController.lastCommittedToken
        set(value) { textController.lastCommittedToken = value }
    private val localPredictor: LocalPredictor get() = textController.localPredictor
    private val localPredictorInitialized: Boolean get() = textController.localPredictorInitialized
    private val typedHistoryStore: TypedHistoryStore get() = textController.typedHistoryStore
    private val typedHistoryInitialized: Boolean get() = textController.typedHistoryInitialized

    /** 语言切换/动作键/候选选择子系统（动作门控/异步选词/会话结果丢弃）：实现见 ImeActionController */
    private val actionController: ImeActionController by lazy {
        ImeActionController(object : ImeActionController.Host {
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override var chineseMode: Boolean get() = this@ImeService.chineseMode
                set(value) { this@ImeService.chineseMode = value }
            override val asciiLocked: Boolean get() = this@ImeService.asciiLocked
            override var composingNow: Boolean get() = this@ImeService.composingNow
                set(value) { this@ImeService.composingNow = value }
            override var currentPreedit: String get() = this@ImeService.currentPreedit
                set(value) { this@ImeService.currentPreedit = value }
            override var lastCommittedToken: String get() = this@ImeService.lastCommittedToken
                set(value) { this@ImeService.lastCommittedToken = value }
            override var lastSelStart: Int get() = this@ImeService.lastSelStart
                set(value) { this@ImeService.lastSelStart = value }
            override val engineReady: Boolean get() = this@ImeService.engineReady
            override val inputSessionToken: Long get() = this@ImeService.inputSessionToken
            override val inputConnection: InputConnection? get() = this@ImeService.currentInputConnection
            override val inputView: ImeInputView? get() = this@ImeService.inputView
            override val contextHistory: StringBuilder get() = this@ImeService.contextHistory
            override fun predictionAllowed(): Boolean = this@ImeService.predictionAllowed()
            override fun effectivePreedit(): String = this@ImeService.effectivePreedit()
            override fun hasInputText(): Boolean = this@ImeService.hasInputText()
            override fun resetSchemeState() { this@ImeService.resetSchemeState() }
            override fun clearAuxState() { this@ImeService.clearAuxState() }
            override fun restoreIdleCandidateBar() { this@ImeService.restoreIdleCandidateBar() }
            override fun clearPresentation() { this@ImeService.clearPresentation() }
            override fun invalidateSnapshots() { presentationController.invalidateSnapshots() }
            override fun invalidateEngineSnapshots() { this@ImeService.invalidateEngineSnapshots() }
            override fun refreshCandidateBar() { this@ImeService.refreshCandidateBar() }
            override fun showLocalPredictions() { this@ImeService.showLocalPredictions() }
            override fun updateActionEnabled() { this@ImeService.updateActionEnabled() }
            override fun scheduleActionState() { this@ImeService.scheduleActionState() }
            override fun updateAutoCaps() { this@ImeService.updateAutoCaps() }
            override fun applySnapshot(s: Array<String>, offset: Int) { this@ImeService.applySnapshot(s, offset) }
            override fun engineIndex(display: Int): Int = this@ImeService.engineIndex(display)
            override fun localWordAt(display: Int): String? = this@ImeService.localWordAt(display)
            override fun commitText(text: String, fromScheme: Boolean) { this@ImeService.commitText(text, fromScheme) }
            override fun rememberTyped(preedit: String, text: String) { this@ImeService.rememberTyped(preedit, text) }
            override fun selectIdleAssist(index: Int): Boolean = idleAssistController.select(index)
            override fun closeClipboardIfOpen() { if (clipboardController.isOpen) closeClipboard() }
            override fun cancelIdleAssistRefresh() { idleAssistController.cancelRefresh() }
            override fun isIdleAssistActive(): Boolean = idleAssistController.isActive
            override fun enginePost(block: () -> Unit) { this@ImeService.enginePost(block) }
            override fun <T> enginePostResult(onMain: (Result<T>) -> Unit, block: () -> T) {
                this@ImeService.enginePostResult(onMain, block)
            }
            override fun mainPost(block: () -> Unit) { mainHandler.post(block) }
            override fun postDelayed(delayMs: Long, block: () -> Unit) { mainHandler.postDelayed(block, delayMs) }
            override fun logv(msg: () -> String) { this@ImeService.logv(msg) }
        })
    }
    private var actionId: Int
        get() = actionController.actionId
        set(value) { actionController.actionId = value }
    private var actionNeedsText: Boolean
        get() = actionController.actionNeedsText
        set(value) { actionController.actionNeedsText = value }
    private var actionCommitPending: Boolean
        get() = actionController.actionCommitPending
        set(value) { actionController.actionCommitPending = value }
    private var pendingActionToken: Int
        get() = actionController.pendingActionToken
        set(value) { actionController.pendingActionToken = value }
    private var selectInFlight: Boolean
        get() = actionController.selectInFlight
        set(value) { actionController.selectInFlight = value }

    /** 按键方案子系统（schemeKey 上下文收集/命令脚本执行/方案 JNI 入口）：实现见 ImeSchemeController */
    private val schemeController: ImeSchemeController by lazy {
        ImeSchemeController(object : ImeSchemeController.Host {
            override val chineseMode: Boolean get() = this@ImeService.chineseMode
            override var composingNow: Boolean get() = this@ImeService.composingNow
                set(value) { this@ImeService.composingNow = value }
            override var currentPreedit: String get() = this@ImeService.currentPreedit
                set(value) { this@ImeService.currentPreedit = value }
            override val cachedSmartPunct: Boolean get() = this@ImeService.cachedSmartPunct
            override val cachedPairedPunct: Boolean get() = this@ImeService.cachedPairedPunct
            override val cachedCornerQuotes: Boolean get() = this@ImeService.cachedCornerQuotes
            override val cachedSpaceConvert: Boolean get() = this@ImeService.cachedSpaceConvert
            override val cachedDoubleSpace: Boolean get() = this@ImeService.cachedDoubleSpace
            override val engineReady: Boolean get() = this@ImeService.engineReady
            override val inputSessionToken: Long get() = this@ImeService.inputSessionToken
            override val inputView: ImeInputView? get() = this@ImeService.inputView
            override fun readTextBeforeCursor(maxChars: Int): CharSequence? = this@ImeService.readTextBeforeCursor(maxChars)
            override fun readTextAfterCursor(maxChars: Int): CharSequence? = this@ImeService.readTextAfterCursor(maxChars)
            override fun toggleLanguage() { this@ImeService.toggleLanguage() }
            override fun performActionKey() { this@ImeService.performActionKey() }
            override fun clearPreKeyState() {
                clearInlineSuggestions()
                this@ImeService.clearAuxState()
            }
            override fun closeClipboardIfOpen() { if (clipboardController.isOpen) closeClipboard() }
            override fun handleNotReadyKey(key: String) {
                if (NativeBridge.isLoaded) {
                    when (engineController.queuePendingKey(key)) {
                        ImeEngineController.KeyQueueResult.QUEUED ->
                            logv { "引擎启动中，按键入队 len=${key.length} queue=${engineController.pendingCount}" }
                        ImeEngineController.KeyQueueResult.OVERFLOW ->
                            diagToastFailure("键盘初始化较慢，暂存按键已满，请稍候再输入")
                        ImeEngineController.KeyQueueResult.IGNORED -> logv { "引擎未就绪，忽略按键 len=${key.length}" }
                    }
                } else {
                    logv { "引擎未就绪，忽略按键 len=${key.length}" }
                }
            }
            override fun recordSchemeJni(ms: Double) { performanceMetrics.recordSchemeJni(ms) }
            override fun clearCorrectionState() { this@ImeService.clearCorrectionState() }
            override fun pushSnapshotAsync(key: String) { this@ImeService.pushSnapshotAsync(key) }
            override fun selectCandidate(displayIndex: Int) { this@ImeService.selectCandidate(displayIndex) }
            override fun commitText(text: String, fromScheme: Boolean) {
                this@ImeService.commitText(text, fromScheme)
            }
            override fun pushLetter(c: Char) { this@ImeService.pushLetter(c) }
            override fun commitAuxiliaryText(text: String, pairedClosing: String?) {
                this@ImeService.commitAuxiliaryText(text, pairedClosing)
            }
            override fun replaceBeforeForScheme(text: String, fallback: String, expected: Char?) {
                this@ImeService.replaceBeforeForScheme(text, fallback, expected)
            }
            override fun deleteBackward() { this@ImeService.deleteBackward() }
            override fun stepOverPairedClosing(closing: String): Boolean =
                this@ImeService.stepOverPairedClosing(closing)
            override fun dismissPrediction() {
                inputView?.dismissPrediction()
                lastCommittedToken = ""
            }
            override fun logv(msg: () -> String) { this@ImeService.logv(msg) }
        })
    }

    /** 引擎生命周期与执行器子系统（启动单飞/初始化/冷启动按键暂存/学习库维护）：实现见 ImeEngineController */
    private val engineController: ImeEngineController by lazy {
        ImeEngineController(object : ImeEngineController.Host {
            override val context: Context get() = applicationContext
            override val destroyed: Boolean get() = this@ImeService.destroyed
            override val privateInput: Boolean get() = this@ImeService.privateInput
            override val initWorker: java.util.concurrent.ThreadPoolExecutor get() = this@ImeService.initWorker
            override fun learningAllowed(): Boolean = this@ImeService.learningAllowed()
            override fun prefsSnapshot(): ImeEngineController.InitPrefs = ImeEngineController.InitPrefs(
                learning = learningAllowed(),
                neuralRerank = Prefs.neuralRerankEnabled(this@ImeService),
                fuzzy = Prefs.fuzzyPinyinEnabled(this@ImeService),
                autocorrect = Prefs.autocorrectEnabled(this@ImeService),
            )
            override fun onEngineInitSucceeded(prefs: ImeEngineController.InitPrefs) {
                prefsController.onEngineInit(prefs)
                applyLearningMode()
                applyFuzzyMode()
                syncContextPredictionsToEngine()
                syncTypedHistoryToEngine()
                refreshCandidateBar()
                updateAutoCaps()
            }
            override fun warmAuxiliaryDecoders() { this@ImeService.warmAuxiliaryDecoders() }
            override fun refreshNativeDiagnostics() { this@ImeService.refreshNativeDiagnostics() }
            override fun markStage(stage: String) { CrashJournal.markStage(applicationContext, stage) }
            override fun dispatchKey(key: String) { this@ImeService.onKey(key) }
            override fun mainPost(block: () -> Unit) { mainHandler.post(block) }
            override fun mainPostTask(task: Runnable, delayMs: Long) { mainHandler.postDelayed(task, delayMs) }
            override fun removeMainCallbacks(runnable: Runnable) { mainHandler.removeCallbacks(runnable) }
            override fun logv(msg: () -> String) { this@ImeService.logv(msg) }
        })
    }
    private val engineReady: Boolean get() = engineController.engineReady
    private val engineStarting: Boolean get() = engineController.engineStarting
    private val engineWorker: java.util.concurrent.ThreadPoolExecutor get() = engineController.engineWorker

    /** 当前输入会话代次：切换输入框/结束时递增，异步选词/标点回主线程时据此放弃旧会话结果 */
    private var inputSessionToken = 0L

    /** 内联自动填充建议的响应代次：新一轮响应/开始输入后丢弃旧 inflate 回调 */

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        appearanceController.registerPrefsReceiver()
        CrashJournal.markStage(applicationContext, "ImeService.onCreate")
        if (Prefs.consumeVersionToast(this, appVersionCode())) diagToast("已启动，请点输入框试键盘")
        refreshCachedPrefs()
        logv { "onCreate" }
        // 剪贴板历史：JSON 读取/解析放后台，主线程只接收结果；加载完成前不 capture，避免空列表覆盖旧历史
        clipboardController.loadAsync(initWorker)
        syncClipboardListener()

        if (!NativeBridge.isLoaded) Log.w(TAG, "native 未加载，稍后重试")
        // 会话建立推迟到输入视图首帧之后（scheduleEngineStart），onCreate 不再做词典检查/建会话，
        // 避免键盘弹出首帧被 Session::new 或首次词典解压阻塞。
    }

    /** 首帧后调度引擎启动（500ms 兜底）；实现见 ImeEngineController */
    private fun scheduleEngineStart(container: View) = engineController.scheduleEngineStart(container)

    private fun <T> enginePostResult(onMain: (Result<T>) -> Unit, block: () -> T) = engineController.enginePostResult(onMain, block)

    private fun enginePost(block: () -> Unit) = engineController.enginePost(block)

    /** 仅作废尚未回主线程的旧 UI 快照展示；实现见 ImePresentationController */
    private fun invalidateEngineSnapshots() = presentationController.invalidateSnapshots()

    /** 按键热路径异步解码；实现见 ImePresentationController */
    private fun pushSnapshotAsync(key: String) = presentationController.pushSnapshotAsync(key)

    private fun attachFrameMetrics() = lifecycleController.attachFrameMetrics()
    private fun detachFrameMetrics() = lifecycleController.detachFrameMetrics()

    /**
     * 后台预热轻量辅助组件（本地联想 LocalPredictor 与已上屏记忆 TypedHistoryStore）；
     * ONNX Runtime 会话与旧英文神经校对组件早已移除，TFLite 纠错模型仍按需懒加载。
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

    private fun applyLearningMode() = prefsController.applyLearningMode()
    private fun applyFuzzyMode() = prefsController.applyFuzzyMode()
    private fun applyAutocorrectMode() = prefsController.applyAutocorrectMode()
    private fun applyNeuralRerankMode() = prefsController.applyNeuralRerankMode()

    /** 进入输入框/视图显示时刷新偏好缓存；热路径（按键、上屏、候选刷新）只读缓存字段 */
    private fun refreshCachedPrefs() {
        cachedLearning = Prefs.learningEnabled(this)
        cachedPrediction = Prefs.predictionEnabled(this)
        cachedAutocorrect = Prefs.autocorrectEnabled(this)
        cachedSmartPunct = Prefs.smartPunctuationEnabled(this)
        cachedPairedPunct = Prefs.pairedPunctuationEnabled(this)
        cachedCornerQuotes = Prefs.cornerQuotesEnabled(this)
        cachedSpaceConvert = Prefs.spaceConvertEnabled(this)
        cachedDoubleSpace = Prefs.doubleSpacePeriodEnabled(this)
        cachedPhono = Prefs.phonoAssistEnabled(this)
    }

    /** 当前是否允许学习：非敏感输入框 + 设置页未关闭「自动学习」 */
    private fun learningAllowed(): Boolean = !privateInput && cachedLearning

    /** 当前是否允许联想：中文模式 + 非敏感输入框 + 设置未关闭 */
    private fun predictionAllowed(): Boolean = chineseMode && !privateInput && cachedPrediction

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        inputSessionController.onStartInput(attribute, restarting)
    }

    override fun onFinishInput() {
        super.onFinishInput()
        inputSessionController.onFinishInput()
    }

    // ---------- Android 11+ 内联自动填充建议（实现见 ImeInputViewController） ----------

    @Suppress("NewApi")
    override fun onCreateInlineSuggestionsRequest(extras: Bundle): InlineSuggestionsRequest? =
        inputViewController.createInlineSuggestionsRequest()

    @Suppress("NewApi")
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean =
        inputViewController.onInlineSuggestionsResponse(response)

    /** 清空内联建议并作废尚未完成的膨胀回调 */
    private fun clearInlineSuggestions() = inputViewController.clearInlineSuggestions()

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
        inputViewController.forceBottomWrap(win, "onConfigureWindow.forceWrap")
    }

    /** 把输入法窗口从误设的全屏高度纠正回底部 WRAP_CONTENT（仅属性异常时触发）。 */
    private fun enforceBottomWrapWindow(note: String) = inputViewController.enforceBottomWrapWindow(note)

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        inputSessionController.onStartInputView(info)
    }

    private var lastSelStart: Int
        get() = inputSessionController.lastSelStart
        set(value) { inputSessionController.lastSelStart = value }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int,
        newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        inputSessionController.onUpdateSelection(newSelStart, newSelEnd, candidatesStart, candidatesEnd)
    }

    private fun updateAutoCaps() = inputSessionController.updateAutoCaps()
    private fun scheduleActionState() = inputSessionController.scheduleActionState()
    private fun hasInputText(): Boolean = inputSessionController.hasInputText()
    private fun updateActionEnabled() = inputSessionController.updateActionEnabled()
    private fun effectivePreedit(): String = inputSessionController.effectivePreedit()
    private fun cancelPendingAction() = inputSessionController.cancelPendingAction()
    private fun moveCursor(dir: Int) = inputSessionController.moveCursor(dir)

    /** 系统请求输入视图时创建键盘表面（原生自绘，首帧异常自动兜底）：实现见 ImeInputViewController */
    override fun onCreateInputView(): View = inputViewController.onCreateInputView()

    /** 把 ImeService 的按键/候选/工具栏回调统一接到任意输入视图上（原生与兜底键盘共用）。 */
    private fun wireInputView(input: ImeInputView) {
        // 触摸/候选回调全部经过 guarded：任何一个按键路径的意外异常都只记现场，
        // 绝不让它冒泡到主线程消息循环把整个输入法进程打死（用户感知就是「键盘突然消失」）。
        input.onKeyListener = { key -> guarded("input.onKey") { onKey(key) } }
        input.onLongPressListener = { guarded("input.onLongPress") { openSettings() } }
        input.onCursorMoveListener = { dir -> guarded("input.onCursorMove") { moveCursor(dir) } }
        input.onSelectListener = { index -> guarded("input.onSelect") { onSelect(index) } }
        // 独立回调一一对应：设置/剪贴板绝不调用 requestHideSelf；只有隐藏按钮进入 hideKeyboard()
        input.onSettingsClick = { guarded("input.onSettingsClick") { openSettings() } }
        input.onClipboardClick = { guarded("input.onClipboardClick") { toggleClipboard() } }
        input.onHideClick = { guarded("input.onHideClick") { hideKeyboard() } }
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

    /** 系统深浅色切换时实时刷新（键盘正在显示也能立即换肤） */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转/进入全屏时系统可能重新布局 IME 窗口，延迟一帧纠正
        mainHandler.post { enforceBottomWrapWindow("onConfigurationChanged") }
        if (appearanceController.onConfigurationChanged(newConfig)) inputView?.invalidate()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        inputViewVisible = true
        syncClipboardListener()
        // 兜底纠正：窗口刚显示时再确认一次不是 MATCH_PARENT 全屏高度
        enforceBottomWrapWindow("onWindowShown")
        // 每次呼出键盘都重读透明度/模糊并刷新面板（跨进程设置改动即时生效，无需重开键盘）
        refreshCachedPrefs()
        appearanceController.applyAppearance()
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
        appearanceController.scheduleGlassSync(60L)
    }

    override fun onWindowHidden() {
        inputViewVisible = false
        unregisterClipboardListener()
        inputViewController.cancelHealthCheck()
        detachFrameMetrics()
        GlassPerfBridge.reset()
        appearanceController.cancelGlassSync()
        inputSessionController.cancelPendingChecks()
        inputView?.setWindowVisible(false)
        inputView?.cancelPendingInput()
        // 键盘隐藏说明用户已离开当前输入态：丢弃尚未回放的冷启动按键，避免下次弹出时突然插入旧字符
        engineController.clearPendingKeys()
        // 键盘隐藏只停异步重排任务，保留已加载模型暖缓存（UI_HIDDEN 不是内存压力）
        cancelPredictionRefill()
        clearPresentation()
        if (localPredictorInitialized) localPredictor.flush()
        if (typedHistoryInitialized) typedHistoryStore.flush()
        clearInlineSuggestions()
        closeClipboard()
        engineController.maybePruneLearning()
        appearanceController.onWindowHidden()
        super.onWindowHidden()
    }

    /** KeyboardView 的按键回调入口：所有按键都在主线程，与 native 调用同线程（实现见 ImeSchemeController） */
    private fun onKey(key: String) = schemeController.onKey(key)

    private fun replaceBeforeForScheme(text: String, fallback: String, expected: Char?) =
        textController.replaceBeforeForScheme(text, fallback, expected)

    /** 重置 Rust 输入方案状态机（输入框切换/语言切换/完成输入），并绑定当前输入会话。 */
    private fun resetSchemeState() = schemeController.resetSchemeState()

    /** 光标真实移动：清空空格转换/重复标点/成对栈（带会话校验，旧会话回调不生效）。 */
    private fun schemeCursorMovedState() = schemeController.schemeCursorMovedState()

    /** 字母入队（实现见 ImeAuxTextController） */
    private fun pushLetter(c: Char) = auxTextController.pushLetter(c)

    /** 组字中上屏标点/数字/符号：先收拢组字（实现见 ImeAuxTextController） */
    private fun commitAuxiliaryText(text: String, pairedClosing: String? = null) = auxTextController.commitAuxiliaryText(text, pairedClosing)

    private fun appendPairedClosing(closing: String, session: Long) =
        textController.appendPairedClosing(closing, session)

    private fun stepOverPairedClosing(closing: String): Boolean =
        textController.stepOverPairedClosing(closing)

    private fun readTextBeforeCursor(maxChars: Int): CharSequence? =
        textController.readTextBeforeCursor(maxChars)

    private fun readTextAfterCursor(maxChars: Int): CharSequence? =
        textController.readTextAfterCursor(maxChars)

    /** 中/英切换：切换时丢弃未完成的拼音，避免中文拼音串带进英文模式 */
    private fun toggleLanguage() = actionController.toggleLanguage()

    /** 动作键：先按策略上屏未完成预编辑，再执行编辑器动作（实现见 ImeActionController） */
    private fun performActionKey() = actionController.performActionKey()

    /** 从 EditorInfo 取动作并同步到键盘右下角按钮（实现见 ImeAuxTextController） */
    private fun applyEditorAction(attribute: EditorInfo?) = auxTextController.applyEditorAction(attribute)

    /** 动作 id → 按钮文案 */
    private fun resolveActionLabel(action: Int): String = when (action) {
        EditorInfo.IME_NULL -> getString(R.string.action_enter)
        EditorInfo.IME_ACTION_SEND -> getString(R.string.action_send)
        EditorInfo.IME_ACTION_SEARCH -> getString(R.string.action_search)
        EditorInfo.IME_ACTION_GO -> getString(R.string.action_go)
        EditorInfo.IME_ACTION_NEXT -> getString(R.string.action_next)
        EditorInfo.IME_ACTION_PREVIOUS -> getString(R.string.action_previous)
        else -> getString(R.string.action_done)
    }

    /** CandidateBar 的点击回调：选中第 index 个候选并上屏（实现见 ImeActionController） */
    private fun onSelect(index: Int) = actionController.onSelect(index)

    /** 异步取出 select 结果与选后快照（实现见 ImeActionController） */
    private fun selectCandidate(displayIndex: Int) = actionController.selectCandidate(displayIndex)

    /** 纯本地联想展示：无引擎快照时直接按最近上屏词给出学习到的下一词 */
    // ---------- 候选展示（薄委托，状态与轮询/回填实现见 ImePresentationController） ----------

    private fun refreshCandidateBar() = presentationController.refreshCandidateBar()

    private fun clearPresentation() = presentationController.clearPresentation()

    private fun showLocalPredictions() = presentationController.showLocalPredictions()

    private fun cancelPredictionRefill() = presentationController.cancelPredictionRefill()

    private fun applySnapshot(s: Array<String>, offset: Int = 0) = presentationController.applySnapshot(s, offset)

    private fun engineIndex(display: Int): Int = presentationController.engineIndex(display)

    private fun localWordAt(display: Int): String? = presentationController.localWordAt(display)

    private fun typedHistoryAllowed(): Boolean = textController.typedHistoryAllowed()

    private fun rememberTyped(preedit: String, text: String) =
        textController.rememberTyped(preedit, text)

    /** 清空纠错探测缓存；若此前给引擎同步过纠错词，同步清空 native 侧。 */
    private fun clearCorrectionState() = correctionController.clear()

    private fun syncContextPredictionsToEngine() = textController.syncContextPredictionsToEngine()

    private fun syncTypedHistoryToEngine() = textController.syncTypedHistoryToEngine()

    private fun commitText(text: String, fromScheme: Boolean = false) =
        textController.commitText(text, fromScheme)

    private fun appendContextHistoryText(text: String) =
        textController.appendContextHistoryText(text)

    private fun syncRescoringContextToEngine() = textController.syncRescoringContextToEngine()

    private fun deleteBackward() = textController.deleteBackward()

    // ---------- 空闲态本地助手（薄委托，实现见 ImeIdleAssistController） ----------

    private fun clearAuxState() = idleAssistController.clear()

    private fun scheduleIdleAssistRefresh() = idleAssistController.scheduleRefresh()

    private fun showAuxCandidates(candidates: List<String>) {
        displayMap = null
        localWordsByDisplay = null
        currentPreedit = ""
        clearPresentation()
        inputView?.setState("", candidates, false)
        updateActionEnabled()
    }

    private fun deleteBeforeCursor(count: Int) {
        if (count <= 0) return
        try { currentInputConnection?.deleteSurroundingText(count, 0) } catch (_: Throwable) {}
    }

    private fun restoreIdleCandidateBar() {
        if (chineseMode) {
            refreshCandidateBar()
        } else {
            inputView?.setState("", emptyList(), false)
            updateActionEnabled()
        }
    }

    private fun trimContextHistory(count: Int) = textController.trimContextHistory(count)

    private fun quickDeleteBeforeCursor() = textController.quickDeleteBeforeCursor()

    private fun scheduleRescoringContext(ctx: String) = textController.scheduleRescoringContext(ctx)

    // ---------- 剪贴板（薄委托，状态与面板管理见 ImeClipboardController） ----------

    private fun captureClipboard() = clipboardController.capture()

    private fun syncClipboardFromStore() = clipboardController.syncFromStore()

    private fun refreshClipboardPanel() = clipboardController.refreshPanel()

    private fun toggleClipboard() = clipboardController.toggle()

    private fun closeClipboard() = clipboardController.close()

    private fun syncClipboardListener() = clipboardController.syncListener()

    private fun unregisterClipboardListener() = clipboardController.unregisterListener()

    private fun commitClipboardText(text: String) = lifecycleController.commitClipboardText(text)
    private fun hideKeyboard() = lifecycleController.hideKeyboard()
    private fun openSettings() = lifecycleController.openSettings()

    /**
     * 在引擎线程采集 native 统计（只含计数器，不含输入内容），写入进程内快照供设置页诊断 ZIP 使用。
     * 绝不在主线程调用 native 统计，避免触碰 thread_local 引擎状态。
     */
    private fun refreshNativeDiagnostics() {
        if (!NativeBridge.isLoaded) return
        try {
            NativeRuntimeStats.update(NativeBridge.diagnosticStats())
        } catch (t: Throwable) {
            Log.w(TAG, "采集 native 诊断统计失败", t)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        lifecycleController.onTrimMemory(level)
    }

    enum class LearningResetDispatch { ACCEPTED, SERVICE_NOT_READY, NO_SERVICE }

    override fun onDestroy() {
        destroyed = true
        lifecycleController.onDestroy()
        super.onDestroy()
        logv { "onDestroy" }
    }

    companion object {
        private const val TAG = "milanime"
        const val ACTION_GLASS_PREFS_CHANGED = "com.milanime.ACTION_GLASS_PREFS_CHANGED"
        /** 同进程内当前存活的输入法服务实例；设置页重置学习数据只允许路由到它的引擎线程。 */
        @Volatile
        private var activeInstance: ImeService? = null

        /**
         * 设置页请求重置学习数据。返回 ACCEPTED 表示已投递到服务引擎线程（结果经回调返回）；
         * NO_SERVICE 表示服务未存活，可由调用方在独立后台线程 init→reset→shutdown。
         */
        fun requestLearningReset(onResult: (Boolean) -> Unit): LearningResetDispatch {
            val svc = activeInstance ?: return LearningResetDispatch.NO_SERVICE
            return if (svc.lifecycleController.queueLearningReset(onResult)) LearningResetDispatch.ACCEPTED
            else LearningResetDispatch.SERVICE_NOT_READY
        }

        /** 设置页清掉隐藏词并递增版本后调用，让服务内存缓存与 native 侧同步失效。 */
        fun notifyLearningReset() {
            activeInstance?.lifecycleController?.applyExternalLearningReset()
        }

        /** 不透明面板底色 */

        /** 透明玻璃（模糊生效时）：面板只压一层很淡的暗 */
        private val COLOR_PANEL_CLEAR = 0x33000000
        private val COLOR_HAIR_GLASS = 0x33FFFFFF

        /** 键盘抬高：在导航栏避让之外，再给底部留出的空隙（dp），等同系统的「键盘抬高」 */

        /** 26 个小写字母键的编码字符串缓存：按键热路径不再为每个字母新建 String */
        private const val VERBOSE = false

        /** 玻璃面板的上圆角（dp），做出悬浮玻璃板的观感 */
        private const val COLOR_PANEL_GLASS = 0xFFF5F5F5.toInt()

    }
}