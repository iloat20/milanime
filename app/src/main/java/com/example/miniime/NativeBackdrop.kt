package com.example.miniime

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.View

/**
 * Android 17 QPR2（SDK 37.2 / API FULL 3700002）原生 Backdrop 渲染效果封装。
 *
 * `View.setBackdropRenderEffect()` 让 View 自动采样并处理同一窗口内、它下方已经绘制的内容，
 * 不会像 `setRenderEffect()` 那样把 View 自己的文字一起模糊掉。用于：
 * - 候选栏展开网格：覆盖在键盘上方时，背后键帽实时模糊 + 提高饱和度，叠加半透明磨砂底形成液态玻璃；
 * - 老系统 / 非 QPR2 设备：返回 false，调用方自动回退原本的实色/自绘方案。
 *
 * 注意：View/Backdrop 只处理同一窗口内已绘制内容，不能跨 App 窗口；键盘面板背后的其他 App
 * 仍由 GlassBlurWindow 的跨窗口 `setBackgroundBlurRadius()` 负责。
 */
object NativeBackdrop {
    /** Build.VERSION_CODES_FULL.CINNAMON_BUN_2，写成常量避免旧系统访问新字段 */
    private const val SDK_FULL_ANDROID_17_QPR2 = 3700002

    fun isSupported(): Boolean =
        Build.VERSION.SDK_INT >= 37 && Build.VERSION.SDK_INT_FULL >= SDK_FULL_ANDROID_17_QPR2

    /**
     * 给 View 挂上「模糊 + 饱和度提升」的原生液态玻璃 backdrop 链。
     * @return true 表示已生效；false 表示系统不支持或调用失败，调用方应回退。
     */
    @Suppress("NewApi")
    fun applyLiquidGlass(view: View, radiusPx: Float, saturation: Float = 1.18f): Boolean {
        if (!isSupported() || radiusPx <= 0f) return false
        return try {
            val blur = RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
            val matrix = ColorMatrix().apply { setSaturation(saturation) }
            val effect = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix), blur)
            view.setBackdropRenderEffect(effect)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("NewApi")
    fun clear(view: View) {
        if (!isSupported()) return
        try {
            view.setBackdropRenderEffect(null)
        } catch (_: Throwable) {
        }
    }
}
