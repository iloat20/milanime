package com.milanime

import com.sun.management.ThreadMXBean
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.management.ManagementFactory

/**
 * v0.9.98 JVM 侧“丝滑度”基准（纯 JVM，无 Android UI/真机）：
 * - 测重复候选快照经过 CandidateFilter + CandidateRanker 的产品路径延迟与每操作分配；
 * - 输出 eval/eval_smoothness_jvm_after.txt（基线历史见 eval_smoothness_jvm_before.txt）。
 * 不测 Compose/Canvas 布局与帧绘制（需真机/Robolectric，标注 BLOCKED）。
 */
class SmoothnessJvmBenchTest {

    private data class Row(val input: String, val preedit: String, val cands: List<String>, val sources: IntArray?)

    private fun loadRows(): List<Row> {
        val out = ArrayList<Row>()
        for (p in listOf("../eval/zh_product_snapshots.tsv", "../eval/zh_product_snapshots_holdout.tsv")) {
            val f = File(p)
            if (!f.isFile) continue
            for (line in f.readLines()) {
                val t = line.trim()
                if (t.isEmpty() || t.startsWith("#")) continue
                val it = t.split('\t')
                if (it.size < 4) continue
                val cands = if (it[3].isNotEmpty()) it[3].split('|') else emptyList()
                val src = if (it.size > 4 && it[4].length == cands.size) IntArray(cands.size) { i -> it[4][i] - '0' } else null
                out.add(Row(it[1], it[2], cands, src))
            }
        }
        return out
    }

    private fun pipeline(row: Row): Int {
        val preedit = row.preedit
        val plan = CandidateRanker.plan(preedit)
        val filtered = CandidateFilter.filter(row.cands, emptySet(), preedit, row.sources)
        var words: List<String> = filtered.words
        val baseMap = filtered.baseMap
        var sources: IntArray? = filtered.sources
        val engineIds = IntArray(words.size) { i -> baseMap?.get(i) ?: i }
        val ranked = CandidateRanker.rerank(plan, preedit, words, engineIds, emptyList(), sources)
        if (ranked != null) {
            words = ranked.words
            sources = ranked.sources ?: sources
        }
        val quota = CandidateSources.enforceQuota(words, baseMap, null, sources)
        return (quota?.words ?: words).size
    }

    private fun pct(a: LongArray, p: Double): Long {
        if (a.isEmpty()) return 0
        a.sort()
        val idx = (((a.size - 1) * p).toInt()).coerceIn(0, a.size - 1)
        return a[idx]
    }

    @Test
    fun benchmarkCandidatePipeline() {
        val rows = loadRows()
        val targets = listOf("nihao", "zhonggou")
        val selected = targets.mapNotNull { key -> rows.firstOrNull { it.input == key } } +
            listOfNotNull(rows.filter { it.input.length >= 20 }.maxByOrNull { it.input.length })
        val out = StringBuilder()
        out.appendLine("# v0.9.98 JVM 候选处理基准（无 Android UI；!= 真机帧时间）")
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val tid = Thread.currentThread().id
        val allocSupported = bean.isThreadAllocatedMemorySupported
        if (allocSupported) bean.isThreadAllocatedMemoryEnabled = true
        for (row in selected) {
            val n = 300
            val times = LongArray(n)
            var alloc = 0L
            // warmup
            var sink = 0
            repeat(500) { sink += pipeline(row) }
            for (i in 0 until n) {
                val a0 = if (allocSupported) bean.getThreadAllocatedBytes(tid) else 0L
                val t0 = System.nanoTime()
                sink += pipeline(row)
                val dt = (System.nanoTime() - t0) / 1000L
                val a1 = if (allocSupported) bean.getThreadAllocatedBytes(tid) else 0L
                times[i] = dt
                alloc += (a1 - a0).coerceAtLeast(0)
            }
            val avg = times.average()
            out.appendLine(
                "row input=${row.input}\tcands=${row.cands.size}\tn=$n\tavg_us=${"%.1f".format(avg)}\tp50_us=${pct(times, 0.50)}\tp95_us=${pct(times, 0.95)}\tp99_us=${pct(times, 0.99)}\tmax_us=${pct(times, 1.0)}\talloc_bytes_per_op=${if (n > 0) alloc / n else 0}"
            )
            // 重复快照：ImeService.applySnapshot 摘要判定命中后直接 return，测摘要本身延迟/分配
            val jniSnap = arrayOf("1", row.preedit, "0", "0".repeat(row.cands.size)) + row.cands
            val m = 1000
            val dtimes = LongArray(m)
            var dalloc = 0L
            var dlast = 0L
            for (i in 0 until m) {
                val a0 = if (allocSupported) bean.getThreadAllocatedBytes(tid) else 0L
                val t0 = System.nanoTime()
                val d = SnapshotDigest.of(jniSnap, 0, 12345L)
                val dt = (System.nanoTime() - t0) / 1000L
                val a1 = if (allocSupported) bean.getThreadAllocatedBytes(tid) else 0L
                dtimes[i] = dt
                dalloc += (a1 - a0).coerceAtLeast(0)
                dlast = d
            }
            out.appendLine(
                "repeat_apply_skip input=${row.input}\traw_cands=${row.cands.size}\tn=$m\tavg_us=${"%.2f".format(dtimes.average())}\tp50_us=${pct(dtimes, 0.50)}\tp95_us=${pct(dtimes, 0.95)}\tp99_us=${pct(dtimes, 0.99)}\tmax_us=${pct(dtimes, 1.0)}\talloc_bytes_per_op=${dalloc / m}\tdigest=$dlast"
            )
            assertTrue(sink > 0)
        }
        val f = File("../eval/eval_smoothness_jvm_after.txt")
        f.writeText(out.toString())
        println(out)
    }

    /**
     * v0.9.99：JNI 字符串数组解码+Kotlin 侧候选对象分配微基准（非真机 JNI 拷贝时间）。
     * 对比旧 `CandidateSources.decode()`（每候选分配 Decoded 对象 + substring）与 ImeService 内联解析。
     */
    @Test
    fun benchmarkSnapshotDecode() {
        val rows = loadRows()
        val targets = listOf("nihao", "zhonggou")
        val selected = targets.mapNotNull { key -> rows.firstOrNull { it.input == key } }
        val out = StringBuilder()
        out.appendLine("# v0.9.101 JVM JNI 数组解码基准（旧编码串 substring vs 干净词面+来源单串；!= 真机 JNI 拷贝时间）")
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val tid = Thread.currentThread().id
        val allocSupported = bean.isThreadAllocatedMemorySupported
        if (allocSupported) bean.isThreadAllocatedMemoryEnabled = true
        var sink = 0
        for (row in selected) {
            val encodedSnap = arrayOf("1", row.preedit, "0") + row.cands.map { "\u00010" + it }
            val cleanSnap = arrayOf("1", row.preedit, "0", "0".repeat(row.cands.size)) + row.cands
            val rawCount = row.cands.size
            fun decodeOld(): Int {
                val words = ArrayList<String>(rawCount)
                val src = IntArray(rawCount)
                for (i in 0 until rawCount) {
                    val encoded = encodedSnap[3 + i]
                    if (encoded.length >= 2 && encoded[0] == '\u0001' && encoded[1] in '0'..'9') {
                        words.add(encoded.substring(2))
                        src[i] = encoded[1] - '0'
                    } else {
                        words.add(encoded)
                        src[i] = CandidateSources.EXACT
                    }
                }
                return words.size + words[0].length + src[0]
            }
            fun decodeClean(): Int {
                val sourceDigits = cleanSnap[3]
                val words = ArrayList<String>(rawCount)
                val src = IntArray(rawCount)
                for (i in 0 until rawCount) {
                    words.add(cleanSnap[4 + i])
                    val d = if (i < sourceDigits.length) sourceDigits[i] - '0' else CandidateSources.EXACT
                    src[i] = if (d in 0..9) d else CandidateSources.EXACT
                }
                return words.size + words[0].length + src[0]
            }
            repeat(500) { sink += decodeOld() + decodeClean() }
            for ((name, fn) in listOf("old_encoded_decode" to ::decodeOld, "clean_direct_decode" to ::decodeClean)) {
                val n = 500
                val times = LongArray(n)
                var alloc = 0L
                for (i in 0 until n) {
                    val a0 = if (allocSupported) bean.getThreadAllocatedBytes(tid) else 0L
                    val t0 = System.nanoTime()
                    sink += fn()
                    val dt = (System.nanoTime() - t0) / 1000L
                    val a1 = if (allocSupported) bean.getThreadAllocatedBytes(tid) else 0L
                    times[i] = dt
                    alloc += (a1 - a0).coerceAtLeast(0)
                }
                out.appendLine(
                    "decode input=${row.input}\tcands=$rawCount\tpath=$name\tn=$n\tavg_us=${"%.2f".format(times.average())}\tp50_us=${pct(times, 0.50)}\tp95_us=${pct(times, 0.95)}\tp99_us=${pct(times, 0.99)}\tmax_us=${pct(times, 1.0)}\talloc_bytes_per_op=${alloc / n}"
                )
            }
            assertTrue(sink > 0)
        }
        val f = File("../eval/eval_smoothness_jvm_decode_v099.txt")
        f.writeText(out.toString())
        println(out)
    }
}
