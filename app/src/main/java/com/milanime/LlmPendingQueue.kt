package com.milanime

/**
 * 小 LLM 异步重排的单飞背压队列（纯 Kotlin，可在 JVM 单测中验证）。
 *
 * 约束：同一时间最多只有 1 个正在执行 + 1 个待执行；执行期间新提交的请求直接覆盖
 * 待执行槽位（只保留序号最大者），过时请求不排队、不占用 worker 线程。模型慢时
 * 输入不被拖住，也不会在快速连打后积压一串已过时的重排任务。
 */
internal class LlmPendingQueue<T : Any> {
    private val lock = Any()
    private var pending: Pair<Long, T>? = null
    private var scheduled = false
    var dropped = 0; private set
    /** 被同槽位覆盖（coalesce）次数；当前仅作诊断计数，暂未在生产/测试中读取，保留以便后续挂指标 */
    var coalesced = 0; private set

    /** 提交请求；如果 worker 尚未被唤醒则由调用方安排一次 drain。返回是否安排了新 drain。 */
    fun offer(seq: Long, item: T, schedule: () -> Unit): Boolean {
        var needSchedule = false
        synchronized(lock) {
            val old = pending
            if (old != null) {
                if (old.first != seq) coalesced++
                if (seq < old.first) {
                    dropped++
                    return false
                }
            }
            pending = seq to item
            if (!scheduled) {
                scheduled = true
                needSchedule = true
            }
        }
        if (needSchedule) schedule()
        return needSchedule
    }

    /** worker 侧取出最新的待执行项；没有则返回 null 并释放调度标记。 */
    fun takeLatest(): Pair<Long, T>? {
        synchronized(lock) {
            val item = pending
            pending = null
            if (item == null) scheduled = false
            return item
        }
    }

    fun clear() {
        synchronized(lock) {
            pending = null
            // 复位调度标记：清空后下一次 offer 必须能重新安排一次 drain，
            // 否则待执行槽位会一直挂起、worker 不再被唤醒。
            scheduled = false
        }
    }
}