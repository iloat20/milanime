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
 * - 队列满时对提交方施加有界背压（阻塞等待空位），保证按键/选词 FIFO 不丢，且绝不降级到调用线程执行；
 * - 低优先级模型推理队列有界且直接拒绝，由调用方限流/跳过。
 */
object EngineExecutor {
    const val ENGINE_QUEUE_CAPACITY = 256
    const val MODEL_QUEUE_CAPACITY = 16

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
            while (!executor.isShutdown) {
                try {
                    if (executor.queue.offer(rejected, 50, TimeUnit.MILLISECONDS)) return@RejectedExecutionHandler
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