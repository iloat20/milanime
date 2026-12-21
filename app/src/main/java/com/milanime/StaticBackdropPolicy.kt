package com.milanime

/**
 * 液态玻璃「快速连打」静态底图策略（纯 Kotlin，供 GlassBlurWindow 与 JVM 单测共用）。
 *
 * 真机 atrace 显示尾帧大头在系统跨窗口模糊 / GPU 合成等待；每次按键重绘都会让
 * GlassBlurWindow 重新做一遍实时背景模糊。快速连打期间把模糊半径切到 0，改由窗口
 * 背景绘制一张缓存的静态磨砂底图（只生成一次，跨帧复用），停手后再恢复实时模糊，
 * 既保留静止时的真毛玻璃，又避免逐键重复 GPU 模糊。
 */
internal object StaticBackdropPolicy {
    /** 最近一次按键后保持静态底图的时长；略大于常见 100ms 连打间隔，避免按键间来回切换 */
    const val TYPING_FREEZE_MS = 260L

    fun shouldFreeze(frozenRequested: Boolean, radiusPx: Int, windowShown: Boolean): Boolean =
        frozenRequested && windowShown && radiusPx > 0

    fun effectiveBlurRadius(radiusPx: Int, frozen: Boolean): Int =
        if (frozen) 0 else radiusPx.coerceAtLeast(0)
}