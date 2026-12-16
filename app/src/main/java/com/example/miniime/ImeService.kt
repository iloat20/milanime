package com.example.miniime

import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import java.util.concurrent.Executors

/**
 * 最小输入法服务（阶段 8：液态玻璃键盘 + 两行候选栏 + 全拼模糊音 + 中英切换 + 动作键）。
 *
 * 视图结构：垂直 LinearLayout = CandidateBar（候选栏：上拼音/下候选，空时自动隐藏）+ KeyboardView（键盘）。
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
class ImeService : InputMethodService(), KeyboardView.OnKeyListener, CandidateBar.OnSelectListener {

    /** 单线程后台执行器：只做词典解压，不碰 native */
    private val initWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "MiniIME-init") }
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 防止服务销毁后回主线程继续 init */
    @Volatile
    private var destroyed = false

    /** 引擎是否初始化成功；未就绪时按键直接忽略（不崩溃） */
    @Volatile
    private var engineReady = false

    /** 候选栏与键盘引用；onCreateInputView 之前为 null */
    private var candidateBar: CandidateBar? = null
    private var keyboardView: KeyboardView? = null

    /** 是否中文模式（false = 英文直输模式） */
    private var chineseMode = true

    /** 当前输入框期望的动作（发送/搜索/完成…），由 onStartInput 的 EditorInfo 决定 */
    private var actionId: Int = EditorInfo.IME_ACTION_DONE

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate")

        if (!NativeBridge.isLoaded) {
            Log.w(TAG, "native 未加载，跳过初始化")
            return
        }

        val start = SystemClock.elapsedRealtime()
        if (DictInstaller.isInstalled(this)) {
            // 已安装：直接在主线程 init（引擎检查代次目录 + 创建会话）
            doInit(start)
        } else {
            // 首次或数据版本变化：后台解压，完成后回主线程 init
            initWorker.execute {
                val t0 = SystemClock.elapsedRealtime()
                val installed = DictInstaller.install(applicationContext)
                Log.i(TAG, "词典解压 ok=$installed 用时 ${SystemClock.elapsedRealtime() - t0} ms")
                mainHandler.post {
                    if (destroyed) return@post
                    if (installed) {
                        doInit(t0)
                    } else {
                        Log.e(TAG, "词典安装失败，引擎未初始化")
                    }
                }
            }
        }
    }

    /** 在主线程调用 NativeBridge.init，并记录耗时 */
    private fun doInit(startTime: Long) {
        val dictDir = DictInstaller.targetDir(this).absolutePath
        val ok = NativeBridge.init(dictDir)
        engineReady = ok
        Log.i(
            TAG,
            "native init($dictDir) -> $ok 用时 ${SystemClock.elapsedRealtime() - startTime} ms"
        )
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // 切换输入框时丢弃上一次的未完成组字，避免拼音串带到新输入框
        if (NativeBridge.isLoaded) {
            NativeBridge.reset()
        }
        // 根据输入框的 imeOptions 决定右下角动作键的文字与动作
        applyEditorAction(attribute)
        refreshCandidateBar()
        Log.i(TAG, "onStartInput restarting=$restarting action=$actionId")
    }

    override fun onFinishInput() {
        super.onFinishInput()
        // 离开输入框：丢弃未完成组字并清空候选栏
        if (NativeBridge.isLoaded) {
            NativeBridge.reset()
        }
        refreshCandidateBar()
        Log.i(TAG, "onFinishInput")
    }

    /** 系统请求输入视图时创建「候选栏 + 键盘」 */
    override fun onCreateInputView(): View {
        Log.i(TAG, "onCreateInputView")
        val bar = CandidateBar(this).also { it.onSelectListener = this }
        candidateBar = bar

        val keyboard = KeyboardView(this).also {
            it.onKeyListener = this
            it.onLongPressListener = { openSettings() }
            it.setChineseMode(chineseMode)
            it.setActionLabel(resolveActionLabel(actionId))
        }
        keyboardView = keyboard

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF050505.toInt())
            // 面板顶部一根发丝线（候选栏隐藏时也保留，和参考图的键盘上边缘一致）
            val hair = View(this@ImeService).apply { setBackgroundColor(0xFF424242.toInt()) }
            addView(
                hair,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (resources.displayMetrics.density * 0.6f).toInt().coerceAtLeast(1)
                )
            )
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(keyboard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        // 输入法窗口在 Android 15+ 是全屏 edge-to-edge 的，系统导航栏（三键/手势条）会盖在
        // 键盘最后一行上。这里把导航栏高度作为容器底部内边距，让最后一排键让开导航栏。
        // 先用系统资源里的导航栏高度兜底，等 insets 回调来了再按真实值校正。
        val fallbackNav = run {
            val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else 0
        }
        if (fallbackNav > 0) container.setPadding(0, 0, 0, fallbackNav)
        container.setOnApplyWindowInsetsListener { v, insets ->
            val navBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            if (v.paddingBottom != navBottom) {
                v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, navBottom)
            }
            insets
        }
        container.requestApplyInsets()
        return container
    }

    /** KeyboardView 的按键回调入口：所有按键都在主线程，与 native 调用同线程 */
    override fun onKey(key: String) {
        Log.i(TAG, "onKey key=$key")
        if (!NativeBridge.isLoaded || !engineReady) {
            Log.i(TAG, "引擎未就绪，忽略按键")
            return
        }

        // 中/英切换
        if (key == KeyboardView.KEY_LANG) {
            toggleLanguage()
            return
        }
        // 动作键：发送 / 搜索 / 前往 / 完成…
        if (key == KeyboardView.KEY_ACTION) {
            performActionKey()
            return
        }
        // 空格：中文且组字中 = 首选上屏；否则上屏一个半角空格
        if (key == KeyboardView.KEY_SPACE) {
            if (chineseMode && NativeBridge.isComposing()) {
                selectCandidate(0)
            } else {
                commitText(" ")
            }
            return
        }
        // 退格：中文且组字中 = 交给引擎删拼音；否则删光标前一个字符
        if (key == KeyboardView.KEY_BACKSPACE) {
            if (chineseMode && NativeBridge.isComposing()) {
                NativeBridge.pushKey(key)
                Log.i(TAG, "pushKey backspace -> preedit=${NativeBridge.preedit()} isComposing=${NativeBridge.isComposing()}")
                refreshCandidateBar()
            } else {
                deleteBackward()
            }
            return
        }

        // 以下只处理单字符（字母 / 数字 / 标点 / 符号）
        if (key.length != 1) {
            Log.w(TAG, "未知按键: $key")
            return
        }
        val c = key[0]

        // 字母键
        if (c in 'a'..'z' || c in 'A'..'Z') {
            if (!chineseMode) {
                // 英文模式：直接上屏（Shift 产生的就是大写）
                commitText(key)
                return
            }
            if (c in 'A'..'Z') {
                // 中文模式下按了 Shift：
                // - 没有组字：作为大写字母直接上屏（如 Wi-Fi 的 W）
                // - 正在组字：忽略 Shift，按小写字母继续拼拼音，避免把拼音打断
                if (!NativeBridge.isComposing()) {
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
        commitPunctuation(key)
    }

    /** 把一个字母推给引擎，并刷新候选栏与日志 */
    private fun pushLetter(c: Char) {
        NativeBridge.pushKey(c.toString())
        val composing = NativeBridge.isComposing()
        Log.i(
            TAG,
            "pushKey $c -> preedit=${NativeBridge.preedit()} candidates=[${NativeBridge.candidates().take(9).joinToString(" | ")}] isComposing=$composing"
        )
        refreshCandidateBar()
    }

    /** 提交数字 / 标点 / 符号：中文模式下做常见半角 → 全角映射 */
    private fun commitPunctuation(key: String) {
        val text = if (chineseMode) mapChinesePunctuation(key) else key
        commitText(text)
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
        if (NativeBridge.isLoaded) {
            NativeBridge.reset()
        }
        keyboardView?.setChineseMode(chineseMode)
        refreshCandidateBar()
        Log.i(TAG, "输入语言: ${if (chineseMode) "中文(全拼)" else "英文"}")
    }

    /** 动作键：有未完成拼音先按首选上屏，再触发编辑器动作（搜索/发送等） */
    private fun performActionKey() {
        if (chineseMode && NativeBridge.isComposing()) {
            selectCandidate(0)
        }
        val ic = currentInputConnection
        if (ic == null) {
            Log.w(TAG, "performEditorAction: 无输入连接")
            return
        }
        ic.performEditorAction(actionId)
        Log.i(TAG, "performEditorAction($actionId)")
    }

    /** 从 EditorInfo 取动作并同步到键盘右下角按钮 */
    private fun applyEditorAction(attribute: EditorInfo?) {
        val raw = (attribute?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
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
        keyboardView?.setActionLabel(resolveActionLabel(actionId))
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
    override fun onSelect(index: Int) {
        if (!NativeBridge.isLoaded || !engineReady) return
        selectCandidate(index)
    }

    /** 调用 select(index) 并把返回文本上屏，随后刷新候选栏（可能还有剩余字母在组字） */
    private fun selectCandidate(index: Int) {
        val text = NativeBridge.select(index)
        Log.i(TAG, "select($index) -> \"$text\" isComposing=${NativeBridge.isComposing()}")
        if (text.isNotEmpty()) {
            commitText(text)
        }
        refreshCandidateBar()
    }

    /** 用引擎当前快照刷新候选栏；未组字或未就绪时清空（自动隐藏） */
    private fun refreshCandidateBar() {
        val bar = candidateBar ?: return
        if (!NativeBridge.isLoaded || !engineReady || !chineseMode || !NativeBridge.isComposing()) {
            bar.setState("", emptyList())
            return
        }
        bar.setState(NativeBridge.preedit(), NativeBridge.candidates().toList())
    }

    /** 把文本提交到当前输入框 */
    private fun commitText(text: String) {
        val ic = currentInputConnection ?: return
        ic.commitText(text, 1)
        Log.i(TAG, "上屏 \"$text\"")
    }

    /** 无组字时退格：优先删除光标前 1 个字符，个别编辑器不支持时退回发送 DEL 按键 */
    private fun deleteBackward() {
        val ic = currentInputConnection ?: return
        // sendDownUpKeyEvents 是 InputMethodService 自身的方法（不是 InputConnection 的）
        if (!ic.deleteSurroundingText(1, 0)) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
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

    override fun onDestroy() {
        super.onDestroy()
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        initWorker.shutdownNow()
        if (NativeBridge.isLoaded) {
            // 丢弃会话（写下学习）并停掉引擎后台写线程
            NativeBridge.shutdown()
        }
        Log.i(TAG, "onDestroy")
    }

    companion object {
        private const val TAG = "MiniIME"
    }
}