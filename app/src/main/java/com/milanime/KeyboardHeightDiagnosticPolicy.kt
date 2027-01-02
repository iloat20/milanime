package com.milanime

/**
 * 输入视图「键盘高度为 0」诊断的稳定判定（纯 Kotlin 可测）。
 *
 * 视图首次测量/过渡布局时，子视图高度短暂为 0 是正常现象；旧实现一看到 0 就 post 诊断条，
 * 结果键盘随后正常布局，红底提示却永久留在面板里并把键区顶高。这里要求连续若干个探针
 * 之后仍稳定为 0 才上报，面板自身还没量出高度时只继续等待，不误报。
 */
object KeyboardHeightDiagnosticPolicy {
    /** 每次探针间隔（ms） */
    const val PROBE_INTERVAL_MS = 150L
    /** 面板已有高度时，至少观察满这么多次探针仍为 0 才上报 */
    const val REQUIRED_STABLE_PROBES = 3
    /** 面板自身高度一直为 0 时最多等待的探针次数，超时放弃（避免常驻定时器） */
    const val MAX_WAITING_PROBES = 6

    enum class Action { HEALTHY, WAIT, REPORT, GIVE_UP }

    fun decide(
        keyboardVisible: Boolean,
        panelHeightPx: Int,
        keyboardHeightPx: Int,
        probesDone: Int,
    ): Action {
        if (!keyboardVisible || keyboardHeightPx > 0) return Action.HEALTHY
        if (panelHeightPx <= 0) {
            return if (probesDone < MAX_WAITING_PROBES) Action.WAIT else Action.GIVE_UP
        }
        return if (probesDone < REQUIRED_STABLE_PROBES) Action.WAIT else Action.REPORT
    }
}
