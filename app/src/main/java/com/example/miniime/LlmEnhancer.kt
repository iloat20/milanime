package com.example.miniime

import android.os.Handler
import java.util.concurrent.Executors

/**
 * 小 LLM 增强包调度器：独立单线程 MiniIME-llm 负责模型加载与候选择优打分。
 * 只在普通输入框停顿后异步触发；按键不等待，结果按请求序号丢弃过期回调；不记录输入内容。
 *
 * 背压：worker 执行一次打分期间，后续提交只覆盖唯一待执行槽位（[LlmPendingQueue]），
 * 不会把快速连打产生的过时重排任务堆进线程池；模型慢但输入不排队。
 */
class LlmEnhancer(private val mainHandler: Handler, private val onResult: (Long, List<Float>) -> Unit) {
    private data class Request(val seq: Long, val prompt: String, val candidates: List<String>)

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "MiniIME-llm") }
    private val queue = LlmPendingQueue<Request>()
    @Volatile private var handle: Long = 0L
    @Volatile private var latestSeq: Long = -1L
    @Volatile private var wantEnabled = false
    @Volatile private var wantModelPath: String? = null
    @Volatile var state: String = "off"
        private set

    fun configure(enabled: Boolean, modelPath: String?) {
        wantEnabled = enabled
        wantModelPath = modelPath
        latestSeq = -1L
        queue.clear()
        worker.execute {
            if (!enabled || modelPath.isNullOrEmpty() || !LlmNative.isLoaded) {
                unloadLocked()
                state = if (enabled && modelPath.isNullOrEmpty()) "no_pack" else if (enabled && !LlmNative.isLoaded) "native_unavailable" else "off"
                return@execute
            }
            if (handle != 0L && wantModelPath == modelPath) {
                state = "ready"
                return@execute
            }
            unloadLocked()
            state = "loading"
            val h = try {
                LlmNative.nativeLoadModel(modelPath, 512, 2)
            } catch (_: Throwable) { 0L }
            if (h != 0L && wantEnabled && wantModelPath == modelPath) {
                handle = h
                state = "ready"
            } else {
                if (h != 0L) try { LlmNative.nativeUnloadModel(h) } catch (_: Throwable) {}
                state = if (h == 0L) "load_failed" else "off"
            }
        }
    }

    /** 提交一次停顿后重排；队列中最多保留一个最新请求，旧请求被直接覆盖丢弃。 */
    fun submit(seq: Long, prompt: String, candidates: List<String>) {
        latestSeq = seq
        queue.offer(seq, Request(seq, prompt, candidates)) {
            worker.execute { drain() }
        }
    }

    private fun drain() {
        while (true) {
            val (seq, req) = queue.takeLatest() ?: return
            if (seq != latestSeq || handle == 0L) continue
            val arr = try {
                LlmNative.nativeScoreCandidates(handle, req.prompt, req.candidates.toTypedArray())
            } catch (_: Throwable) { null }
            if (arr == null || arr.size != req.candidates.size) continue
            val scores = arr.toList()
            if (latestSeq == seq) {
                mainHandler.post { if (latestSeq == seq) onResult(seq, scores) }
            }
        }
    }

    fun cancel() {
        latestSeq = -1L
        queue.clear()
    }

    fun shutdown() {
        latestSeq = -1L
        queue.clear()
        worker.execute { unloadLocked(); state = "off" }
        worker.shutdown()
    }

    private fun unloadLocked() {
        val h = handle
        handle = 0L
        if (h != 0L) try { LlmNative.nativeUnloadModel(h) } catch (_: Throwable) {}
    }
}