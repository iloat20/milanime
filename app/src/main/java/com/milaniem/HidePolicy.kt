package com.milaniem

/**
 * 隐藏键盘时间窗状态机：
 * 用户点收起后仅在 [SUPPRESS_WINDOW_MS] 内拦截系统/应用立刻重拉 onStartInputView（再次隐藏并忽略），
 * 时间窗过期或用户真实交互（按键/选词/打开设置/打开剪贴板）后自动放行，绝不永久锁死。
 */
object HidePolicy {
    const val SUPPRESS_WINDOW_MS = 420L
    @Volatile private var hiddenAtMs = Long.MIN_VALUE
    /** 可注入时钟便于单测控制时间窗；默认单调时钟，与系统墙上时间调整无关。 */
    @Volatile var clockMs: () -> Long = { System.nanoTime() / 1_000_000L }

    fun onUserHide() { hiddenAtMs = clockMs() }
    fun shouldSuppressStartView(): Boolean {
        val t = hiddenAtMs
        if (t == Long.MIN_VALUE) return false
        val elapsed = clockMs() - t
        if (elapsed < 0L || elapsed > SUPPRESS_WINDOW_MS) {
            hiddenAtMs = Long.MIN_VALUE
            return false
        }
        return true
    }
    fun onUserInteraction() { hiddenAtMs = Long.MIN_VALUE }
    fun resetForTest() { hiddenAtMs = Long.MIN_VALUE }
}
