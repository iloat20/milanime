package com.milanime

import android.content.Context
import android.util.Log

/**
 * PhonoP2C 整句候选的异步调度层。
 *
 * - 仅在中文组字态、非敏感输入框、开关开启、arm64 设备且词组拼音足够长时触发；
 * - 输入停 180ms 后在单线程有界队列（16）里推理，结果按「拼音 + 上文」LRU 缓存；
 * - 生成结果回主线程后刷新候选栏，由展示层把候选作为本地专属候选插到引擎候选之前；
 * - 任何失败只记录一次日志并静默降级，不阻塞按键、不影响现有 Rust/TFLite 链路。
 */
class PhonoAssistController(
    context: Context,
    private val host: Host,
) {
    interface Host {
        val destroyed: Boolean
        val chineseMode: Boolean
        val privateInput: Boolean
        val inputSessionToken: Long
        fun phonoEnabled(): Boolean
        fun currentPreeditText(): String
        fun historyContext(): String
        fun mainPost(block: () -> Unit)
        fun mainPostTask(task: Runnable, delayMs: Long)
        fun removeMainCallbacks(runnable: Runnable)
        fun refreshCandidateBar()
        fun logWarn(msg: String, t: Throwable)
    }

    private data class Request(val pinyin: String, val context: String, val key: String, val preedit: String, val token: Long)

    private val appContext = context.applicationContext
    private val worker = EngineExecutor.newModelExecutor("milanime-phono")
    private val cache = object : LinkedHashMap<String, List<String>>(CACHE_LIMIT, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean =
            size > CACHE_LIMIT
    }
    private val lock = Any()
    private var requested: Request? = null
    private var workerRunning = false
    private var pendingRunnable: Runnable? = null
    private var pendingKey: String? = null
    private var inFlightKey: String? = null
    private var failureLogged = false

    /** 主线程调用；返回当前已缓存的 Phono 候选（未就绪时先安排防抖推理并返回空）。 */
    fun wordsFor(preedit: String, context: String): List<String> {
        validate(preedit, context) ?: return emptyList()
        val key = cacheKey(preedit, context)
        cache[key]?.let { return it }
        if (inFlightKey == key) return emptyList()
        schedule(preedit, context, key)
        return emptyList()
    }

    /** 主线程调用；进入展示摘要，缓存变化时用于触发候选栏重绘。 */
    fun versionFor(preedit: String, context: String): Int {
        val key = try { cacheKey(preedit, context) } catch (_: Throwable) { return 0 }
        return cache[key]?.hashCode() ?: 0
    }

    private fun validate(preedit: String, context: String): String? {
        if (host.destroyed || !host.chineseMode || host.privateInput || !host.phonoEnabled()) return null
        if (!PhonoBridge.isArm64Device()) return null
        val py = sanitizePinyin(preedit)
        if (py.length < MIN_PINYIN_CHARS || py.length > MAX_PINYIN_CHARS) return null
        // 只对可完整切分为 3 个及以上合法音节的干净全拼启用；含笔误/简拼的输入交回 Rust/TFLite 纠错链路，
        // PhonoP2C 缺少基础词典时对 typo 会产出伪整句，不能让它干扰纠错候选。
        val syllables = PinyinSegmenter.segmentCount(py)
        if (syllables < MIN_SYLLABLES || syllables > MAX_SYLLABLES) return null
        return py
    }

    private fun cacheKey(preedit: String, context: String): String {
        val py = sanitizePinyin(preedit)
        return py + "\u0000" + context.takeLast(MAX_CONTEXT_CHARS)
    }

    private fun sanitizePinyin(preedit: String): String {
        val sb = StringBuilder(preedit.length)
        for (ch in preedit) {
            when (ch) {
                in 'a'..'z', '\'' -> sb.append(ch)
                in 'A'..'Z' -> sb.append(ch.lowercaseChar())
                else -> {}
            }
        }
        return sb.toString()
    }

    private fun schedule(preedit: String, context: String, key: String) {
        if (pendingKey == key && pendingRunnable != null) return
        pendingRunnable?.let { host.removeMainCallbacks(it) }
        pendingKey = key
        val py = sanitizePinyin(preedit)
        val ctx = context.takeLast(MAX_CONTEXT_CHARS)
        val token = host.inputSessionToken
        val task = Runnable {
            pendingRunnable = null
            pendingKey = null
            if (host.destroyed || !host.chineseMode || host.privateInput || !host.phonoEnabled()) return@Runnable
            if (host.inputSessionToken != token || host.currentPreeditText() != preedit) return@Runnable
            submit(Request(py, ctx, key, preedit, token))
        }
        pendingRunnable = task
        host.mainPostTask(task, DEBOUNCE_MS)
    }

    private fun submit(req: Request) {
        inFlightKey = req.key
        synchronized(lock) {
            requested = req
            if (workerRunning) return
            workerRunning = true
        }
        try {
            worker.execute { drain() }
        } catch (t: Throwable) {
            synchronized(lock) {
                workerRunning = false
                requested = null
            }
            warnOnce("phono submit rejected", t)
        }
    }

    private fun drain() {
        while (true) {
            val req = synchronized(lock) {
                val r = requested
                requested = null
                if (r == null) workerRunning = false
                r
            } ?: break
            if (host.destroyed) continue
            val words: List<String> = try {
                PhonoBridge.generate(appContext, req.pinyin, req.context, MAX_CANDIDATES)
            } catch (t: Throwable) {
                warnOnce("phono generate failed", t)
                emptyList()
            }
            host.mainPost {
                if (host.destroyed) return@mainPost
                if (inFlightKey == req.key) inFlightKey = null
                if (host.inputSessionToken != req.token) return@mainPost
                cache[req.key] = words
                if (host.chineseMode && host.currentPreeditText() == req.preedit) {
                    host.refreshCandidateBar()
                }
            }
        }
    }

    /** 清空当前会话的候选缓存并作废等待中的防抖任务（主线程调用）。 */
    fun clear() {
        pendingRunnable?.let { host.removeMainCallbacks(it) }
        pendingRunnable = null
        pendingKey = null
        inFlightKey = null
        cache.clear()
        synchronized(lock) {
            requested = null
        }
    }

    /** 输入法销毁时调用；不阻塞主线程，原生释放排在已提交任务之后。 */
    fun destroy() {
        clear()
        if (!worker.isShutdown) {
            try {
                worker.execute { PhonoBridge.destroy() }
            } catch (_: Throwable) {
            }
            worker.shutdown()
        }
    }

    private fun warnOnce(msg: String, t: Throwable) {
        if (failureLogged) return
        failureLogged = true
        Log.w(TAG, "$msg: ${PhonoBridge.lastError()}", t)
    }

    companion object {
        private const val TAG = "MilanimePhono"
        private const val DEBOUNCE_MS = 180L
        private const val MIN_PINYIN_CHARS = 4
        private const val MIN_SYLLABLES = 3
        private const val MAX_SYLLABLES = 32
        private const val MAX_PINYIN_CHARS = 96
        private const val MAX_CONTEXT_CHARS = 48
        private const val MAX_CANDIDATES = 3
        private const val CACHE_LIMIT = 16
    }
}
