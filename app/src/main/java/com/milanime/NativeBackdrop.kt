package com.milanime

import android.os.Build
import android.view.View

/**
 * Android 17 QPR2（SDK 37.2 / API FULL 3700002）原生 Backdrop 渲染效果封装。
 *
 * `View.setBackdropRenderEffect()` 让 View 自动采样并处理同一窗口内、它下方已经绘制的内容，
 * 不会像 `setRenderEffect()` 那样把 View 自己的文字一起模糊掉。用于：
 * - 候选栏展开网格：覆盖在键盘上方时，背后键帽实时模糊 + AGSL 液态透镜（折射/色散/菲涅尔/sheen/tint）；
 * - 老系统 / 非 QPR2 设备：返回 false，调用方自动回退原本的实色/自绘方案。
 *
 * 降级链：NORMAL 完整透镜 → REDUCED 弱化透镜（无色散）→ OFF 绕过 shader，只留系统 blur + 色调。
 * 任何着色器/API 异常都回退纯 blur 路径，绝不因 shader 问题崩溃或弹不出键盘。
 *
 * 注意：View/Backdrop 只处理同一窗口内已绘制内容，不能跨 App 窗口；键盘面板背后的其他 App
 * 仍由 GlassBlurWindow 的跨窗口 `setBackgroundBlurRadius()` 负责。
 */
object NativeBackdrop {
    /** Build.VERSION_CODES_FULL.CINNAMON_BUN_2，写成常量避免旧系统访问新字段 */
    private const val SDK_FULL_ANDROID_17_QPR2 = 3700002

    /** 玻璃面板顶部圆角（与 ImeAppearanceController.PANEL_CORNER_DP 一致）与边缘折射带宽（dp） */
    private const val PANEL_CORNER_DP = 19f
    private const val EDGE_BAND_DP = 10f

    /**
     * `Build.VERSION.SDK_INT_FULL` 是 Android 16（API 36）才有的静态字段，本项目 minSdk 26：
     * 在 26~35 的设备上直接引用该字段会抛 NoSuchFieldError（Error，不是 Exception），
     * 而 isSupported() 位于候选栏每次绘制/构造路径上 —— 绝不能让它冒出去。
     * 这里在类初始化时读一次并吞掉链接错误，之后只是比较一个 Int。
     */
    private val sdkIntFull: Int = try {
        Build.VERSION.SDK_INT_FULL
    } catch (_: Throwable) {
        0
    }

    init {
        // 降级/恢复档位变化后，把已挂玻璃的视图按缓存参数在主线程重放一遍
        GlassPerfBridge.addOnLevelChanged { replayRegistered() }
    }

    fun isSupported(): Boolean =
        Build.VERSION.SDK_INT >= 37 && sdkIntFull >= SDK_FULL_ANDROID_17_QPR2

    /** 预热着色器（解析 + 默认 uniform），内部全量 try/catch，可安全在后台线程调用。 */
    fun prewarm() = LiquidGlassEffect.prewarm()

    /**
     * 给 View 挂上 backdrop 渲染链：系统模糊 → 色调 → AGSL 液态透镜（按当前降级档位）。
     * @return true 表示已生效；false 表示系统不支持或调用失败，调用方应回退。
     */
    @Suppress("NewApi")
    fun applyLiquidGlass(view: View, radiusPx: Float, saturation: Float = 1.18f): Boolean {
        if (!isSupported() || radiusPx <= 0f) return false
        val params = GlassPerfBridge.params()
        val dm = view.resources.displayMetrics
        val cornerPx = PANEL_CORNER_DP * dm.density
        // v0.9.277：折射带宽度取「10dp 与视图短边 6% 的较大值」，大视图上随尺寸等比变宽；
        // 透镜前级模糊与面板模糊解耦，封顶 12dp，避免重模糊把折射要弯曲的细节糊掉。
        val bandPx = GlassSettingsPolicy.lensBandPx(
            view.width.toFloat(), view.height.toFloat(), dm.density, EDGE_BAND_DP,
        )
        val lensRadiusPx = GlassSettingsPolicy.lensBlurPx(radiusPx, dm.density)
        if (lensRadiusPx <= 0f) return false
        val effect = try {
            LiquidGlassEffect.buildChain(
                lensRadiusPx, view.width, view.height, params, saturation,
                cornerRadiusPx = cornerPx,
                edgeBandPx = bandPx,
            ) ?: LiquidGlassEffect.buildFallback(lensRadiusPx, saturation)
        } catch (_: Throwable) {
            LiquidGlassEffect.buildFallback(lensRadiusPx, saturation)
        } ?: return false
        return try {
            view.setBackdropRenderEffect(effect)
            GlassPerfBridge.register(view, GlassPerfBridge.ApplySpec(lensRadiusPx, saturation))
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("NewApi")
    fun clear(view: View) {
        GlassPerfBridge.unregister(view)
        if (!isSupported()) return
        try {
            view.setBackdropRenderEffect(null)
        } catch (_: Throwable) {
        }
    }

    /** 档位切换后重放所有已登记视图；单个视图失败不影响其余。 */
    private fun replayRegistered() {
        for ((view, spec) in GlassPerfBridge.snapshot()) {
            try {
                applyLiquidGlass(view, spec.radiusPx, spec.saturation)
            } catch (_: Throwable) {
            }
        }
    }
}
