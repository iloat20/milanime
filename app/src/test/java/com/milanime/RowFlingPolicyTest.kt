package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RowFlingPolicyTest {
    @Test fun flingIsMonotonicDeceleratesAndStopsExactlyAtTarget() {
        val start = 120f
        val target = 380f
        val dur = RowFlingPolicy.durationMs(start, target, 2400f)
        assertTrue(dur in RowFlingPolicy.MIN_DURATION_MS..RowFlingPolicy.MAX_DURATION_MS)
        var prev = start
        for (ms in 0..dur step 8) {
            val v = RowFlingPolicy.offset(start, target, ms * 1_000_000L, dur)
            assertTrue("惯性必须单调向目标移动", v >= prev - 0.001f)
            assertTrue(v <= target + 0.001f)
            prev = v
        }
        assertEquals("时间到必须精确落位", target, RowFlingPolicy.offset(start, target, dur * 1_000_000L, dur), 0.001f)
        // 停住后不再移动（无回弹/二次吸附）
        assertEquals(target, RowFlingPolicy.offset(start, target, (dur + 500) * 1_000_000L, dur), 0.001f)
        val tail = RowFlingPolicy.offset(start, target, (dur - 16) * 1_000_000L, dur)
        assertTrue("末段应明显减速收尾", target - tail < (target - start) * 0.02f)
    }

    @Test fun reverseAndTinyVelocityCases() {
        assertEquals(120f, RowFlingPolicy.offset(380f, 120f, 999_000_000L, 200) , 0.001f)
        assertEquals("速度过小直接定格不启动动画", 0, RowFlingPolicy.durationMs(100f, 200f, 80f))
        assertEquals("距离过小直接定格", 0, RowFlingPolicy.durationMs(200f, 200.2f, 3000f))
    }
}
