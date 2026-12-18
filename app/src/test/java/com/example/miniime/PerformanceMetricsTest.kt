package com.example.miniime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceMetricsTest {
    @Test
    fun percentilesUseNearestRank() {
        val m = PerformanceMetrics(capacity = 100)
        for (i in 1..100) m.recordKeyLatency(i.toDouble())
        val s = m.snapshot()
        assertEquals(100, s.keySamples)
        assertEquals(50.0, s.keyP50Ms, 0.0001)
        assertEquals(99.0, s.keyP99Ms, 0.0001)
    }

    @Test
    fun ringBufferKeepsLatestSamples() {
        val m = PerformanceMetrics(capacity = 4)
        m.recordDecode(1.0)
        m.recordDecode(2.0)
        m.recordDecode(3.0)
        m.recordDecode(4.0)
        m.recordDecode(10.0)
        val s = m.snapshot()
        assertEquals(4, s.decodeSamples)
        assertEquals(3.0, s.decodeP50Ms, 0.0001)
        assertEquals(10.0, s.decodeP99Ms, 0.0001)
    }

    @Test
    fun jankRateCountsFramesAboveThreshold() {
        val m = PerformanceMetrics()
        m.recordFrame(8.0)
        m.recordFrame(17.0)
        m.recordFrame(16.0)
        m.recordFrame(33.0)
        val s = m.snapshot()
        assertEquals(4, s.frameSamples)
        assertEquals(0.5, s.jankRate, 0.0001)
        assertTrue(s.frameP99Ms >= 33.0)
    }

    @Test
    fun invalidSamplesAreIgnored() {
        val m = PerformanceMetrics()
        m.recordKeyLatency(Double.NaN)
        m.recordKeyLatency(-1.0)
        m.recordFrame(Double.POSITIVE_INFINITY)
        assertEquals(0, m.snapshot().keySamples)
        assertEquals(0, m.snapshot().frameSamples)
    }
}
