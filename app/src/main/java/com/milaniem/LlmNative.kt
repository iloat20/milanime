package com.milaniem

import android.util.Log

/** 可选小 LLM 增强包的原生库（libmilaniem_llm.so，llama.cpp CPU 推理，完全离线；库名待主代理随 .so 重命名后同步）。 */
object LlmNative {
    private const val TAG = "milaniem"
    private const val LIB_NAME = "milaniem_llm"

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
