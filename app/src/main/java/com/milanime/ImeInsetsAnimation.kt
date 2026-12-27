package com.milanime

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.inputmethod.InputMethodManager

/**
 * IME 显隐动画的 Insets 观察与时长覆盖兼容层。
 *
 * - Android 17 QPR2（SDK 37.2 / API FULL 3700002）：优先使用
 *   ViewTreeObserver.WindowInsetsAnimationListener（只有 onPrepare/onEnd，无逐帧进度回调）。
 * - API 30–36：回退到 View.setWindowInsetsAnimationCallback，onProgress 只透传 Insets。
 * - 两条路径都只在动画准备时挂起 padding 刷新、结束时补一次，不在动画帧内 requestLayout。
 */
internal object ImeInsetsAnimationCompat {
    private const val SDK_FULL_ANDROID_17_QPR2 = 3700002

    /** 与系统无应用动画回调时的 200ms 基准接近：弹出略舒缓，收起更干脆 */
    const val IME_SHOW_DURATION_MS = 220L
    const val IME_HIDE_DURATION_MS = 180L

    // SDK_INT_FULL 是 API 36 才加入的字段；minSdk 26 的旧设备上直接读它会抛 NoSuchFieldError
    // （Error，不是 Exception，catch Throwable 才能接住）。类初始化时读一次，读不到按 0 处理。
    private val sdkIntFull: Int = try { Build.VERSION.SDK_INT_FULL } catch (_: Throwable) { 0 }

    private fun isQpr2(): Boolean =
        Build.VERSION.SDK_INT >= 37 && sdkIntFull >= SDK_FULL_ANDROID_17_QPR2

    // 仅由 install() 中 API 30+ 分支调用；用 @TargetApi 局部标注并说明，不引入额外注解依赖
    @SuppressLint("UseRequiresApi")
    @TargetApi(Build.VERSION_CODES.R)
    private fun affectsBottomInsets(animation: WindowInsetsAnimation): Boolean {
        val mask = animation.typeMask
        return mask and (WindowInsets.Type.ime() or WindowInsets.Type.navigationBars()) != 0
    }

    /**
     * 安装 Insets 动画观察器，返回清理函数。
     * [gate] 应在动画准备时计数，结束时返回 true 表示需要补一次最终刷新。
     */
    fun install(
        view: View,
        gate: InsetsRefreshGate,
        isCurrent: () -> Boolean,
        onFinished: () -> Unit,
    ): () -> Unit {
        if (isQpr2()) return installQpr2(view, gate, isCurrent, onFinished)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return installLegacy(view, gate, isCurrent, onFinished)
        }
        return {}
    }

    @Suppress("NewApi")
    private fun installQpr2(
        view: View,
        gate: InsetsRefreshGate,
        isCurrent: () -> Boolean,
        onFinished: () -> Unit,
    ): () -> Unit {
        val observer = view.viewTreeObserver
        val listener = object : ViewTreeObserver.WindowInsetsAnimationListener {
            override fun onPrepare(animation: WindowInsetsAnimation) {
                if (affectsBottomInsets(animation) && isCurrent()) gate.onAnimationStart()
            }

            override fun onEnd(animation: WindowInsetsAnimation) {
                if (affectsBottomInsets(animation) && isCurrent() && gate.onAnimationEnd()) {
                    onFinished()
                }
            }
        }
        observer.addWindowInsetsAnimationListener(listener)
        var cleaned = false
        return {
            if (!cleaned) {
                cleaned = true
                if (observer.isAlive) observer.removeWindowInsetsAnimationListener(listener)
            }
        }
    }

    @Suppress("NewApi")
    private fun installLegacy(
        view: View,
        gate: InsetsRefreshGate,
        isCurrent: () -> Boolean,
        onFinished: () -> Unit,
    ): () -> Unit {
        val callback = object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onStart(
                animation: WindowInsetsAnimation,
                bounds: WindowInsetsAnimation.Bounds,
            ): WindowInsetsAnimation.Bounds {
                if (affectsBottomInsets(animation) && isCurrent()) gate.onAnimationStart()
                return bounds
            }

            // 不消费 Insets，也不在这里改 padding/requestLayout：动画帧交给系统合成
            override fun onProgress(
                insets: WindowInsets,
                runningAnimations: MutableList<WindowInsetsAnimation>,
            ): WindowInsets = insets

            override fun onEnd(animation: WindowInsetsAnimation) {
                if (affectsBottomInsets(animation) && isCurrent() && gate.onAnimationEnd()) {
                    onFinished()
                }
            }
        }
        view.setWindowInsetsAnimationCallback(callback)
        var cleaned = false
        return {
            if (!cleaned) {
                cleaned = true
                view.setWindowInsetsAnimationCallback(null)
            }
        }
    }

    /** Android 17 QPR2：向系统请求与键盘动效匹配的 IME 显隐时长（失败时保持系统默认）。 */
    @Suppress("NewApi")
    fun applyDurationOverrides(view: View) {
        if (!isQpr2()) return
        try {
            val imm = view.context.getSystemService(InputMethodManager::class.java) ?: return
            imm.setImeShowAnimationDurationOverrideMillis(view, IME_SHOW_DURATION_MS)
            imm.setImeHideAnimationDurationOverrideMillis(view, IME_HIDE_DURATION_MS)
        } catch (_: Throwable) {
        }
    }
}
