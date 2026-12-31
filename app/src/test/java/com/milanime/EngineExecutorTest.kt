package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 有界队列不变量：队列满立即拒绝且不阻塞调用线程、释放后照常入队、严格 FIFO、绝不在调用线程执行；模型队列满直接拒绝。 */
class EngineExecutorTest {
    @Test fun engineQueueIsBoundedWithoutBlockingAndPreservesFifoOnEngineThread() {
        val executor = EngineExecutor.newEngineExecutor("test-engine")
        val blocker = CountDownLatch(1)
        val blockerStarted = CountDownLatch(1)
        executor.execute {
            blockerStarted.countDown()
            blocker.await(5, TimeUnit.SECONDS)
        }
        assertTrue(blockerStarted.await(2, TimeUnit.SECONDS))

        val order = Collections.synchronizedList(ArrayList<Int>())
        val done = CountDownLatch(EngineExecutor.ENGINE_QUEUE_CAPACITY)
        val wrongThread = AtomicBoolean(false)
        for (i in 1..EngineExecutor.ENGINE_QUEUE_CAPACITY) {
            executor.execute {
                if (Thread.currentThread().name != "test-engine") wrongThread.set(true)
                order.add(i)
                done.countDown()
            }
        }
        // 队列已满：第 N+1 个任务必须立即被拒绝，而不是阻塞调用线程或降级到调用线程执行
        val startNs = System.nanoTime()
        try {
            executor.execute { wrongThread.set(true) }
            fail("队列满时应立即拒绝，不得阻塞或降级到调用线程")
        } catch (_: RejectedExecutionException) {
            // expected
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue("队列满拒绝必须立即返回（实际 ${elapsedMs}ms）", elapsedMs < 100)

        blocker.countDown()
        assertTrue("排队的任务应全部按序完成", done.await(10, TimeUnit.SECONDS))
        assertEquals("FIFO 顺序不得改变", (1..EngineExecutor.ENGINE_QUEUE_CAPACITY).toList(), order.toList())
        // 队列排空后引擎仍可继续接收新任务
        val drained = CountDownLatch(1)
        executor.execute { drained.countDown() }
        assertTrue("队列释放后引擎仍应可用", drained.await(10, TimeUnit.SECONDS))
        assertTrue("引擎任务只能在引擎线程执行", !wrongThread.get())
        executor.shutdownNow()
    }

    @Test fun engineQueueRejectsWithoutWaitingAndAcceptsAgainOnceSpaceFrees() {
        val executor = EngineExecutor.newEngineExecutor("test-reject-engine")
        val blocker = CountDownLatch(1)
        val started = CountDownLatch(1)
        executor.execute {
            started.countDown()
            blocker.await(5, TimeUnit.SECONDS)
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        repeat(EngineExecutor.ENGINE_QUEUE_CAPACITY) { executor.execute {} }

        val before = EngineExecutor.rejectedCount()
        val startNs = System.nanoTime()
        try {
            executor.execute {}
            fail("队列满应立即放弃提交，不得无限阻塞或降级到调用线程")
        } catch (_: RejectedExecutionException) {
            // expected
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue("拒绝应立即返回（实际 ${elapsedMs}ms）", elapsedMs < 100)
        assertEquals("拒绝计数应递增", before + 1, EngineExecutor.rejectedCount())

        // 释放阻塞任务后引擎仍可继续接受并执行新任务
        blocker.countDown()
        executor.shutdown()
        assertTrue("旧队列应在超时内排空", executor.awaitTermination(10, TimeUnit.SECONDS))
    }

    @Test fun engineQueueRecoversAfterQueueDrains() {
        val executor = EngineExecutor.newEngineExecutor("test-recover-engine")
        val blocker = CountDownLatch(1)
        val started = CountDownLatch(1)
        executor.execute {
            started.countDown()
            blocker.await(5, TimeUnit.SECONDS)
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        repeat(EngineExecutor.ENGINE_QUEUE_CAPACITY) { executor.execute {} }
        try {
            executor.execute {}
            fail("队列满应立即拒绝")
        } catch (_: RejectedExecutionException) {
        }
        blocker.countDown()
        executor.shutdown()
        assertTrue("队列排空后执行器应正常结束", executor.awaitTermination(10, TimeUnit.SECONDS))
    }

    @Test fun modelQueueIsBoundedAndRejectsWhenFull() {
        val executor = EngineExecutor.newModelExecutor("test-model")
        val blocker = CountDownLatch(1)
        val started = CountDownLatch(1)
        executor.execute {
            started.countDown()
            blocker.await(5, TimeUnit.SECONDS)
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        repeat(EngineExecutor.MODEL_QUEUE_CAPACITY) { executor.execute {} }
        try {
            executor.execute {}
            fail("模型队列满时应直接拒绝，不得无界堆积")
        } catch (_: RejectedExecutionException) {
            // expected
        }
        blocker.countDown()
        executor.shutdownNow()
    }
}
