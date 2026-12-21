package com.milanime

/**
 * 液态玻璃「快速连打」模糊刷新节流策略（纯 Kotlin，供 GlassBlurWindow 与 JVM 单测共用）。
 *
 * 真实背景模糊完全交给系统跨窗口模糊（`Window.setBackgroundBlurRadius`），不再缓存或复用静态底图。
 * 快速连打期间临时暂停实时模糊刷新（有效模糊半径切到 0），停手后再恢复实时模糊：
 * 把逐键重绘期间的模糊重算频率降为 0，同时保持静止状态的真实毛玻璃观感。
 */
internal object BlurRefreshPolicy {
    /** 最近一次按键后保持暂停实时模糊的时长；略大于常见 100ms 连打间隔，避免按键间来回切换 */
    const val TYPING_SUSPEND_MS = 260L

    fun shouldSuspendLiveBlur(suspendRequested: Boolean, radiusPx: Int, windowShown: Boolean): Boolean =
        suspendRequested && windowShown && radiusPx > 0

    fun effectiveBlurRadius(radiusPx: Int, suspended: Boolean): Int =
        if (suspended) 0 else radiusPx.coerceAtLeast(0)
}