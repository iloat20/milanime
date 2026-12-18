package com.example.miniime

import org.junit.Assert.assertEquals
import org.junit.Test

class CandidateLayoutCacheTest {
    @Test fun sameLayoutKeyReusesCachedGeometry() {
        val cache = CandidateLayoutCache<List<String>>()
        var computes = 0
        fun get(cands: List<String>, idle: Boolean = false, maxVisible: Int = 5): List<String> =
            cache.getOrCompute(cands, idle, false, 1080f, 3f, 17.5f, maxVisible) {
                computes++
                cands
            }

        val first = get(listOf("你好", "拟好"))
        val second = get(listOf("你好", "拟好"))
        assertEquals(first, second)
        assertEquals(1, computes)
        assertEquals(1, cache.hits)
    }

    @Test fun candidateChangeOrGeometryChangeRecomputes() {
        val cache = CandidateLayoutCache<Int>()
        var computes = 0
        fun get(cands: List<String>, maxVisible: Int = 5): Int =
            cache.getOrCompute(cands, false, false, 1080f, 3f, 17.5f, maxVisible) {
                computes++
                computes
            }

        assertEquals(1, get(listOf("看")))
        assertEquals(2, get(listOf("看", "开"))) // 候选变化
        assertEquals(2, get(listOf("看", "开"))) // 相同 key 命中
        assertEquals(3, get(listOf("看", "开"), maxVisible = 3)) // 几何参数变化
        assertEquals(3, cache.misses)
    }

    @Test fun clearForcesNextFrameRecompute() {
        val cache = CandidateLayoutCache<String>()
        var computes = 0
        val compute = {
            computes++
            "geom"
        }
        cache.getOrCompute(listOf("a"), false, false, 100f, 2f, 16f, 5, compute)
        cache.clear()
        cache.getOrCompute(listOf("a"), false, false, 100f, 2f, 16f, 5, compute)
        assertEquals(2, computes)
    }
}