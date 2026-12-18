package com.example.miniime

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * 完全离线的中文语音识别封装：
 * - 仅使用 Android 11+ 的 createOnDeviceSpeechRecognizer()，绝不回退到可能联网的 createSpeechRecognizer()；
 * - 识别语言固定 zh-CN，EXTRA_PREFER_OFFLINE=true；
 * - 设备没有离线语音包时直接提示，不启动网络识别。
 * 需要调用方自行确认用户已授予麦克风权限。
 */
class OfflineVoiceInput(
    private val context: Context,
    private val onInfo: (String) -> Unit,
    private val onText: (String) -> Unit
) {
    private companion object {
        const val TAG = "MiniIME"
    }

    private var recognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    fun start(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            onInfo("本机系统版本不支持离线语音（需要 Android 12+）")
            return false
        }
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            onInfo("本机尚未安装离线语音识别包")
            return false
        }
        cancel()
        val sr = try {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } catch (t: Throwable) {
            Log.w(TAG, "创建离线语音识别器失败", t)
            onInfo("无法启动离线语音识别")
            return false
        }
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { onInfo("正在离线识别…") }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                onInfo(errorMessage(error))
                // 避免在系统 RecognitionListener 回调栈内同步 destroy，延后到主线程下一拍
                mainHandler.post { cancel() }
            }
            override fun onResults(results: Bundle?) {
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = list?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                if (text.isNotEmpty()) onText(text) else onInfo("没有识别到内容")
                mainHandler.post { cancel() }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        return try {
            sr.startListening(intent)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "启动离线语音识别失败", t)
            onInfo("离线语音启动失败")
            cancel()
            false
        }
    }

    fun cancel() {
        val sr = recognizer ?: return
        recognizer = null
        try { sr.stopListening() } catch (_: Throwable) {}
        try { sr.cancel() } catch (_: Throwable) {}
        try { sr.destroy() } catch (_: Throwable) {}
    }

    private fun errorMessage(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "麦克风读取失败"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "需要麦克风权限才能使用语音输入"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "离线识别服务不可用（不会切换到联网识别）"
        SpeechRecognizer.ERROR_NO_MATCH -> "没有听清，请重试"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "离线语音识别正忙"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "未检测到说话声"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "本机离线语音包不支持中文"
        else -> "离线语音识别失败（代码 $code）"
    }
}