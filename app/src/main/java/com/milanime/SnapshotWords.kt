package com.milanime

/**
 * v0.9.129：JNI 快照数组的只读切片视图。
 * 候选栏/过滤/排序只读候选词，直接复用 native 返回的 Array<String>，不再每键把 40 个词复制进 ArrayList。
 */
class SnapshotWords(
    private val source: Array<String>,
    private val start: Int,
    override val size: Int
) : AbstractList<String>() {
    override fun get(index: Int): String {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("index=$index size=$size")
        return source[start + index]
    }
}
