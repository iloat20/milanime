package com.example.miniime

import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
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

    /** 面板根容器与顶部发丝线，用于玻璃模式换色和底部避让改 padding */
    private var containerRef: LinearLayout? = null
    private var hairRef: View? = null

    /** 是否处于透明玻璃外观（API 31+ 且系统没关掉模糊时开启） */
    private var glassEnabled = false

    /** 窗口模糊是否真的生效（窗口是全屏时会被关掉，只留透明玻璃） */
    private var blurEnabled = false

    /** 把输入法窗口缩到只剩键盘高度后，窗口模糊才只作用于键盘背后（见 fitGlassWindow） */
    private var glassWindowHeight = 0
    private var glassBlurApplied = false
    private var glassFitRetries = 0
    private var glassLayoutListenerAttached = false

    /** 窗口 navigationBars 底部 insets，和窗口实际重叠量一起决定底部避让 */
    private var navInset = 0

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

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        // 视图已经挂到窗口上，这时才能量到窗口底边和导航栏的真实重叠
        mainHandler.post { updateBottomPadding() }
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

        // 先尝试打开整块面板的背景模糊（液态玻璃），再按结果决定面板是否半透明
        setupGlass()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(panelDrawable())
            // 面板顶部一根发丝线（候选栏隐藏时也保留，和参考图的键盘上边缘一致）
            val hair = View(this@ImeService).apply { setBackgroundColor(hairColor()) }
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
        containerRef = container
        hairRef = container.getChildAt(0)
        keyboard.setGlassMode(glassEnabled)
        bar.setGlassMode(glassEnabled)

        // 让最后一排键避开系统导航栏：只认「窗口底边和屏幕底边的实际重叠」和窗口真实 insets，
        // 两者都为 0 就一点都不加。ColorOS 等系统自带「键盘抬高」时窗口本身已经上移，
        // 这里再补固定的 navigation_bar_height 就会把键盘整体顶高。
        container.setOnApplyWindowInsetsListener { v, insets ->
            navInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            updateBottomPadding()
            insets
        }
        container.requestApplyInsets()
        // 每次布局后检查：能不能把窗口裁成键盘大小、只糊键盘背后
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            container.viewTreeObserver.addOnGlobalLayoutListener { fitGlassWindow() }
            glassLayoutListenerAttached = true
        }
        return container
    }

    /**
     * 面板底色三种状态：
     * - 拿不到跨窗口模糊 → 不透明黑（保证可读）；
     * - 有模糊 → 只压 18% 黑（磨砂玻璃）；
     * - 窗口是全屏、模糊会把整屏糊掉 → 关掉模糊，用 30% 黑的透明玻璃（背后画面是清晰的）。
     */
    private fun panelColor(): Int = if (glassEnabled) COLOR_PANEL_CLEAR else COLOR_PANEL_SOLID

    /** 面板背景：玻璃模式是「上圆角的悬浮玻璃板」（下方露出背后 App 内容），不透明模式仍是整块方底 */
    private fun panelDrawable(): GradientDrawable {
        val r = if (glassEnabled) PANEL_CORNER_DP * resources.displayMetrics.density else 0f
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            if (glassEnabled) {
                // 玻璃面板：顶部稍透、底部略沉，给整块板一点厚度（不是一块均匀的灰膜）
                colors = if (glassBlurApplied) {
                    // 真模糊生效：底下的画面已糊成一片柔光，面板只压半透明的黑做磨砂玻璃
                    intArrayOf(0x52000000, 0x8A000000.toInt())
                } else {
                    intArrayOf(0x38000000, 0x66000000)
                }
                gradientType = GradientDrawable.LINEAR_GRADIENT
                orientation = GradientDrawable.Orientation.TOP_BOTTOM
            } else {
                setColor(COLOR_PANEL_SOLID)
            }
        }
    }

    /** 面板顶部发丝线颜色 */
    private fun hairColor(): Int = if (glassEnabled) COLOR_HAIR_GLASS else COLOR_HAIR_SOLID

    /**
     * 透明液态玻璃：面板与键帽都是半透明玻璃体，背后 App 清晰透出来。
     *
     * 这里刻意**不用**系统的窗口模糊（FLAG_BLUR_BEHIND / setBackgroundBlurRadius）：
     * 这两个 API 按整个输入法窗口计算，而 Android 15+ 的输入法窗口铺满全屏，
     * 一开就会把键盘上方整块屏幕一起糊掉。宁可要清晰的玻璃，也不要整屏起雾。
     */
    private fun setupGlass() {
        glassEnabled = true
        blurEnabled = false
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
        glassBlurApplied = false
        Log.i(TAG, "透明玻璃面板，尝试把窗口缩到键盘区域后开背景模糊")
    }

    /**
     * 真·毛玻璃：系统的窗口背景模糊（setBackgroundBlurRadius）是按「窗口矩形」计算的，
     * Android 15+ 输入法窗口默认铺满全屏，所以之前一开就整屏起雾。
     * 这里把输入法窗口的高度改成键盘本身的高度（gravity=BOTTOM），窗口矩形 == 键盘区域，
     * 模糊就只落在键盘背后。
     * 如果系统（IMMS/WM）强行把窗口拉回全屏，decor 高度会明显大于键盘高度 → 立刻关掉模糊，
     * 退回「清晰透明玻璃」，绝不会再出现整屏糊掉。
     */
    private fun fitGlassWindow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val container = containerRef ?: return
        val win = window?.window ?: return
        // 用「按宽度、不限高度」自己量一遍，得到键盘的自然高度；
        // 不直接用 container.height —— 万一它被系统拉成满屏高度，会把全屏当成键盘高度。
        val w = if (container.width > 0) container.width else resources.displayMetrics.widthPixels
        val h = try {
            container.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            container.measuredHeight
        } catch (t: Throwable) { 0 }
        if (h <= 0 || h >= resources.displayMetrics.heightPixels * 3 / 5) return
        try {
            val lp = win.attributes
            if (lp.height != h || lp.gravity != (Gravity.BOTTOM or Gravity.START)) {
                lp.height = h
                lp.gravity = Gravity.BOTTOM or Gravity.START
                win.attributes = lp
                glassWindowHeight = h
                container.post { verifyGlassBlur() }
            } else if (win.decorView.height > 0) {
                verifyGlassBlur()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "收缩输入法窗口失败", t)
            disableGlassBlur()
        }
    }

    private fun verifyGlassBlur() {
        val win = window?.window ?: return
        val h = glassWindowHeight
        if (h <= 0) return
        val decorH = win.decorView.height
        if (decorH <= 0) return
        if (decorH <= h * 12 / 10 + 4) {
            if (!glassBlurApplied) {
                val r = (BLUR_RADIUS_DP * resources.displayMetrics.density).toInt()
                try {
                    win.setBackgroundBlurRadius(r)
                } catch (t: Throwable) {
                    Log.w(TAG, "开启背景模糊失败", t)
                    disableGlassBlur()
                    return
                }
                glassBlurApplied = true
                Log.i(TAG, "窗口已收缩到键盘高度 $h（decor=$decorH），开启背景模糊 radius=$r")
                applyGlassState()
            }
        } else {
            // 系统不接受收缩：马上撤掉模糊，防止整屏起雾
            if (glassBlurApplied) {
                Log.i(TAG, "窗口被系统拉回全屏（decor=$decorH，期望=$h），撤销模糊")
            }
            disableGlassBlur()
            if (glassFitRetries < 4) {
                glassFitRetries++
                mainHandler.postDelayed({
                    val lp = win.attributes
                    if (lp.height == h) {
                        lp.height = h - 1 // 触发一次重新布局
                        lp.height = h
                        try { win.attributes = lp } catch (_: Throwable) {}
                    }
                    fitGlassWindow()
                }, 120L)
            }
        }
    }

    private fun disableGlassBlur() {
        val win = window?.window ?: return
        val was = glassBlurApplied
        glassBlurApplied = false
        try { win.setBackgroundBlurRadius(0) } catch (_: Throwable) {}
        if (was) applyGlassState()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        // 每次弹出键盘 IMMS 都可能重置窗口布局，重新收缩一次
        glassFitRetries = 0
        mainHandler.postDelayed({ fitGlassWindow() }, 50L)
    }

    /** 把玻璃状态推到面板与两个自绘 View 上 */
    private fun applyGlassState() {
        containerRef?.background = panelDrawable()
        hairRef?.setBackgroundColor(hairColor())
        keyboardView?.setGlassMode(glassEnabled)
        candidateBar?.setGlassMode(glassEnabled)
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
            val loc = IntArray(2)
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
        // 先让开系统导航栏，再额外抬高一段：键盘整体浮在屏幕底部之上（等同于 ColorOS 的「键盘抬高」）
        val lift = (LIFT_DP * resources.displayMetrics.density).toInt()
        val pad = maxOf(overlap, navInset, sysNav, navRes) + lift
        if (container.paddingBottom != pad) {
            container.setPadding(0, 0, 0, pad)
            Log.i(TAG, "底部避让 overlap=$overlap inset=$navInset sysNav=$sysNav navRes=$navRes -> padding=$pad")
        }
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
                clearIdlePrediction()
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
                clearIdlePrediction()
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
        clearIdlePrediction()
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
            // 英文模式下关掉下一词预测（预测只对上屏汉字有意义），切回中文再开
            NativeBridge.setPredictionAllowed(chineseMode)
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
        // 候选栏常驻（空的时候画一个空框），高度固定，打字时键盘不会整体跳动
        if (!NativeBridge.isLoaded || !engineReady) {
            bar.setState("", emptyList())
            return
        }
        val composing = NativeBridge.isComposing()
        // 联想态：没有拼音在组，但引擎给出了上屏后的下一词预测（最多 8 行）
        val predicting = !composing && chineseMode && NativeBridge.isPrediction()
        if (!composing && !predicting) {
            bar.setState("", emptyList())
            return
        }
        bar.setState(if (composing) NativeBridge.preedit() else "", NativeBridge.candidates().toList())
        if (predicting) Log.i(TAG, "联想=[${NativeBridge.candidates().take(4).joinToString(" | ")}]")
    }

    /** 上屏空白/标点或删除字符后，清掉上一轮联想，避免候选栏留着已经过期的预测 */
    private fun clearIdlePrediction() {
        if (!NativeBridge.isLoaded || !engineReady) return
        if (!NativeBridge.isComposing() && NativeBridge.isPrediction()) {
            NativeBridge.reset()
            refreshCandidateBar()
        }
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

        /** 不透明面板与发丝线（拿不到跨窗口模糊时的兜底） */
        private val COLOR_PANEL_SOLID = 0xFF050505.toInt()
        private val COLOR_HAIR_SOLID = 0xFF424242.toInt()

        /** 液态玻璃（有模糊）：面板只压一层很淡的暗（18% 黑） */
        private val COLOR_PANEL_GLASS = 0x2E000000

        /** 透明玻璃（模糊不可用，背后画面清晰）：压 30% 黑，既透又不至于把字冲掉 */
        private val COLOR_PANEL_CLEAR = 0x33000000
        private val COLOR_HAIR_GLASS = 0x33FFFFFF

        /** 背景模糊半径（dp）：半径越大越接近 iOS 的磨砂玻璃；仅在窗口成功收缩到键盘区域时生效 */
        private const val BLUR_RADIUS_DP = 44f

        /** 键盘抬高：在导航栏避让之外，再给底部留出的空隙（dp），等同系统的「键盘抬高」 */
        private const val LIFT_DP = 10f

        /** 玻璃面板的上圆角（dp），做出悬浮玻璃板的观感 */
        private const val PANEL_CORNER_DP = 26f

    }
}