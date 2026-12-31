package com.milanime

/**
 * 进程内最近一次 native 引擎统计快照（由 ImeService 在引擎线程采集后写入）。
 * 只保存计数器/耗时（缓存命中、丢弃、阶段耗时），不保存输入内容；主线程只读文本。
 */
object NativeRuntimeStats {
    @Volatile private var lines: List<String> = emptyList()

    fun update(values: Array<String>) {
        lines = values.toList()
    }

    fun text(): String =
        if (lines.isEmpty()) "native-stats: 尚未采集（引擎未初始化或服务已退出）\n"
        else lines.joinToString("\n", postfix = "\n")
}
