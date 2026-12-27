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

/** 有界队列不变量：队列满短时等待后超时拒绝、释放后照常入队、严格 FIFO、绝不在调用线程执行；模型队列满直接拒绝。 */
class EngineExecutorTest {
    @Test fun engineQueueIsBoundedWithBackpressureAndPreservesFifoOnEngineThread() {
        val executor = EngineExecutor.newEngineExecutor("test-engine")
        val blocker = CountDownLatch(1)
        val blockerStarted = CountDownLatch(1)
        executor.execute {
            blockerStarted.countDown()
            blocker.await(5, TimeUnit.SECONDS)
        }
        assertTrue(blockerStarted.await(2, TimeUnit.SECONDS))

        val total = EngineExecutor.ENGINE_QUEUE_CAPACITY + 1
        val done = CountDownLatch(total)
        val order = Collections.synchronizedList(ArrayList<Int>())
        val wrongThread = AtomicBoolean(false)
        for (i in 1..EngineExecutor.ENGINE_QUEUE_CAPACITY) {
            executor.execute {
                if (Thread.currentThread().name != "test-engine") wrongThread.set(true)
                order.add(i)
                done.countDown()
            }
        }
        // 队列已满：第 257 个任务提交方必须阻塞等待空位，而不是丢弃或降级到调用线程执行
        val submitter = Thread {
            executor.execute {
                if (Thread.currentThread().name != "test-engine") wrongThread.set(true)
                order.add(EngineExecutor.ENGINE_QUEUE_CAPACITY + 1)
                done.countDown()
            }
        }
        submitter.start()
        Thread.sleep(150)
        assertTrue("队列满时提交方应有界阻塞", submitter.isAlive)
        blocker.countDown()
        assertTrue("全部任务必须完成，不得丢弃", done.await(10, TimeUnit.SECONDS))
        submitter.join(2000)
        assertTrue("释放空位后提交方应返回", !submitter.isAlive)
        assertTrue("引擎任务只能在引擎线程执行", !wrongThread.get())
        assertEquals("FIFO 顺序不得改变", (1..EngineExecutor.ENGINE_QUEUE_CAPACITY + 1).toList(), order.toList())
        executor.shutdownNow()
    }

    @Test fun engineQueueRejectsAfterTimeoutAndAcceptsAgainOnceSpaceFrees() {
        val executor = EngineExecutor.newEngineExecutor("test-timeout-engine")
        val blocker = CountDownLatch(1)
        val started = CountDownLatch(1)
        executor.execute {
            started.countDown()
            blocker.await(5, TimeUnit.SECONDS)
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        repeat(EngineExecutor.ENGINE_QUEUE_CAPACITY) { executor.execute {} }

        val startNs = System.nanoTime()
        try {
            executor.execute {}
            fail("队列满且等待超时后应放弃提交，不得无限阻塞或降级到调用线程")
        } catch (_: RejectedExecutionException) {
            // expected
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue("超时等待应符合配置上限（实际 ${elapsedMs}ms）", elapsedMs >= EngineExecutor.ENGINE_ENQUEUE_TIMEOUT_MS - 20)
        assertTrue("超时后应立即返回（实际 ${elapsedMs}ms）", elapsedMs < EngineExecutor.ENGINE_ENQUEUE_TIMEOUT_MS + 1500)

        // 释放阻塞任务后引擎仍可继续接受并执行新任务
        blocker.countDown()
        val afterTimeout = CountDownLatch(1)
        val ranOnEngineThread = AtomicBoolean(false)
        executor.execute {
            ranOnEngineThread.set(Thread.currentThread().name == "test-timeout-engine")
            afterTimeout.countDown()
        }
        assertTrue("超时放弃后引擎仍应可用", afterTimeout.await(10, TimeUnit.SECONDS))
        assertTrue("后续任务必须在引擎线程执行", ranOnEngineThread.get())
        executor.shutdownNow()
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