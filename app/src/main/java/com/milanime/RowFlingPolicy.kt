package com.milanime

/** 折叠候选栏松手惯性：时间驱动的单调三次缓出，精确停在目标槽位，不依赖 OverScroller 的边界/回弹语义。 */
object RowFlingPolicy {
    const val MIN_DURATION_MS = 180
    const val MAX_DURATION_MS = 420
    const val DEFAULT_DURATION_MS = 260

    /** 起步速度与距离匹配（三次缓出初速 3*d/t），并夹在 180~420ms；速度过小直接定格。 */
    fun durationMs(startScroll: Float, targetScroll: Float, velocityPxPerSec: Float): Int {
        val dist = kotlin.math.abs(targetScroll - startScroll)
        val v = kotlin.math.abs(velocityPxPerSec)
        if (dist < 0.5f || v < 120f) return 0
        val ms = (3000f * dist / v).toInt()
        return ms.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
    }

    /** 归一化进度 0..1（夹紧），三次缓出：起步跟手、末段减速到 0。 */
    fun progress(elapsedNs: Long, durationMs: Int): Float {
        if (durationMs <= 0) return 1f
        val t = (elapsedNs / (durationMs * 1_000_000f)).coerceIn(0f, 1f)
        val inv = 1f - t
        return 1f - inv * inv * inv
    }

    fun offset(startScroll: Float, targetScroll: Float, elapsedNs: Long, durationMs: Int): Float {
        val p = progress(elapsedNs, durationMs)
        return startScroll + (targetScroll - startScroll) * p
    }
}
