package com.milanime

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File

/**
 * PhonoP2C + phono-core 备选整句架构（arm64-v8a）的 JNI 桥。
 *
 * 只在后台单线程调用：首次生成时才解包 48 MB 模型、加载 libmilanime_phono.so / libphono_core.so。
 * 任何一步失败（非 arm64、资产缺失、模型不兼容）返回空候选，现有 Rust/TFLite 管线完全不变。
 */
object PhonoBridge {
    private const val TAG = "MilanimePhono"
    private const val LIB_NAME = "milanime_phono"
    @Volatile private var generateFailureLogged = false

    /** 与 phono-core 0.2.0 默认配置一致；schema 1.0。 */
    private const val ENGINE_CONFIG =
        "{\"schema_version\":\"1.0\",\"dictionaries\":[],\"tokenizer\":{" +
            "\"use_segmenter\":true,\"normalization\":{\"lowercase_ascii\":true," +
            "\"normalize_v_to_u\":true,\"separators\":\"'\"},\"segment_mode\":\"safe\"," +
            "\"repair\":false,\"max_pinyin_chars\":128}}"
    private const val CONTEXT_CONFIG =
        "{\"schema_version\":\"1.0\",\"beam_size\":3,\"slack_interval\":8," +
            "\"min_accept_context\":8,\"max_context_length\":127,\"max_history_length\":56," +
            "\"max_pinyin_length\":32,\"trial_ratio\":0.25,\"decay_alpha\":0.5," +
            "\"decay_lambda\":0.02}"

    @Volatile private var initAttempted = false
    @Volatile private var initialized = false
    @Volatile private var loadFailed = false
    @Volatile private var lastError: String = ""

    /** 是否可能支持：phono-core 0.2.0 Android SDK 仅提供 arm64-v8a；其它 ABI 静默降级。 */
    fun isArm64Device(): Boolean {
        val abis = Build.SUPPORTED_ABIS
        return abis.isNotEmpty() && abis[0] == "arm64-v8a" && abis.contains("arm64-v8a")
    }

    fun hasAssetModel(context: Context): Boolean =
        try {
            !context.applicationContext.assets.list("phono").isNullOrEmpty()
        } catch (_: Throwable) {
            false
        }

    fun lastError(): String = lastError

    @Synchronized
    private fun ensureInitialized(context: Context): Boolean {
        if (initialized) return true
        if (initAttempted && !initialized) return false
        initAttempted = true
        if (!isArm64Device() || loadFailed) return false
        try {
            System.loadLibrary(LIB_NAME)
        } catch (t: Throwable) {
            loadFailed = true
            lastError = "loadLibrary: ${t.javaClass.name}"
            logInitFailure(lastError, t)
            return false
        }
        val modelDir: File = PhonoInstaller.ensureModel(context.applicationContext) ?: run {
            lastError = "model install failed"
            logInitFailure(lastError)
            return false
        }
        val ok = try {
            nativeInit(modelDir.absolutePath, ENGINE_CONFIG, CONTEXT_CONFIG)
        } catch (t: Throwable) {
            lastError = "nativeInit: ${t.javaClass.name}"
            logInitFailure(lastError, t)
            return false
        }
        if (!ok) {
            val detail = try { nativeLastError() } catch (_: Throwable) { "" }
            lastError = detail.ifBlank { "nativeInit returned false" }
            logInitFailure(lastError)
        }
        initialized = ok
        return ok
    }

    /** arm64 初始化失败不再静默：记录一次原因，x86_64 等不支持的 ABI 仍按预期静默回退。 */
    private fun logInitFailure(reason: String, cause: Throwable? = null) {
        if (cause != null) Log.w(TAG, "PhonoP2C 初始化失败，停用增量候选：$reason", cause)
        else Log.w(TAG, "PhonoP2C 初始化失败，停用增量候选：$reason")
    }

    /** 后台线程调用；返回最多 [maxCandidates] 条 PhonoP2C 候选，失败返回空。 */
    fun generate(context: Context, pinyin: String, contextText: String, maxCandidates: Int = 3): List<String> {
        if (!ensureInitialized(context)) return emptyList()
        val raw = try {
            nativeGenerate(pinyin, contextText, maxCandidates.coerceIn(1, 8))
        } catch (t: Throwable) {
            lastError = "nativeGenerate: ${t.javaClass.name}"
            if (!generateFailureLogged) {
                generateFailureLogged = true
                Log.w(TAG, "PhonoP2C 推理异常，停止输出增量候选：$lastError", t)
            }
            return emptyList()
        }
        return raw.asSequence().filter { it.isNotBlank() }.distinct().take(maxCandidates.coerceAtLeast(1)).toList()
    }

    fun info(): String = try {
        if (initialized) nativeInfo() else ""
    } catch (_: Throwable) {
        ""
    }

    fun destroy() {
        if (initialized && !loadFailed) {
            try { nativeDestroy() } catch (_: Throwable) {}
        }
        initialized = false
        // 允许同一进程内输入法服务重建后再次初始化
        initAttempted = false
    }

    private external fun nativeInit(modelDir: String, engineConfig: String, contextConfig: String): Boolean
    private external fun nativeGenerate(pinyin: String, context: String, maxCandidates: Int): Array<String>
    private external fun nativeInfo(): String
    private external fun nativeLastError(): String
    private external fun nativeDestroy()
}
