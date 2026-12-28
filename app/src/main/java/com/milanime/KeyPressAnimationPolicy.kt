package com.milanime

import kotlin.math.hypot

/**
 * 按键按下即时高亮与短涟漪动画的纯策略（v0.9.233）。
 *
 * Canvas 键帽是静态烘焙位图，不能像 View 那样直接改 scaleX/scaleY；这里用一层
 * 叠在键帽上的圆角按压底色 + 从中心扩散的短涟漪做“按下即反馈 + 轻量动画”。
 * 动画只持续一次按压期间（默认 140ms），每帧只重画被按下的那个键的脏区，
 * 并在系统关闭动画（Animator Duration Scale = 0）或设置项关闭时退化为静态高亮。
 */
object KeyPressAnimationPolicy {
    const val RIPPLE_DURATION_MS = 140L

    /** 浅色玻璃键帽上按压：轻微压暗，避免白叠白看不见 */
    const val PRESSED_FILL_GLASS = 0x26000000

    /** 深色实色键帽上按压：轻微提亮 */
    const val PRESSED_FILL_FLAT = 0x2EFFFFFF

    const val RIPPLE_MAX_ALPHA_GLASS = 0.30f
    const val RIPPLE_MAX_ALPHA_FLAT = 0.28f

    /** 系统 Animator Duration Scale 为 0 时不做逐帧动画 */
    fun animationsAllowed(animatorDurationScale: Float): Boolean = animatorDurationScale > 0f

    /** 0..1 的线性进度；未开始/超时均夹在边界内 */
    fun progress(startedAtMs: Long, nowMs: Long, durationMs: Long = RIPPLE_DURATION_MS): Float {
        if (durationMs <= 0L) return 1f
        if (nowMs <= startedAtMs) return 0f
        return ((nowMs - startedAtMs).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    }

    /** 先快后慢的扩散曲线，视觉上更像弹簧按下而不是线性匀速 */
    fun easedProgress(linear: Float): Float {
        val p = linear.coerceIn(0f, 1f)
        val inv = 1f - p
        return 1f - inv * inv
    }

    /** 涟漪最大半径：覆盖键帽四角即可，不溢出键帽圆角裁剪区 */
    fun maxRippleRadius(keyWidthPx: Float, keyHeightPx: Float): Float {
        if (keyWidthPx <= 0f || keyHeightPx <= 0f) return 0f
        return hypot(keyWidthPx / 2f, keyHeightPx / 2f)
    }

    fun rippleRadius(keyWidthPx: Float, keyHeightPx: Float, linearProgress: Float): Float =
        maxRippleRadius(keyWidthPx, keyHeightPx) * easedProgress(linearProgress)

    fun pressedFillColor(glassMode: Boolean): Int =
        if (glassMode) PRESSED_FILL_GLASS else PRESSED_FILL_FLAT

    /** 随进度淡出的白色涟漪 ARGB */
    fun rippleColor(linearProgress: Float, glassMode: Boolean): Int {
        val p = linearProgress.coerceIn(0f, 1f)
        val peak = if (glassMode) RIPPLE_MAX_ALPHA_GLASS else RIPPLE_MAX_ALPHA_FLAT
        val alpha = ((1f - p) * peak * 255f).toInt().coerceIn(0, 255)
        return (alpha shl 24) or 0x00FFFFFF
    }
}