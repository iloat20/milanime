package com.milaniem

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger

/**
 * 小 LLM 增强包客户端（运行在输入法主进程）。
 *
 * 只负责绑定独立 :llm 推理进程（[LlmService]）并转发配置/候选请求；主进程不加载
 * libmilaniem_llm.so（原生库名待主代理随 .so 重命名后同步）、不映射 GGUF 权重。推理进程崩溃或被回收时，回调断开并标记
 * unavailable，输入法候选继续走原有词库/n-gram/整句基线，不受影响。
 * 请求序号过期结果在客户端与服务端双重丢弃；服务端最多保留一个待执行请求。
 */
class LlmEnhancer(
    context: Context,
    private val mainHandler: Handler,
    private val onResult: (Long, List<Float>) -> Unit
) {
    private val appContext = context.applicationContext
    @Volatile private var latestSeq: Long = -1L
    @Volatile private var wantEnabled = false
    @Volatile private var wantPath: String? = null
    @Volatile private var serviceMessenger: Messenger? = null
    private var bound = false
    private var shutdownCalled = false
    @Volatile var state: String = "off"
        private set

    private val incoming = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.what == LlmService.MSG_RESULT) {
            val data = msg.data
            val seq = data.getLong(LlmService.KEY_SEQ, -1L)
            val scores = data.getFloatArray(LlmService.KEY_SCORES)
            if (scores != null && seq == latestSeq) {
                mainHandler.post { if (seq == latestSeq) onResult(seq, scores.toList()) }
            }
        }
        true
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) {
                state = "unavailable"
                releaseBinding(stop = true)
                return
            }
            bound = true
            serviceMessenger = Messenger(service)
            val enabled = wantEnabled
            val path = wantPath
            if (enabled && !path.isNullOrEmpty()) {
                state = "ready"
                sendConfig(true, path)
            } else {
                sendConfig(false, null)
                releaseBinding(stop = true)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // 推理进程崩溃或被杀：仅标记不可用，主进程键盘保持可用
            serviceMessenger = null
            state = "unavailable"
            releaseBinding(stop = true)
        }

        override fun onBindingDied(name: ComponentName?) {
            serviceMessenger = null
            state = "unavailable"
            releaseBinding(stop = true)
        }

        override fun onNullBinding(name: ComponentName?) {
            serviceMessenger = null
            state = "unavailable"
            releaseBinding(stop = true)
        }
    }

    fun configure(enabled: Boolean, modelPath: String?) {
        if (shutdownCalled) return
        wantEnabled = enabled
        wantPath = modelPath
        latestSeq = -1L
        if (!enabled || modelPath.isNullOrEmpty()) {
            sendConfig(false, null)
            releaseBinding(stop = true)
            state = if (enabled && modelPath.isNullOrEmpty()) "no_pack" else "off"
            return
        }
        if (serviceMessenger != null) {
            state = "ready"
            sendConfig(true, modelPath)
            return
        }
        state = "connecting"
        if (!bound) bindLlmProcess()
    }

    private fun bindLlmProcess() {
        if (shutdownCalled || bound) return
        val intent = Intent(appContext, LlmService::class.java)
        bound = try {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (_: Throwable) {
            state = "unavailable"
            false
        }
    }

    /** 提交一次停顿后重排；只转发最新请求，过期序号不进入推理进程。 */
    fun submit(seq: Long, prompt: String, candidates: List<String>) {
        if (shutdownCalled || !wantEnabled) return
        latestSeq = seq
        val messenger = serviceMessenger ?: return
        val data = Bundle().apply {
            putLong(LlmService.KEY_SEQ, seq)
            putString(LlmService.KEY_PROMPT, prompt)
            putStringArray(LlmService.KEY_CANDIDATES, candidates.toTypedArray())
        }
        val msg = Message.obtain(null, LlmService.MSG_SCORE).apply {
            this.data = data
            replyTo = incoming
        }
        try {
            messenger.send(msg)
        } catch (_: Throwable) {
            serviceMessenger = null
            state = "unavailable"
        }
    }

    fun cancel() {
        latestSeq = -1L
        val messenger = serviceMessenger ?: return
        try {
            messenger.send(Message.obtain(null, LlmService.MSG_CANCEL))
        } catch (_: Throwable) {}
    }

    fun shutdown() {
        shutdownCalled = true
        wantEnabled = false
        latestSeq = -1L
        cancel()
        sendConfig(false, null)
        releaseBinding(stop = true)
        state = "off"
    }

    private fun sendConfig(enabled: Boolean, path: String?) {
        val messenger = serviceMessenger ?: return
        val data = Bundle().apply {
            putBoolean(LlmService.KEY_ENABLED, enabled)
            if (path != null) putString(LlmService.KEY_PATH, path)
        }
        try {
            messenger.send(Message.obtain(null, LlmService.MSG_CONFIG).apply { this.data = data })
        } catch (_: Throwable) {
            serviceMessenger = null
            state = "unavailable"
        }
    }

    private fun releaseBinding(stop: Boolean) {
        if (bound) {
            try { appContext.unbindService(connection) } catch (_: Throwable) {}
            bound = false
        }
        serviceMessenger = null
        if (stop) {
            try { appContext.stopService(Intent(appContext, LlmService::class.java)) } catch (_: Throwable) {}
        }
    }
}