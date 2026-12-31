package com.milanime

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 输入法后台执行器策略：
 * - 引擎会话线程必须固定单线程（native Session 为 thread_local），队列有界；
 * - 队列满时不阻塞调用线程（尤其主线程），直接抛 [RejectedExecutionException] 由调用方记录并恢复 UI；
 *   不再用 200ms 自旋等待空位，避免主线程被队列反压拖慢或触发 ANR；
 * - 同线程嵌套提交（引擎线程内再投递）直接在当前引擎线程执行，避免自我阻塞死锁；
 * - 低优先级模型推理队列有界且直接拒绝，由调用方限流/跳过。
 */
object EngineExecutor {
    /**
     * 引擎队列容量：任务很小（闭包 + 少量字符串），512 足以覆盖正常连打；
     * 队列满说明引擎线程异常卡顿，此时拒绝新任务比阻塞主线程更安全。
     */
    const val ENGINE_QUEUE_CAPACITY = 512
    const val MODEL_QUEUE_CAPACITY = 16
    /** 历史常量保留用于诊断/兼容：提交方不再阻塞等待，值恒为 0ms。 */
    const val ENGINE_ENQUEUE_TIMEOUT_MS = 0L

    private val rejectedTasks = AtomicLong(0)

    /** 进程内因队列满被拒绝的引擎任务累计数（仅观测，不含输入内容）。 */
    fun rejectedCount(): Long = rejectedTasks.get()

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
            rejectedTasks.incrementAndGet()
            throw RejectedExecutionException("$threadName 队列已满（容量 $ENGINE_QUEUE_CAPACITY），未阻塞提交线程")
        }
        return ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(ENGINE_QUEUE_CAPACITY),
            ThreadFactory { r -> Thread(r, threadName) },
            handler
        )
    }

    fun newModelExecutor(threadName: String = "milanime-correction"): ThreadPoolExecutor =
        ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(MODEL_QUEUE_CAPACITY),
            ThreadFactory { r -> Thread(r, threadName) },
            ThreadPoolExecutor.AbortPolicy()
        )
}
