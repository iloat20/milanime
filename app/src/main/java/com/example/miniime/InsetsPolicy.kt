package com.example.miniime

/**
 * Insets 刷新闸门：系统在弹出/收起或导航栏过渡期间会连续派发 Insets。
 * 动画进行中只记录“需要最终刷新”，不立即改 padding，避免每帧触发整棵输入视图重排；
 * 动画结束后再补一次最终值。
 */
internal class InsetsRefreshGate {
    var activeAnimations: Int = 0
        private set
    private var pending = false

    fun onAnimationStart() {
        activeAnimations++
    }

    /** 返回 true 表示当前可以立即刷新；false 表示已挂起，等动画结束统一刷新 */
    fun onInsetsApply(): Boolean {
        if (activeAnimations > 0) {
            pending = true
            return false
        }
        return true
    }

    /** 返回 true 表示所有动画已结束且有一笔挂起的刷新需要执行 */
    fun onAnimationEnd(): Boolean {
        if (activeAnimations > 0) activeAnimations--
        if (activeAnimations == 0 && pending) {
            pending = false
            return true
        }
        return false
    }
}

/**
 * 计算底部避让 padding：
 * 系统占用的底部高度取窗口重叠量、窗口 Insets、WindowMetrics 与系统资源值的最大值；
 * 窗口已被系统抬高（overlap）的部分不重复叠加，只补差额，最后加上统一抬升量。
 */
internal fun bottomPaddingPx(
    overlap: Int,
    navInset: Int,
    sysNav: Int,
    navRes: Int,
    liftPx: Int,
): Int {
    val systemBottom = maxOf(overlap, navInset, sysNav, navRes)
    return (systemBottom - overlap).coerceAtLeast(0) + liftPx
}
