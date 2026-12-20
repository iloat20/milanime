package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Test

class PerformanceMetricsV09122Test {
    @Test fun frameP90AndP99UseNearestRank() {
        val m = PerformanceMetrics(capacity = 100)
        for (i in 1..100) m.recordFrame(i.toDouble(), 16.67)
        val s = m.snapshot()
        assertEquals(90.0, s.frameP90Ms, 0.0001)
        assertEquals(99.0, s.frameP99Ms, 0.0001)
    }

    @Test fun refreshRateAwareJankBudget() {
        assertEquals(16.6667, PerformanceMetrics.frameBudgetMs(60f), 0.01)
        assertEquals(8.3333, PerformanceMetrics.frameBudgetMs(120f), 0.01)
        assertEquals(16.6667, PerformanceMetrics.frameBudgetMs(Float.NaN), 0.01)
        val m = PerformanceMetrics()
        val budget = PerformanceMetrics.frameBudgetMs(120f)
        m.recordFrame(7.0, budget)
        m.recordFrame(9.0, budget)
        assertEquals(0.5, m.snapshot().jankRate, 0.0001)
    }
}
