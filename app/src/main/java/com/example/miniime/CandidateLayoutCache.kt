package com.example.miniime

/**
 * 候选栏布局跨帧缓存（纯 Kotlin，可在 JVM 单测中验证）。
 *
 * 候选栏每键都会收到新快照，但槽位几何只由候选文本、空闲态、宽度、密度、字号、
 * 可见槽数决定，与 preedit 文本内容、光标闪烁无关。命中时直接复用上一帧槽位，
 * 不再重新 measureText / 计算分配宽度；候选变化或几何参数变化时只重算一次。
 */
internal class CandidateLayoutCache<T> {
    data class Key(
        val candidates: List<String>,
        val idle: Boolean,
        val inlineActive: Boolean,
        val widthPx: Float,
        val density: Float,
        val candTextSp: Float,
        val maxVisible: Int
    )

    private var key: Key? = null
    private var value: T? = null
    var hits = 0; private set
    var misses = 0; private set

    fun getOrCompute(
        candidates: List<String>,
        idle: Boolean,
        inlineActive: Boolean,
        widthPx: Float,
        density: Float,
        candTextSp: Float,
        maxVisible: Int,
        compute: () -> T
    ): T {
        val k = Key(candidates, idle, inlineActive, widthPx, density, candTextSp, maxVisible)
        if (key == k) {
            @Suppress("UNCHECKED_CAST")
            val cached = value as? T
            if (cached != null) {
                hits++
                return cached
            }
        }
        misses++
        val fresh = compute()
        key = k
        value = fresh
        return fresh
    }

    fun clear() {
        key = null
        value = null
    }
}