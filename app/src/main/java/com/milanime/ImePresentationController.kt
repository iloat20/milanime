package com.milanime

/**
 * 候选展示子系统：从 [ImeService] 拆出的独立协调器。
 *
 * 负责：
 * 1. 按键异步解码入队（[pushSnapshotAsync]）与展示代次 [engineInputGeneration] 管理；
 * 2. native 打包快照解码、去重摘要、本地联想合并与候选栏展示（[applySnapshot] / [refreshCandidateBar]）；
 * 3. 长句句模型空闲轮询回填（20ms 轮询、代次/组字态校验）与联想异步就绪三次回填；
 * 4. 展示状态：当前组字 [currentPreedit]、组字标记 [composingNow]、显示映射 [displayMap] 与本地联想词 [localWordsByDisplay]。
 */
class ImePresentationController(
    private val host: Host,
) {
    interface Host {
        val destroyed: Boolean
        val chineseMode: Boolean
        val engineReady: Boolean
        val actionCommitPending: Boolean
        val privateInput: Boolean
        val inputView: ImeInputView?
        val inputSessionToken: Long
        val lastCommittedToken: String
        fun predictionAllowed(): Boolean
        fun updateActionEnabled()
        fun localPredictions(limit: Int): List<String>
        fun clearCorrectionState()
        fun correctionPreeditHash(): Int
        fun correctionWordsHash(): Int
        fun correctionWordsFor(preedit: String)
        fun phonoEnabled(): Boolean
        fun phonoWordsFor(preedit: String, context: String): List<String>
        fun phonoWordsHashFor(preedit: String, context: String): Int
        fun historyContext(): String
        fun typedHistoryAllowed(): Boolean
        fun typedHistoryLookup(preedit: String): String?
        fun idleAssistActive(): Boolean
        fun clearAuxState()
        fun scheduleIdleAssistRefresh()
        fun enginePost(block: () -> Unit)
        fun submitEngine(block: () -> Unit)
        fun mainPost(block: () -> Unit)
        fun mainPostDelayed(block: () -> Unit, delayMs: Long)
        fun mainPostTask(task: Runnable, delayMs: Long)
        fun removeMainCallbacks(runnable: Runnable)
        fun recordDecode(ms: Double)
        fun recordKeyLatency(ms: Double)
        fun logWarn(msg: String, t: Throwable)
    }

    /** 展示代次：异步快照回主线程时校验，丢弃陈旧 UI 结果（不丢已接收按键） */
    var engineInputGeneration: Long = 0L

    /** 是否处于组字态（乐观标记 + 快照回写） */
    var composingNow: Boolean = false

    /** 当前组字的拼音（applySnapshot 同步），选候选上屏时用来记住「拼音→已打过的字」 */
    var currentPreedit: String = ""

    /** 展示下标 → 引擎候选下标：本地联想词以 -1 标记，其余按下标对应引擎快照 */
    var displayMap: IntArray? = null

    /** 本地联想专属候选（不在引擎列表里）：display 下标 → 词；引擎候选位置为 null */
    var localWordsByDisplay: Array<String?>? = null

    /** v0.9.98：上一次已应用的快照摘要；同一状态重复 applySnapshot 直接跳过候选管线与候选栏刷新 */
    private var lastAppliedSnapshotDigest = 0L
    private var lastAppliedSnapshotDigestValid = false

    private var presentationSeq: Long = 0L
    private var sentenceRefillSeq: Long = -1L
    private var sentenceRefillPreedit: String = ""
    private val sentencePollTask = Runnable { pollSentenceRefill() }

    private var predictionRefill1: Runnable? = null
    private var predictionRefill2: Runnable? = null
    private var predictionRefill3: Runnable? = null

    /** 仅作废尚未回主线程的旧 UI 快照展示；绝不丢弃已接收、尚未进入 JNI 的状态变更按键任务 */
    fun invalidateSnapshots() {
        engineInputGeneration++
        lastAppliedSnapshotDigestValid = false
    }

    /**
     * 按键热路径异步解码：词典查询与候选打分在引擎线程执行，主线程立即返回。
     * 结果回主线程时只接受最新一代，保证快速连打不会出现旧快照回写。
     */
    fun pushSnapshotAsync(key: String) {
        val gen = ++engineInputGeneration
        val enqueuedNs = System.nanoTime()
        try {
            host.submitEngine {
                // 按键是状态变更命令：严格 FIFO 执行，永不因 UI 代次跳过（否则快速连打会丢字母）
                if (host.destroyed) return@submitEngine
                val decodeStartNs = System.nanoTime()
                val snap = try {
                    NativeBridge.pushKeySnapshot(key)
                } catch (t: Throwable) {
                    host.logWarn("异步解码失败", t)
                    null
                }
                host.recordDecode((System.nanoTime() - decodeStartNs) / 1_000_000.0)
                if (snap == null) return@submitEngine
                host.mainPost {
                    // 仅 UI 展示按 epoch 丢弃陈旧快照；陈旧按键仍已在引擎里执行，保证状态完整
                    if (host.destroyed || gen != engineInputGeneration) return@mainPost
                    host.recordKeyLatency((System.nanoTime() - enqueuedNs) / 1_000_000.0)
                    applySnapshot(snap)
                }
            }
        } catch (t: Throwable) {
            host.logWarn("提交异步解码失败", t)
            refreshCandidateBar()
        }
    }

    private fun localPredictions(limit: Int): List<String> = host.localPredictions(limit)

    /** 展示组字候选的统一入口：记录当前列表快照，并安排长句空闲回填（hint 来自 Rust 快照） */
    private fun presentComposingCandidates(preedit: String, words: List<String>, map: IntArray?, local: Array<String?>?, hint: String) {
        // 发送键等待窗口：旧快照/异步结果不得覆盖正在上屏的预编辑状态
        if (host.actionCommitPending) return
        displayMap = map
        localWordsByDisplay = local
        presentationSeq++
        if (preedit.isNotEmpty()) currentPreedit = preedit
        host.inputView?.setState(preedit, words, false, hint)
        // 快照到达后立刻按最新预编辑重算发送键可用态（修 v0.9.85 首键 16ms 计时先到导致发送键一直灰）
        host.updateActionEnabled()
        scheduleSentenceRefill(preedit)
    }

    private fun cancelSentenceRefill() {
        if (sentenceRefillSeq < 0L) return
        host.removeMainCallbacks(sentencePollTask)
        sentenceRefillSeq = -1L
        sentenceRefillPreedit = ""
    }

    /**
     * 长句句模型是空闲后台任务：Rust 负责停键 80ms 防抖、缓存/后台推理判断与 2s 超时；
     * 宿主只每 20ms 问一次 `pollRescoring()`，返回 1 时才刷新候选栏。
     * 轮询只读当前快照，不改输入状态，也不在按键线程等待模型。
     */
    private fun scheduleSentenceRefill(preedit: String) {
        cancelSentenceRefill()
        if (preedit.length < 5 || host.destroyed) return
        sentenceRefillSeq = presentationSeq
        sentenceRefillPreedit = preedit
        host.mainPostTask(sentencePollTask, SENTENCE_POLL_INTERVAL_MS)
    }

    private fun pollSentenceRefill() {
        if (host.destroyed || sentenceRefillSeq != presentationSeq || !composingNow || !host.chineseMode || host.actionCommitPending) return
        if (sentenceRefillPreedit.isEmpty() || currentPreedit != sentenceRefillPreedit) return
        val seq = sentenceRefillSeq
        host.enginePost {
            val status = try {
                if (!NativeBridge.isLoaded || !host.engineReady) -1 else NativeBridge.pollRescoring()
            } catch (t: Throwable) {
                host.logWarn("整句重排轮询失败", t)
                -1
            }
            host.mainPost {
                if (host.destroyed || sentenceRefillSeq != seq || seq != presentationSeq) return@mainPost
                if (!composingNow || !host.chineseMode || host.actionCommitPending || currentPreedit != sentenceRefillPreedit) return@mainPost
                when (status) {
                    1 -> refreshCandidateBar()
                    0 -> host.mainPostTask(sentencePollTask, SENTENCE_POLL_INTERVAL_MS)
                    else -> Unit
                }
            }
        }
    }

    /** 清空当前候选展示代际并取消未执行的长句回填（隐藏/切换输入框/上屏时调用） */
    fun clearPresentation() {
        cancelSentenceRefill()
        presentationSeq++
    }

    fun showLocalPredictions() {
        val bar = host.inputView ?: return
        host.clearCorrectionState()
        clearPresentation()
        currentPreedit = ""
        val preds = if (host.predictionAllowed()) localPredictions(12) else emptyList()
        if (preds.isEmpty()) {
            displayMap = null
            localWordsByDisplay = null
            currentPreedit = ""
            bar.setState("", emptyList())
            host.updateActionEnabled()
            return
        }
        displayMap = IntArray(preds.size) { -1 }
        localWordsByDisplay = Array<String?>(preds.size) { preds[it] }
        bar.setState("", preds, true)
        host.updateActionEnabled()
    }

    /** 用引擎当前快照刷新候选栏；未组字或未就绪时清空（自动隐藏） */
    fun refreshCandidateBar() {
        val bar = host.inputView ?: return
        if (!host.chineseMode) {
            if (!host.idleAssistActive()) bar.setState("", emptyList(), false)
            host.updateActionEnabled()
            return
        }
        if (!NativeBridge.isLoaded || !host.engineReady) {
            displayMap = null
            localWordsByDisplay = null
            composingNow = false
            currentPreedit = ""
            clearPresentation()
            bar.setState("", emptyList())
            host.updateActionEnabled()
            return
        }
        val gen = engineInputGeneration
        host.enginePost {
            val snap = try { NativeBridge.snapshot() } catch (t: Throwable) {
                host.logWarn("读取引擎快照失败", t); null
            }
            if (snap == null) return@enginePost
            host.mainPost {
                if (host.destroyed || gen != engineInputGeneration) return@mainPost
                applySnapshot(snap)
            }
        }
    }

    /** v0.9.122：切输入框/离开输入框/窗口隐藏时立即取消尚未执行的联想回填，避免为旧会话后台唤醒。 */
    fun cancelPredictionRefill() {
        predictionRefill1?.let { host.removeMainCallbacks(it) }
        predictionRefill2?.let { host.removeMainCallbacks(it) }
        predictionRefill3?.let { host.removeMainCallbacks(it) }
        predictionRefill1 = null
        predictionRefill2 = null
        predictionRefill3 = null
    }

    /** v0.9.138：异步联想就绪后回填候选栏（32ms/96ms/240ms 三次；同快照摘要命中时自动跳过，不闪不跳位）。 */
    private fun schedulePredictionRefill() {
        if (!NativeBridge.isLoaded || !host.engineReady) return
        val token = host.inputSessionToken
        cancelPredictionRefill()
        val r1 = Runnable {
            if (!host.destroyed && token == host.inputSessionToken && !composingNow && host.chineseMode) refreshCandidateBar()
        }
        val r2 = Runnable {
            if (!host.destroyed && token == host.inputSessionToken && !composingNow && host.chineseMode) refreshCandidateBar()
        }
        val r3 = Runnable {
            if (!host.destroyed && token == host.inputSessionToken && !composingNow && host.chineseMode) refreshCandidateBar()
        }
        predictionRefill1 = r1
        predictionRefill2 = r2
        predictionRefill3 = r3
        host.mainPostTask(r1, 32L)
        host.mainPostTask(r2, 96L)
        host.mainPostTask(r3, 240L)
    }

    /** 解析 native 打包快照（从 offset 起 [composing, preedit, prediction, hint, 候选...]）并推给候选栏 */
    fun applySnapshot(s: Array<String>, offset: Int = 0) {
        val bar = host.inputView ?: return
        // 英文模式不复用中文引擎快照，避免异步旧快照覆盖英文候选栏/预编辑
        if (!host.chineseMode) return
        // 发送键等待窗口：作废的旧快照禁止回写（避免 currentPreedit/composingNow 被冲掉）
        if (host.actionCommitPending) return
        if (s.size < offset + 4) {
            displayMap = null
            localWordsByDisplay = null
            composingNow = false
            currentPreedit = ""
            clearPresentation()
            bar.setState("", emptyList())
            host.updateActionEnabled()
            return
        }
        val composing = s[offset] == "1"
        if (!composing) host.clearCorrectionState()
        val preeditForDigest = s[offset + 1]
        val phonoContext = if (composing && host.phonoEnabled()) host.historyContext() else ""
        val phonoWords = if (composing && host.phonoEnabled()) {
            host.phonoWordsFor(preeditForDigest, phonoContext)
        } else emptyList()
        if (host.chineseMode) {
            var extra = if (host.predictionAllowed()) 1L else 0L
            extra = 31 * extra + (if (host.privateInput) 1 else 0)
            extra = 31 * extra + host.lastCommittedToken.hashCode()
            extra = 31 * extra + host.correctionPreeditHash()
            extra = 31 * extra + host.correctionWordsHash()
            extra = 31 * extra + if (composing && host.phonoEnabled()) host.phonoWordsHashFor(preeditForDigest, phonoContext) else 0
            if (host.typedHistoryAllowed()) extra = 31 * extra + (host.typedHistoryLookup(preeditForDigest)?.hashCode() ?: 0)
            val digest = SnapshotDigest.of(s, offset, extra)
            if (lastAppliedSnapshotDigestValid && digest == lastAppliedSnapshotDigest) return
            lastAppliedSnapshotDigest = digest
            lastAppliedSnapshotDigestValid = true
        }
        composingNow = composing
        val preedit = s[offset + 1]
        currentPreedit = if (composing) preedit else ""
        val predicting = s[offset + 2] == "1" && host.predictionAllowed()
        // 第 4 槽（offset+3）：Rust 引擎线程按 preedit + 首选词算好的错音/错字提示，无则空串
        val hint = s[offset + 3]
        val localPreds = if (!composing && host.predictionAllowed()) localPredictions(12) else emptyList()
        if (PredictionHygienePolicy.shouldScheduleRefill(composing, host.predictionAllowed(), predicting)) {
            schedulePredictionRefill()
        }
        if (!composing && !predicting && localPreds.isEmpty()) {
            displayMap = null
            localWordsByDisplay = null
            currentPreedit = ""
            clearPresentation()
            bar.setState("", emptyList())
            host.updateActionEnabled()
            if (host.idleAssistActive()) host.clearAuxState()
            host.scheduleIdleAssistRefresh()
            return
        }
        // v0.9.149：候选卫生过滤、候选重排、来源配额、纠错合并、已上屏记忆提升全部迁入 Rust
        // 引擎快照尾声；Kotlin 这里只解码候选词面并展示，不再做任何候选排序/合并/提升。
        val start = offset + 4
        val rawCount = (s.size - start).coerceAtLeast(0)
        // v0.9.129：快照候选用只读切片视图直接引用 JNI 数组，避免每键集合分配。
        val list: List<String> = if (rawCount == 0) emptyList() else SnapshotWords(s, start, rawCount)
        val baseMap: IntArray? = null
        // 联想态：把本地学到的下一词排到前面；纯本地词用 map=-1 + localWordsByDisplay 记录，点选时直接上屏
        if (!composing && localPreds.isNotEmpty()) {
            val merged = PredictionMergePolicy.merge(list, baseMap, localPreds)
            clearPresentation()
            displayMap = merged.map
            localWordsByDisplay = merged.localWords
            bar.setState("", merged.words, true)
            host.updateActionEnabled()
            host.scheduleIdleAssistRefresh()
            return
        }
        if (composing) {
            // 触发异步纠错探测（结果经 setCorrectionWords 同步给 Rust，由 Rust 合并进快照）；
            // 纠错/记忆提升已由 Rust 完成，Kotlin 不再合并或重排，Rust 合成的候选用显示下标直接交给 selectSnapshot。
            host.correctionWordsFor(preedit)
            val phonoMerged = if (phonoWords.isNotEmpty()) PhonoCandidateMerger.merge(list, phonoWords) else null
            if (phonoMerged != null) {
                presentComposingCandidates(preedit, phonoMerged.words, phonoMerged.map, phonoMerged.local, hint)
            } else {
                presentComposingCandidates(preedit, list, baseMap, null, hint)
            }
        } else {
            clearPresentation()
            displayMap = baseMap
            localWordsByDisplay = null
            bar.setState("", list, (predicting || localPreds.isNotEmpty()) && !composing)
            host.updateActionEnabled()
        }
        if (!composing) host.scheduleIdleAssistRefresh()
    }

    fun engineIndex(display: Int): Int {
        val map = displayMap ?: return display
        return if (display in map.indices) map[display] else -1
    }

    fun localWordAt(display: Int): String? {
        val arr = localWordsByDisplay ?: return null
        return if (display in arr.indices) arr[display] else null
    }

    private companion object {
        const val SENTENCE_POLL_INTERVAL_MS = 20L
    }
}
