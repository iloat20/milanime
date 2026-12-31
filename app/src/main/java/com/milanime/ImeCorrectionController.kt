package com.milanime

import android.content.Context

/**
 * 拼音纠错协调器：从 [ImeService] 拆出的独立子系统。
 *
 * 负责三件事：
 * 1. 当前组字串对应的纠错词缓存（preedit → words）并在变化时把空结果同步回 native；
 * 2. TFLite Seq2Seq 纠错提示的后台预计算与 LRU 缓存（在途任务有上限，满载跳过不阻塞按键）；
 * 3. 在引擎线程执行异步纠错探测，回主线程校验代次与 preedit 后回填候选并刷新候选栏。
 */
class ImeCorrectionController(
    private val host: Host,
) {
    interface Host {
        val appContext: Context
        val destroyed: Boolean
        val privateInput: Boolean
        val engineAvailable: Boolean
        val cachedAutocorrect: Boolean
        val currentPreedit: String
        val engineInputGeneration: Long
        val lastCommittedToken: String
        fun predictionAllowed(): Boolean
        fun enginePost(block: () -> Unit)
        fun mainPost(block: () -> Unit)
        fun submitModelHint(block: () -> Unit)
        fun syncCorrectionWords(preedit: String, words: Array<String>)
        fun refreshCandidateBar()
        fun predictLocal(token: String, limit: Int): List<String>
        fun logWarn(msg: String, t: Throwable)
    }

    private var correctionPreedit: String = ""
    private var correctionWords: List<String> = emptyList()
    private val modelHintCache = ModelHintCache(MAX_MODEL_HINT_CACHE)
    private val modelHintInFlight = HashSet<String>()

    val preedit: String get() = correctionPreedit
    val words: List<String> get() = correctionWords

    /** 清空纠错探测缓存；若此前给引擎同步过纠错词，同步清空 native 侧。 */
    fun clear() {
        if (correctionWords.isNotEmpty()) syncToEngine("", emptyList())
        correctionPreedit = ""
        correctionWords = emptyList()
    }

    /** 仅清本地状态（不触碰 native）：用于关闭自动纠错 / 学习库重置后的展示复位。 */
    fun resetLocal() {
        correctionPreedit = ""
        correctionWords = emptyList()
    }

    /** 销毁时清空模型提示缓存与在途标记。 */
    fun clearCache() {
        modelHintInFlight.clear()
        modelHintCache.clear()
    }

    /**
     * 上下文感知拼音纠错：仅当当前 preedit 不是合法全拼/简拼时，生成含噪纠错候选串交给引擎原会话试算，
     * 结合词频、本机上下文选出更优纠错词。结果按 preedit 缓存。
     */
    fun wordsFor(preedit: String): List<String> {
        if (host.privateInput || preedit.isEmpty()) return emptyList()
        if (preedit == correctionPreedit) return correctionWords
        val hadCorrections = correctionWords.isNotEmpty()
        correctionPreedit = preedit
        correctionWords = emptyList()
        if (hadCorrections) syncToEngine(preedit, emptyList())
        scheduleProbe(preedit)
        return emptyList()
    }

    private fun syncToEngine(preedit: String, words: List<String>) {
        host.syncCorrectionWords(preedit, words.toTypedArray())
    }

    /**
     * 取模型纠错结果：有缓存直接返回；否则安排到后台线程预计算，完成后再刷新当前候选。
     * 按键路径只走内存查表，TFLite 推理不占用主线程。
     */
    private fun requestModelHint(preedit: String): String? {
        if (modelHintCache.containsKey(preedit)) return modelHintCache[preedit]
        if (preedit in modelHintInFlight) return null
        if (modelHintInFlight.size >= MAX_MODEL_HINT_IN_FLIGHT) {
            // 低优先级模型提示满载：跳过本次预计算，按键路径继续走引擎/规则纠错，绝不阻塞输入。
            return null
        }
        modelHintInFlight.add(preedit)
        try {
            host.submitModelHint {
                val hint = try {
                    PinyinSeq2SeqCorrector.get(host.appContext).correct(preedit)
                } catch (t: Throwable) {
                    host.logWarn("异步拼音纠错失败", t)
                    null
                }
                host.mainPost {
                    modelHintInFlight.remove(preedit)
                    if (host.destroyed) return@mainPost
                    modelHintCache[preedit] = hint
                    if (host.currentPreedit == preedit) {
                        val hadCorrections = correctionWords.isNotEmpty()
                        correctionPreedit = ""
                        correctionWords = emptyList()
                        if (hadCorrections) syncToEngine(preedit, emptyList())
                        host.refreshCandidateBar()
                    }
                }
            }
        } catch (t: Throwable) {
            modelHintInFlight.remove(preedit)
            host.logWarn("提交异步拼音纠错失败", t)
        }
        return null
    }

    private fun scheduleProbe(preedit: String) {
        if (!host.engineAvailable || !host.cachedAutocorrect) return
        // 内置注意力 Seq2Seq 拼音纠错：只读预计算缓存，未命中时后台计算并在完成后刷新候选
        val modelHint = requestModelHint(preedit).orEmpty()
        val gen = host.engineInputGeneration
        val predict = host.predictionAllowed()
        val committedToken = host.lastCommittedToken
        host.enginePost {
            if (host.destroyed || gen != host.engineInputGeneration) return@enginePost
            val arr = try {
                // v0.9.151：变体生成与探测都已迁入 Rust，Kotlin 不再主线程生成变体。
                NativeBridge.probeAutoCorrection(modelHint)
            } catch (t: Throwable) {
                host.logWarn("异步纠错探测失败", t)
                null
            }
            host.mainPost {
                if (host.destroyed || gen != host.engineInputGeneration || host.currentPreedit != preedit) return@mainPost
                val out = ArrayList<String>(4)
                if (arr != null && arr.size > 1) {
                    for (i in 1 until arr.size) {
                        val w = arr[i]
                        if (w.isNotEmpty() && w !in out) out.add(w)
                        if (out.size >= 4) break
                    }
                }
                // 上下文感知：上一词的本机联想预测命中纠错候选时，把它提到纠错候选最前
                if (out.size > 1 && predict && committedToken.isNotEmpty()) {
                    val predicted = host.predictLocal(committedToken, 12)
                    if (predicted.isNotEmpty()) {
                        var hit = -1
                        for (i in out.indices) if (out[i] in predicted) { hit = i; break }
                        if (hit > 0) {
                            val w = out.removeAt(hit)
                            out.add(0, w)
                        }
                    }
                }
                correctionPreedit = preedit
                correctionWords = out
                syncToEngine(preedit, out)
                host.refreshCandidateBar()
            }
        }
    }

    private companion object {
        const val MAX_MODEL_HINT_CACHE = 64
        const val MAX_MODEL_HINT_IN_FLIGHT = EngineExecutor.MODEL_QUEUE_CAPACITY
    }
}

/** 最多 [maxEntries] 条的 LRU 提示缓存；值可为 null（表示模型不可用/无纠错，同样缓存避免反复调度）。 */
internal class ModelHintCache(private val maxEntries: Int) {
    private val map = object : LinkedHashMap<String, String?>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?): Boolean = size > maxEntries
    }
    fun containsKey(key: String): Boolean = map.containsKey(key)
    operator fun get(key: String): String? = map[key]
    operator fun set(key: String, value: String?) { map[key] = value }
    fun clear() = map.clear()
    val size: Int get() = map.size
}
