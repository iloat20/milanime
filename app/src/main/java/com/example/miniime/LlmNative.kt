package com.example.miniime

import android.util.Log

/** 可选小 LLM 增强包的原生库（libminiime_llm.so，llama.cpp CPU 推理，完全离线）。 */
object LlmNative {
    private const val TAG = "MiniIME"
    private const val LIB_NAME = "miniime_llm"

    val isLoaded: Boolean = try {
        System.loadLibrary(LIB_NAME)
        Log.i(TAG, "loadLibrary lib$LIB_NAME.so ok")
        true
    } catch (t: Throwable) {
        Log.w(TAG, "loadLibrary lib$LIB_NAME.so unavailable", t)
        false
    }

    external fun nativeLoadModel(path: String, nCtx: Int, threads: Int): Long
    external fun nativeScoreCandidates(handle: Long, prompt: String, candidates: Array<String>): FloatArray
    external fun nativeUnloadModel(handle: Long)
}
