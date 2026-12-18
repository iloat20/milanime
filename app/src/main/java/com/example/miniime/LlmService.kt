package com.example.miniime

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import java.util.concurrent.Executors

/**
 * 小 LLM 独立推理进程（android:process=":llm"）。
 *
 * 所有原生库加载、GGUF 权重映射与候选打分都在本进程完成；该进程崩溃或被系统回收时，
 * 输入法主进程（ImeService）不受影响，候选立即回落词库/n-gram/整句基线。
 * 通信使用 Messenger（进程内无第三方依赖）：MSG_CONFIG 控制加载/卸载，MSG_SCORE 提交
 * 一次批量打分，MSG_RESULT 回传分数；服务端同一时间最多保留一个待执行请求（背压）。
 */
class LlmService : Service() {
    companion object {
        const val MSG_CONFIG = 1
        const val MSG_SCORE = 2
        const val MSG_CANCEL = 3
        const val MSG_RESULT = 4

        const val KEY_ENABLED = "enabled"
        const val KEY_PATH = "path"
        const val KEY_SEQ = "seq"
        const val KEY_PROMPT = "prompt"
        const val KEY_CANDIDATES = "candidates"
        const val KEY_SCORES = "scores"
    }

    private data class ScoreRequest(val prompt: String, val candidates: Array<String>, val reply: Messenger)

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "MiniIME-llm") }
    private val queue = LlmPendingQueue<ScoreRequest>()
    @Volatile private var handle: Long = 0L
    @Volatile private var latestSeq: Long = -1L
    @Volatile private var wantEnabled = false
    @Volatile private var wantPath: String? = null

    private val handler = Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            MSG_CONFIG -> onConfig(msg)
            MSG_SCORE -> onScore(msg)
            MSG_CANCEL -> cancelPending()
        }
        true
    }
    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun onConfig(msg: Message) {
        val data = msg.data
        val enabled = data.getBoolean(KEY_ENABLED, false)
        val path = data.getString(KEY_PATH)
        wantEnabled = enabled
        wantPath = path
        latestSeq = -1L
        queue.clear()
        worker.execute { applyConfigLocked(enabled, path) }
    }

    private fun applyConfigLocked(enabled: Boolean, path: String?) {
        if (!enabled || path.isNullOrEmpty()) {
            unloadLocked()
            return
        }
        if (!LlmNative.isLoaded) {
            unloadLocked()
            return
        }
        if (handle != 0L && wantPath == path) return
        unloadLocked()
        val h = try {
            LlmNative.nativeLoadModel(path, 512, 2)
        } catch (_: Throwable) { 0L }
        if (h != 0L && wantEnabled && wantPath == path) {
            handle = h
        } else if (h != 0L) {
            try { LlmNative.nativeUnloadModel(h) } catch (_: Throwable) {}
        }
    }

    private fun onScore(msg: Message) {
        val data = msg.data
        val reply = msg.replyTo ?: return
        val seq = data.getLong(KEY_SEQ, -1L)
        val prompt = data.getString(KEY_PROMPT) ?: return
        val candidates = data.getStringArray(KEY_CANDIDATES) ?: return
        if (seq < 0L || candidates.isEmpty()) return
        latestSeq = seq
        queue.offer(seq, ScoreRequest(prompt, candidates, reply)) {
            worker.execute { drain() }
        }
    }

    private fun drain() {
        while (true) {
            val (seq, req) = queue.takeLatest() ?: return
            if (seq != latestSeq || handle == 0L) continue
            val arr = try {
                LlmNative.nativeScoreCandidates(handle, req.prompt, req.candidates)
            } catch (_: Throwable) { null }
            if (arr == null || arr.size != req.candidates.size) continue
            if (latestSeq == seq) {
                val data = Bundle().apply {
                    putLong(KEY_SEQ, seq)
                    putFloatArray(KEY_SCORES, arr)
                }
                val out = Message.obtain(null, MSG_RESULT).apply { this.data = data }
                try { req.reply.send(out) } catch (_: Throwable) {}
            }
        }
    }

    private fun cancelPending() {
        latestSeq = -1L
        queue.clear()
    }

    private fun unloadLocked() {
        val h = handle
        handle = 0L
        if (h != 0L) try { LlmNative.nativeUnloadModel(h) } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        cancelPending()
        worker.execute { unloadLocked() }
        worker.shutdown()
        super.onDestroy()
    }
}