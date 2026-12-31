package com.milanime

import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.os.Build
import java.util.concurrent.Executor

/**
 * 输入视图创建/兜底与首帧健康检查子系统：从 [ImeService] 拆出的视图生命周期控制器。
 *
 * 负责：
 * 1. onCreateInputView 的原生自绘视图创建、异常兜底面板与全局回调接线；
 * 2. 首帧 700ms 尺寸守门（高度为 0 / 异常占满整屏 → 尝试纠正窗口高度 → 仍异常切安全键盘）；
 * 3. IME 窗口强制底部 WRAP_CONTENT 纠正（应对 ColorOS/全屏 App 忽略 onEvaluateFullscreenMode）。
 */
internal class ImeInputViewController(
    private val host: Host,
) {
    interface Host {
        val context: Context
        val destroyed: Boolean
        val isFullscreenMode: Boolean
        val displayHeightPx: Int
        val density: Float
        val mainExecutor: Executor
        val imeWindow: Window?
        var inputView: ImeInputView?
        fun markStage(stage: String)
        fun wireInputView(view: ImeInputView)
        fun bindInputView(view: ImeInputView)
        fun resetDecorBindings()
        fun resetClipboardPanel()
        fun clearAuxState()
        fun clearInlineSuggestions()
        fun scheduleActionState()
        fun scheduleEngineStart(container: View)
        fun setContainer(view: View)
        fun applyAppearance()
        fun setInputView(view: View)
        fun diagToastFailure(message: String)
        fun openSettings()
        fun fallbackInitError(t: Throwable): String
        fun windowHeightAttr(): Int?
    }

    private var healthCheckGeneration: Long = 0L
    private var inlineGeneration: Int = 0

    /** Android 11+ 内联自动填充建议：只请求轻量芯片，不读取/记录建议内容，由系统渲染。 */
    fun createInlineSuggestionsRequest(): InlineSuggestionsRequest? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return InlineSuggestionCompat.buildRequest(host.density)
    }

    fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val suggestions = InlineSuggestionCompat.suggestionsOf(response)
        val view = host.inputView ?: return true
        val gen = ++inlineGeneration
        view.beginInlineSuggestions()
        if (suggestions.isEmpty()) return true
        for (suggestion in suggestions) {
            InlineSuggestionCompat.inflate(host.context, suggestion, host.mainExecutor) { chip ->
                if (host.destroyed || gen != inlineGeneration || view !== host.inputView) return@inflate
                view.addInlineSuggestionView(chip)
            }
        }
        return true
    }

    /** 清空内联建议并作废尚未完成的膨胀回调 */
    fun clearInlineSuggestions() {
        inlineGeneration++
        host.inputView?.clearInlineSuggestions()
    }

    fun onCreateInputView(): View = try {
        val context = host.context
        CrashJournal.markStage(context.applicationContext, "ImeService.onCreateInputView.start")
        cancelHealthCheck()
        val gen = healthCheckGeneration
        val view = createInputViewInternal()
        CrashJournal.markStage(context.applicationContext, "ImeService.onCreateInputView.end ${view.javaClass.simpleName}")
        verifyInputViewShown(view, 0, gen)
        view
    } catch (t: Throwable) {
        CrashJournal.record(host.context, t, "ImeService.onCreateInputView")
        host.diagToastFailure("界面初始化失败 " + t.javaClass.simpleName)
        buildFallbackInputView(t)
    }

    /** 使尚未触发的首帧健康检查失效（切设置/隐藏窗口/切换视图） */
    fun cancelHealthCheck() { healthCheckGeneration++ }

    private fun verifyInputViewShown(
        view: View,
        attempt: Int = 0,
        gen: Long = healthCheckGeneration,
        tallHealAttempts: Int = 0,
    ) {
        view.postDelayed({
            if (host.destroyed || gen != healthCheckGeneration) return@postDelayed
            val current: View? = host.inputView
            if (current !== view) return@postDelayed
            if (!view.isAttachedToWindow) {
                if (attempt < 2) verifyInputViewShown(view, attempt + 1, gen)
                return@postDelayed
            }
            val winVisible = view.windowVisibility == View.VISIBLE
            if (!view.isShown || !winVisible) {
                if (attempt < 2) verifyInputViewShown(view, attempt + 1, gen)
                return@postDelayed
            }
            val w = view.width
            val h = view.height
            val screenH = host.displayHeightPx
            val tooTall = InputViewHealthPolicy.isTooTall(h, screenH)
            val shouldFallback = InputViewHealthPolicy.shouldFallback(w, h, view.isShown, screenH, winVisible)
            CrashJournal.markStage(
                host.context.applicationContext,
                "inputview.firstFrame ${w}x$h shown=${view.isShown} tooTall=$tooTall fallback=$shouldFallback fullscreen=${host.isFullscreenMode}"
            )
            if (tooTall && tallHealAttempts < 1 && view !is SafeInputView) {
                enforceBottomWrapWindow("inputview.firstFrame.tooTall")
                view.requestLayout()
                view.postDelayed({
                    if (host.destroyed || gen != healthCheckGeneration) return@postDelayed
                    verifyInputViewShown(view, 0, gen, tallHealAttempts + 1)
                }, 120L)
                return@postDelayed
            }
            if (!shouldFallback) return@postDelayed
            if (host.destroyed || gen != healthCheckGeneration || host.inputView !== view || !view.isShown || view.windowVisibility != View.VISIBLE) return@postDelayed
            if (!InputViewHealthPolicy.canRecordFailure(w, h, view.isShown, winVisible)) return@postDelayed
            CrashJournal.record(
                host.context.applicationContext,
                IllegalStateException(
                    "输入视图尺寸异常 ${w}x$h shown=${view.isShown} tooTall=$tooTall " +
                        "screenH=$screenH fullscreen=${host.isFullscreenMode} winH=${host.windowHeightAttr()}"
                ),
                "inputview.firstFrame"
            )
            if (view is SafeInputView) {
                host.diagToastFailure("键盘高度异常 ${h}px，已尽力兜底")
                return@postDelayed
            }
            host.diagToastFailure("键盘高度异常 ${h}px，已切换安全键盘")
            try {
                val safe = buildSafeInputView()
                host.inputView = safe
                host.setContainer(safe)
                host.setInputView(safe)
                host.applyAppearance()
                safe.requestApplyInsets()
            } catch (t: Throwable) {
                CrashJournal.record(host.context.applicationContext, t, "fallback.toSafeInputView")
            }
        }, 700L)
    }

    /** 把输入法窗口从误设的全屏高度纠正回底部 WRAP_CONTENT（仅属性异常时触发）。 */
    fun enforceBottomWrapWindow(note: String) {
        try {
            val win = host.imeWindow ?: return
            val lp = win.attributes
            if (lp.height != WindowManager.LayoutParams.WRAP_CONTENT || host.isFullscreenMode) {
                win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
                win.setGravity(Gravity.BOTTOM)
                CrashJournal.markStage(
                    host.context.applicationContext,
                    "$note oldH=${lp.height} oldGravity=${lp.gravity} fullscreen=${host.isFullscreenMode}"
                )
            }
        } catch (t: Throwable) {
            CrashJournal.record(host.context.applicationContext, t, "enforceBottomWrapWindow")
        }
    }

    /** 强制窗口底部 WRAP_CONTENT（调用方已执行 super.onConfigureWindow）。 */
    fun forceBottomWrap(win: Window, note: String) {
        try {
            win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            win.setGravity(Gravity.BOTTOM)
        } catch (t: Throwable) {
            CrashJournal.record(host.context.applicationContext, t, note)
        }
    }

    private fun buildSafeInputView(): SafeInputView = SafeInputView(host.context).also { host.wireInputView(it) }

    private fun buildFallbackInputView(t: Throwable): View {
        val context = host.context
        val box = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 72, 48, 72)
            setBackgroundColor(0xFF101010.toInt())
        }
        val tv = android.widget.TextView(context).apply {
            text = host.fallbackInitError(t)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextIsSelectable(true)
        }
        box.addView(tv)
        val btn = android.widget.Button(context).apply {
            text = "打开米兰键盘设置 / 查看日志"
            setOnClickListener { host.openSettings() }
        }
        box.addView(btn)
        return box
    }

    private fun createInputViewInternal(): View {
        val context = host.context
        // 输入视图可能因主题/配置变化重建：丢弃旧面板引用与旧 decor 监听，避免新面板挂到已脱离的旧容器
        host.resetClipboardPanel()
        host.clearAuxState()
        host.clearInlineSuggestions()
        host.resetDecorBindings()
        val input: ImeInputView = NativeInputView(context)
        host.wireInputView(input)
        input.setBackdropBlur(GlassSettingsPolicy.blurRadiusPx(Prefs.blurPx(context)))
        host.inputView = input
        host.bindInputView(input)
        host.scheduleActionState()
        if (input is NativeInputView) CrashJournal.markStage(context.applicationContext, "nativeInputView.created")
        host.scheduleEngineStart(input)
        return input
    }
}
