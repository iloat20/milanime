package com.example.miniime

import android.content.ComponentCallbacks2

/**
 * 输入法内存/可见性策略（纯函数，可单测）：
 * - UI_HIDDEN 只是键盘收起：保留暖缓存，但停止候选后的异步工作；
 * - 只有真实运行内存压力（RUNNING_MODERATE/LOW/CRITICAL、BACKGROUND、COMPLETE）才释放小 LLM 模型；
 * - 之后窗口再次可见时按需重新加载，失败自动回落基线候选。
 */
object TrimMemoryPolicy {
    fun isHidden(level: Int): Boolean = level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN

    fun shouldReleaseLlm(level: Int): Boolean {
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return false
        return level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
    }
}
