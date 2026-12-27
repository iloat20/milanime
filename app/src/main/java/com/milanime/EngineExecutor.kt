package com.milanime

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 输入法后台执行器策略：
 * - 引擎会话线程必须固定单线程（native Session 为 thread_local），队列有界；
 * - 队列满时对提交方短时等待空位（最多 [ENGINE_ENQUEUE_TIMEOUT_MS]），保持 FIFO 且绝不降级到调用线程执行；
 *   超时直接抛 [RejectedExecutionException] 放弃本次提交，由调用方记录并恢复 UI，绝不无限阻塞主线程；
 * - 低优先级模型推理队列有界且直接拒绝，由调用方限流/跳过。
 */
object EngineExecutor {
    const val ENGINE_QUEUE_CAPACITY = 256
    const val MODEL_QUEUE_CAPACITY = 16
    /** 队列满时提交方最多等待空位的毫秒数；超时放弃本次入队，不无限阻塞主线程 */
    const val ENGINE_ENQUEUE_TIMEOUT_MS = 200L

    fun newEngineExecutor(threadName: String = "milanime-engine"): ThreadPoolExecutor {
        val handler = RejectedExecutionHandler { rejected, executor ->
            if (executor.isShutdown || executor.isTerminated) {
                throw RejectedExecutionException("$threadName 已关闭")
            }
            if (Thread.currentThread().name == threadName) {
                // 同线程嵌套提交：直接在引擎线程执行，避免自我阻塞死锁
                rejected.run()
                return@RejectedExecutionHandler
            }
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ENGINE_ENQUEUE_TIMEOUT_MS)
            while (!executor.isShutdown) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) {
                    throw RejectedExecutionException("$threadName 队列已满，等待 ${ENGINE_ENQUEUE_TIMEOUT_MS}ms 超时")
                }
                try {
                    val waitMs = minOf(50L, maxOf(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs)))
                    if (executor.queue.offer(rejected, waitMs, TimeUnit.MILLISECONDS)) return@RejectedExecutionHandler
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw RejectedExecutionException("等待引擎队列时被中断")
                }
            }
            throw RejectedExecutionException("$threadName 已关闭")
        }
        return ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(ENGINE_QUEUE_CAPACITY),
            ThreadFactory { r -> Thread(r, threadName) },
            handler
        )
    }

    fun newModelExecutor(threadName: String = "milanime-correct"): ThreadPoolExecutor =
        ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(MODEL_QUEUE_CAPACITY),
            ThreadFactory { r -> Thread(r, threadName) },
            ThreadPoolExecutor.AbortPolicy()
        )
}