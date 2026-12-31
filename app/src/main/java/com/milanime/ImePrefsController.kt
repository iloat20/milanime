package com.milanime

import android.content.Context
import android.util.Log

/**
 * 引擎模式偏好子系统：从 [ImeService] 拆出的学习/联想/模糊音/自动纠错/神经重排开关同步。
 *
 * 只在开关值相对当前引擎会话状态发生变化时重建会话；异步回包带 inputSessionToken，
 * 旧会话的迟到结果直接丢弃。偏好缓存字段仍留在服务热路径，便于按键线程零锁读取。
 */
internal class ImePrefsController(
    private val host: Host,
) {
    interface Host {
        val context: Context
        val engineReady: Boolean
        val inputSessionToken: Long
        val privateInput: Boolean
        val cachedLearning: Boolean
        fun learningAllowed(): Boolean
        fun predictionAllowed(): Boolean
        fun setCachedAutocorrect(value: Boolean)
        fun enginePost(block: () -> Unit)
        fun <T> enginePostResult(onMain: (Result<T>) -> Unit, block: () -> T)
        fun refreshCandidateBar()
        fun resetCorrectionCache()
        fun logv(msg: () -> String)
    }

    private var learningOn = true
    private var neuralRerankOn: Boolean? = null
    private var fuzzyOn: Boolean? = null
    private var autocorrectOn: Boolean? = null

    /** 引擎首次初始化成功：以启动时的偏好快照作为当前会话状态，避免立刻二次重建会话。 */
    fun onEngineInit(prefs: ImeEngineController.InitPrefs) {
        learningOn = prefs.learning
        neuralRerankOn = prefs.neuralRerank
        fuzzyOn = prefs.fuzzy
        autocorrectOn = prefs.autocorrect
        host.setCachedAutocorrect(prefs.autocorrect)
    }

    /** 按当前输入框类型切换学习写入（密码等敏感输入框静音学习写入并关闭联想；读取与候选排序不变） */
    fun applyLearningMode() {
        if (!NativeBridge.isLoaded || !host.engineReady) return
        val want = host.learningAllowed()
        val predictionWant = host.predictionAllowed()
        val typedAllowed = !host.privateInput && host.cachedLearning
        val clearCorrection = host.privateInput
        host.enginePost {
            if (learningOn != want) {
                val ok = try { NativeBridge.setLearningEnabled(want) } catch (t: Throwable) {
                    Log.w(TAG, "切换学习开关失败", t); false
                }
                if (ok) learningOn = want else Log.w(TAG, "切换学习开关未生效 want=$want")
            }
            try { NativeBridge.setPredictionAllowed(predictionWant) } catch (t: Throwable) {
                Log.w(TAG, "切换联想开关失败", t)
            }
            try { NativeBridge.setTypedHistoryAllowed(typedAllowed) } catch (t: Throwable) {
                Log.w(TAG, "切换已上屏记忆开关失败", t)
            }
            if (clearCorrection) {
                // 私有输入不应用任何纠错合并（探测路径本身也不运行）；清掉上一输入框的纠错状态
                try { NativeBridge.setCorrectionWords("", emptyArray()) } catch (_: Throwable) {}
            }
        }
    }

    /** 同步设置页的全拼模糊音开关；变化时重建会话（保留当前学习状态） */
    fun applyFuzzyMode() {
        if (!NativeBridge.isLoaded || !host.engineReady) return
        val want = Prefs.fuzzyPinyinEnabled(host.context)
        if (fuzzyOn == want) return
        val session = host.inputSessionToken
        host.enginePostResult({ res ->
            val ok = res.getOrDefault(false)
            if (session != host.inputSessionToken) return@enginePostResult
            if (ok) { fuzzyOn = want; host.refreshCandidateBar() } else Log.w(TAG, "切换模糊音未生效 want=$want")
        }) { NativeBridge.setFuzzyEnabled(want) }
    }

    /** 同步设置页的自动纠错开关；变化时重建会话，关闭后清空当前纠错缓存 */
    fun applyAutocorrectMode() {
        if (!NativeBridge.isLoaded || !host.engineReady) return
        val want = Prefs.autocorrectEnabled(host.context)
        host.setCachedAutocorrect(want)
        if (autocorrectOn == want) return
        val session = host.inputSessionToken
        host.enginePostResult({ res ->
            val ok = res.getOrDefault(false)
            if (session != host.inputSessionToken) return@enginePostResult
            if (ok) {
                autocorrectOn = want
                if (!want) host.resetCorrectionCache()
                host.refreshCandidateBar()
            } else {
                Log.w(TAG, "切换自动纠错未生效 want=$want")
            }
        }) {
            val ok = NativeBridge.setAutocorrectEnabled(want)
            if (ok && !want) {
                try { NativeBridge.setCorrectionWords("", emptyArray()) } catch (_: Throwable) {}
            }
            ok
        }
    }

    /** 同步设置页的神经整句重排开关；变化时重建会话，模型缺失时引擎自动回退 */
    fun applyNeuralRerankMode() {
        if (!NativeBridge.isLoaded || !host.engineReady) return
        val want = Prefs.neuralRerankEnabled(host.context)
        if (neuralRerankOn == want) return
        val session = host.inputSessionToken
        host.enginePostResult({ res ->
            val ok = res.getOrDefault(false)
            if (session != host.inputSessionToken) return@enginePostResult
            if (ok) {
                neuralRerankOn = want
                host.refreshCandidateBar()
                host.logv { "神经整句重排 -> $want" }
            } else {
                Log.w(TAG, "神经整句重排切换未生效 want=$want")
            }
        }) { NativeBridge.setNeuralRerankEnabled(want) }
    }

    companion object {
        private const val TAG = "ImePrefs"
    }
}
