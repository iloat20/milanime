package com.example.miniime

import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import java.util.concurrent.Executors

/**
 * 最小输入法服务（阶段 7：零权限、无震动、无音效；候选栏 + 上屏闭环 + 极简关于页）。
 *
 * 视图结构：垂直 LinearLayout = CandidateBar（候选栏，空时自动隐藏）+ KeyboardView（键盘）。
 *
 * 初始化流程（阶段 5 已实现）：
 * 1. onCreate 时若词典未安装 → 后台线程把 assets/dict 解压到 filesDir/dict
 * 2. 解压完成后回到主线程调用 NativeBridge.init(filesDir/dict)
 *    （适配层用 thread_local 保存引擎，所有 native 调用都必须在主线程）
 * 3. 已安装的情况下二次启动跳过解压，直接在主线程 init
 *
 * 按键语义（阶段 6）：
 * - 字母键：pushKey 送入引擎 → 刷新候选栏（拼音 + 候选）
 * - 退格：组字中 → pushKey("backspace") 删拼音；未组字 → 删除光标前一个字符
 * - 空格：组字中 → select(0) 首选上屏；未组字 → 直接上屏半角空格
 * - 点击候选：select(index) → 返回文本上屏 → 刷新候选栏（引擎可能留下没选完的字母继续组字）
 *
 * 阶段 7：不做震动、不做音效、不做简繁转换；长按空格打开极简「关于」页。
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

    /** 候选栏引用；onCreateInputView 之前为 null */
    private var candidateBar: CandidateBar? = null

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
        refreshCandidateBar()
        Log.i(TAG, "onStartInput restarting=$restarting")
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

    /** 系统请求输入视图时创建「候选栏 + 最小键盘」 */
    override fun onCreateInputView(): View {
        Log.i(TAG, "onCreateInputView")
        val bar = CandidateBar(this).also { it.onSelectListener = this }
        candidateBar = bar

        val keyboard = KeyboardView(this).also {
            it.onKeyListener = this
            it.onLongPressListener = { openSettings() }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(keyboard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        return container
    }

    /** KeyboardView 的按键回调入口：所有按键都在主线程，与 native 调用同线程 */
    override fun onKey(key: String) {
        Log.i(TAG, "onKey key=$key")
        if (!NativeBridge.isLoaded || !engineReady) {
            Log.i(TAG, "引擎未就绪，忽略按键")
            return
        }

        val composing = NativeBridge.isComposing()

        // 空格：组字中 = 选首选上屏；未组字 = 直接上屏一个半角空格
        if (key == KeyboardView.KEY_SPACE) {
            if (composing) {
                selectCandidate(0)
            } else {
                commitText(" ")
            }
            return
        }

        // 退格：组字中 = 交给引擎删拼音；未组字 = 删光标前一个字符
        if (key == KeyboardView.KEY_BACKSPACE) {
            if (composing) {
                NativeBridge.pushKey(key)
                Log.i(TAG, "pushKey backspace -> isComposing=${NativeBridge.isComposing()}")
                refreshCandidateBar()
            } else {
                deleteBackward()
            }
            return
        }

        // 字母键：推入引擎，然后按引擎快照刷新候选栏
        NativeBridge.pushKey(key)
        val nowComposing = NativeBridge.isComposing()
        Log.i(
            TAG,
            "pushKey $key -> preedit=${NativeBridge.preedit()} candidates=[${NativeBridge.candidates().take(9).joinToString(" | ")}] isComposing=$nowComposing"
        )
        refreshCandidateBar()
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
        if (!NativeBridge.isLoaded || !engineReady || !NativeBridge.isComposing()) {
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

    /** 无组字时退格：优先删除光标前 1 个字符，个别编辑器不支持时退回发送 DEL 按键 */
    private fun deleteBackward() {
        val ic = currentInputConnection ?: return
        // sendDownUpKeyEvents 是 InputMethodService 自身的方法（不是 InputConnection 的）
        if (!ic.deleteSurroundingText(1, 0)) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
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