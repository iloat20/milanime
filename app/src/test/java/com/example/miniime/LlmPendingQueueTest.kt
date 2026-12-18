package com.example.miniime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmPendingQueueTest {
    @Test fun rapidSubmitsCoalesceToLatestSinglePending() {
        val q = LlmPendingQueue<String>()
        var schedules = 0
        val schedule: () -> Unit = { schedules++ }
        assertTrue(q.offer(1, "a", schedule))
        assertTrue(!q.offer(2, "b", schedule))
        assertTrue(!q.offer(3, "c", schedule))
        assertEquals(1, schedules)
        val item = q.takeLatest()
        assertNotNull(item)
        assertEquals(3L, item!!.first)
        assertEquals("c", item.second)
        assertNull(q.takeLatest())
    }

    @Test fun whileWorkerBusyOnlyOneSlotIsKept() {
        val q = LlmPendingQueue<Int>()
        var schedules = 0
        val schedule: () -> Unit = { schedules++ }
        q.offer(10, 10, schedule)
        val running = q.takeLatest()!! // worker 已取走 10 开始执行
        assertEquals(10, running.second)
        // 执行期间连续提交 11..15：只保留 15，且不额外触发 worker 排队
        for (s in 11L..15L) q.offer(s, s.toInt(), schedule)
        assertEquals(1, schedules)
        val next = q.takeLatest()!!
        assertEquals(15, next.second)
        assertNull(q.takeLatest())
    }

    @Test fun staleLowerSequenceIsDropped() {
        val q = LlmPendingQueue<String>()
        var schedules = 0
        val schedule: () -> Unit = { schedules++ }
        q.offer(5, "new", schedule)
        q.offer(4, "old", schedule)
        assertEquals(5L, q.takeLatest()!!.first)
        assertEquals(1, q.dropped)
    }

    @Test fun clearDropsPendingAndNextOfferSchedulesAgain() {
        val q = LlmPendingQueue<String>()
        var schedules = 0
        val schedule: () -> Unit = { schedules++ }
        q.offer(1, "x", schedule)
        q.clear()
        assertNull(q.takeLatest())
        assertTrue(q.offer(2, "y", schedule))
        assertEquals(2, schedules)
        assertEquals("y", q.takeLatest()!!.second)
    }
}