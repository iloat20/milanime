package com.milanime

import android.content.ComponentCallbacks2

/**
 * 输入法可见性策略（纯函数，可单测）：
 * UI_HIDDEN 只是键盘收起，保留暖缓存，并停止当前展示代际与未执行的长句回填；
 * 不在此处卸载词库/模型缓存，避免再次呼出时冷加载。
 */
object TrimMemoryPolicy {
    fun isHidden(level: Int): Boolean = level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN

    /** 键盘隐藏、进入后台或系统内存吃紧时，回收 native 纯查询缓存（不动学习数据）。 */
    fun shouldTrimNativeCaches(level: Int): Boolean =
        isHidden(level) ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
}
