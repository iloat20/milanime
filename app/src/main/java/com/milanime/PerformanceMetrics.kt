package com.milanime

import java.util.ArrayDeque
import kotlin.math.ceil

/**
 * 端侧性能基线：记录每键延迟（按下→候选快照上屏）、引擎线程解码耗时、帧总耗时，
 * 用 P50/P99 分位数跟踪回归。仅保存在内存环形缓冲区，不写盘、不记录任何输入内容。
 */
internal class PerformanceMetrics(private val capacity: Int = 512) {
    private val keyLatencyMs = ArrayDeque<Double>()
    private val decodeMs = ArrayDeque<Double>()
    private val frameTotalMs = ArrayDeque<Double>()
    /** 主线程上同步 scheme JNI（schemeKey/schemeReset/schemeCursorMoved/schemeExternalCommit）耗时 */
    private val schemeJniMs = ArrayDeque<Double>()
    private var totalFrames = 0L
    private var jankFrames = 0L

    data class Summary(
        val keySamples: Int,
        val keyP50Ms: Double,
        val keyP99Ms: Double,
        val decodeSamples: Int,
        val decodeP50Ms: Double,
        val decodeP99Ms: Double,
        val frameSamples: Int,
        val frameP50Ms: Double,
        val frameP90Ms: Double,
        val frameP99Ms: Double,
        val jankRate: Double,
        val schemeJniSamples: Int = 0,
        val schemeJniP50Ms: Double = 0.0,
        val schemeJniP99Ms: Double = 0.0
    )

    @Synchronized
    fun recordKeyLatency(ms: Double) {
        if (!ms.isFinite() || ms < 0.0) return
        push(keyLatencyMs, ms)
    }

    @Synchronized
    fun recordDecode(ms: Double) {
        if (!ms.isFinite() || ms < 0.0) return
        push(decodeMs, ms)
    }

    @Synchronized
    fun recordSchemeJni(ms: Double) {
        if (!ms.isFinite() || ms < 0.0) return
        push(schemeJniMs, ms)
    }

    @Synchronized
    fun recordFrame(totalMs: Double, jankThresholdMs: Double = 16.67) {
        if (!totalMs.isFinite() || totalMs < 0.0) return
        push(frameTotalMs, totalMs)
        totalFrames++
        if (totalMs > jankThresholdMs) jankFrames++
    }

    @Synchronized
    fun snapshot(): Summary {
        val key = keyLatencyMs.toList()
        val dec = decodeMs.toList()
        val frames = frameTotalMs.toList()
        val scheme = schemeJniMs.toList()
        return Summary(
            keySamples = key.size,
            keyP50Ms = percentile(key, 50.0),
            keyP99Ms = percentile(key, 99.0),
            decodeSamples = dec.size,
            decodeP50Ms = percentile(dec, 50.0),
            decodeP99Ms = percentile(dec, 99.0),
            frameSamples = frames.size,
            frameP50Ms = percentile(frames, 50.0),
            frameP90Ms = percentile(frames, 90.0),
            frameP99Ms = percentile(frames, 99.0),
            jankRate = if (totalFrames == 0L) 0.0 else jankFrames.toDouble() / totalFrames.toDouble(),
            schemeJniSamples = scheme.size,
            schemeJniP50Ms = percentile(scheme, 50.0),
            schemeJniP99Ms = percentile(scheme, 99.0)
        )
    }

    @Synchronized
    fun formatSummary(): String {
        val s = snapshot()
        return "key(ms) n=${s.keySamples} P50=${"%.2f".format(s.keyP50Ms)} P99=${"%.2f".format(s.keyP99Ms)}; " +
            "decode(ms) n=${s.decodeSamples} P50=${"%.2f".format(s.decodeP50Ms)} P99=${"%.2f".format(s.decodeP99Ms)}; " +
            "frame(ms) n=${s.frameSamples} P50=${"%.2f".format(s.frameP50Ms)} P90=${"%.2f".format(s.frameP90Ms)} P99=${"%.2f".format(s.frameP99Ms)} jank=${"%.2f".format(s.jankRate * 100.0)}%; " +
            "schemeJni(ms) n=${s.schemeJniSamples} P50=${"%.3f".format(s.schemeJniP50Ms)} P99=${"%.3f".format(s.schemeJniP99Ms)}"
    }

    private fun push(q: ArrayDeque<Double>, value: Double) {
        while (q.size >= capacity) q.removeFirst()
        q.addLast(value)
    }

    private fun percentile(values: List<Double>, p: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val rank = ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    companion object {
        /** 按屏幕刷新率换算单帧预算：60Hz=16.67ms、120Hz=8.33ms；非法值回退 60Hz。 */
        fun frameBudgetMs(refreshRateHz: Float): Double {
            val hz = if (refreshRateHz.isFinite() && refreshRateHz > 0f) refreshRateHz else 60f
            return 1000.0 / hz.coerceIn(50f, 144f)
        }
    }
}
