package com.example.miniime

/**
 * 候选栏差分绘制规划器（纯 Kotlin，可 JVM 单测）。
 * 输入旧/新内容槽位与若干标量变化，输出需要重绘的最小脏矩形集合；
 * 光标闪烁不进入这里（由 View 单独 invalidate 光标矩形）。
 */
internal object CandidateDiffPlanner {
    data class Rect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val isEmpty: Boolean get() = right <= left || bottom <= top
        val area: Float get() = if (isEmpty) 0f else (right - left) * (bottom - top)
        fun union(other: Rect): Rect = Rect(
            minOf(left, other.left), minOf(top, other.top),
            maxOf(right, other.right), maxOf(bottom, other.bottom)
        )
        fun intersects(other: Rect): Boolean =
            left < other.right && right > other.left && top < other.bottom && bottom > other.top
        fun inflate(px: Float): Rect = Rect(left - px, top - px, right + px, bottom + px)
    }

    data class Slot(
        val key: String,
        val rect: Rect,
        val text: String = ""
    )

    data class Inputs(
        val slots: List<Slot>,
        val width: Float,
        val height: Float,
        val preedit: String,
        val idle: Boolean,
        val divider: Boolean,
        val glassMode: Boolean,
        val chineseMode: Boolean,
        val density: Float = 1f
    )

    data class Plan(
        val full: Boolean,
        val rects: List<Rect>
    ) {
        val dirtyArea: Float get() = if (full) 0f else rects.sumOf { it.area.toDouble() }.toFloat()
    }

    fun plan(old: Inputs?, new: Inputs, forceFull: Boolean): Plan {
        if (old == null || forceFull || old.width != new.width || old.height != new.height ||
            old.glassMode != new.glassMode || old.chineseMode != new.chineseMode ||
            old.density != new.density
        ) {
            return Plan(true, listOf(Rect(0f, 0f, new.width, new.height)))
        }
        val rects = ArrayList<Rect>(4)
        if (old.preedit != new.preedit) {
            // 拼音行（不含光标）只占顶部一条
            rects += Rect(
                0f, 0f, new.width * 0.78f,
                (CandidateUi.TOP_PAD_DP + CandidateUi.PRE_H_DP + 2f) * new.density
            )
        }
        if (old.idle != new.idle) {
            // 工具栏与候选行切换：该区域需要重绘（仍可只覆盖内容区）
            rects += Rect(0f, 0f, new.width, new.height)
        }
        val oldByKey = old.slots.associateBy { it.key }
        val newByKey = new.slots.associateBy { it.key }
        for ((key, ns) in newByKey) {
            val os = oldByKey[key]
            when {
                os == null -> rects += ns.rect.inflate(4f)
                os.rect != ns.rect -> rects += os.rect.union(ns.rect).inflate(4f)
                os.text != ns.text -> rects += ns.rect.inflate(4f)
            }
        }
        for ((key, os) in oldByKey) {
            if (key !in newByKey) rects += os.rect.inflate(4f)
        }
        if (old.slots.size != new.slots.size || old.divider != new.divider) {
            // 只把分隔线/箭头所在的最右窄条标脏，不扩散到整行
            val right = Rect((new.width * 0.72f).coerceAtLeast(0f), 0f, new.width, new.height)
            if (old.divider != new.divider) rects += right
        }
        // 合并重叠矩形，避免多次 clear/draw
        val merged = ArrayList<Rect>()
        for (r in rects) {
            if (r.isEmpty) continue
            var cur = r
            var i = 0
            while (i < merged.size) {
                if (merged[i].intersects(cur)) {
                    cur = merged.removeAt(i).union(cur)
                    i = 0
                } else i++
            }
            merged += cur
        }
        return Plan(false, merged)
    }
}
