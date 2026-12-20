package com.milaniem

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.system.measureNanoTime

/** P2-1 英文固定离线评测：读取 eval/en_lexicon.tsv（DB Top12k 快照）与 eval/en_eval.tsv，输出指标报告。 */
class EnglishEvalTest {
    private data class M(var total: Int = 0, var top1: Int = 0, var top5: Int = 0, var top8: Int = 0) {
        fun pct(n: Int) = if (total == 0) 0.0 else 100.0 * n / total
    }

    @Test fun runEnglishEvalAndWriteReport() {
        val lexFile = File("../eval/en_lexicon.tsv")
        val dataFile = File("../eval/en_eval.tsv")
        assertTrue("缺英文评测词典快照: ${lexFile.absolutePath}", lexFile.isFile)
        assertTrue("缺英文评测集: ${dataFile.absolutePath}", dataFile.isFile)
        val entries = lexFile.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.mapNotNull { line ->
            val p = line.split('\t')
            if (p.size < 2) null else EnglishSession.Entry(p[0], p[1].toLongOrNull() ?: 1L)
        }
        val rows = dataFile.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.mapNotNull { line ->
            val cols = line.split('\t'); if (cols.size < 3) null else cols
        }
        // 预热 JIT：前缀与纠错路径各跑若干轮（含全部 typo 样例）
        val warmSession = EnglishSession(entries)
        repeat(30) { warmSession.candidates("hel") }
        repeat(10) { warmSession.candidates("teh") }
        repeat(5) { rows.forEach { cols -> warmSession.candidates(cols[1]) } }
        // v0.9.96：产品同样挂载全量长尾 mmap 索引（Top12k 之外后备候选），固定评测口径须包含它
        val tailFile = listOf(File("src/main/assets/dict/msime-english-tail.bin"), File("../app/src/main/assets/dict/msime-english-tail.bin")).first { it.isFile }
        val tail = EnglishTailIndex.open(tailFile)
        assertTrue("英文长尾索引应可 mmap 打开", tail != null)
        // 计时用全新会话：避免内部 LRU 缓存命中造成偏低的“热缓存”延迟
        val session = EnglishSession(entries, tail = tail)
        val overall = M()
        val byCat = sortedMapOf<String, M>()
        val latUs = ArrayList<Double>()
        val fails = ArrayList<String>()
        val top1Miss = ArrayList<String>()
        var protectedTotal = 0
        var protectedOk = 0
        var typoTotal = 0
        var typoTop1 = 0
        for (cols in rows) {
            val (cat, typed, expRaw) = cols
            val expectNone = expRaw == "-"
            val expected = if (expectNone) emptyList() else expRaw.split('|')
            var result: List<String> = emptyList()
            val ns = measureNanoTime { result = session.candidates(typed) }
            latUs.add(ns / 1000.0)
            val m = byCat.getOrPut(cat) { M() }
            overall.total++; m.total++
            if (expectNone) {
                protectedTotal++
                val ok = result.isEmpty()
                if (ok) protectedOk++
                if (ok) { overall.top1++; overall.top5++; overall.top8++; m.top1++; m.top5++; m.top8++ } else {
                    fails.add("$cat\t$typed\texpected no candidates\tgot=$result")
                }
            } else {
                val h1 = result.firstOrNull()?.let { it in expected } == true
                val h5 = result.take(5).any { it in expected }
                val h8 = result.take(8).any { it in expected }
                if (h1) { overall.top1++; m.top1++ } else top1Miss.add("$cat\t$typed\texpected=$expected\tgot=${result.take(8)}")
                if (h5) { overall.top5++; m.top5++ }
                if (h8) { overall.top8++; m.top8++ }
                if (cat == "typo") { typoTotal++; if (h1) typoTop1++ }
                if (!h8) fails.add("$cat\t$typed\texpected=$expected\tgot=${result.take(8)}")
            }
        }
        latUs.sort()
        fun pct(p: Double) = latUs[((latUs.size - 1) * p).toInt().coerceIn(0, latUs.size - 1)]
        val sb = StringBuilder()
        sb.appendLine("# MiniIME 固定英文离线评测报告（合成样例 + msime-english.db Top12k 快照，无真实用户数据）")
        sb.appendLine("cases=${overall.total} lexicon=${session.wordCount}")
        sb.appendLine("category\ttotal\ttop1\ttop5\ttop8\ttop1%\ttop5%\ttop8%")
        for ((cat, m) in byCat) {
            sb.appendLine(String.format(java.util.Locale.ROOT, "%s\t%d\t%d\t%d\t%d\t%.1f\t%.1f\t%.1f", cat, m.total, m.top1, m.top5, m.top8, m.pct(m.top1), m.pct(m.top5), m.pct(m.top8)))
        }
        sb.appendLine(String.format(java.util.Locale.ROOT, "OVERALL\t%d\t%d\t%d\t%d\t%.1f\t%.1f\t%.1f", overall.total, overall.top1, overall.top5, overall.top8, overall.pct(overall.top1), overall.pct(overall.top5), overall.pct(overall.top8)))
        sb.appendLine("纠错(typo) Top1 命中: $typoTop1/$typoTotal；保护 token 不误改: $protectedOk/$protectedTotal")
        sb.appendLine(String.format(java.util.Locale.ROOT, "latency_us/case: p50=%.1f p95=%.1f p99=%.1f max=%.1f", pct(0.5), pct(0.95), pct(0.99), latUs.last()))
        if (fails.isNotEmpty()) {
            sb.appendLine("\n## 未命中样例")
            fails.forEach { sb.appendLine(it) }
        }
        if (top1Miss.isNotEmpty()) {
            sb.appendLine("\n## Top1 未命中样例")
            top1Miss.forEach { sb.appendLine(it) }
        }
        val report = File("../eval/eval_report_en.txt")
        report.writeText(sb.toString())
        println(sb.toString())
        // 门禁：关键错拼/保护 token 应全部通过；整体 Top8 不低于当前基线 90%
        assertTrue("保护 token 不误改应 100%: $protectedOk/$protectedTotal", protectedOk == protectedTotal)
        assertTrue("错拼 Top1 命中应 >= 10/12: $typoTop1/$typoTotal", typoTop1 >= 10)
        assertTrue("英文评测 Top8 应 >= 90%: ${overall.pct(overall.top8)}", overall.pct(overall.top8) >= 90.0)
        assertFalse(sb.isEmpty())
    }

    @Test fun casePostProcessingForEvalCases() {
        // 评测集中的大小写/句首策略：i -> I、句首候选首字母大写、Shift 保留
        assertEquals("I", EnglishInputPolicy.caseWord("i", "i", false, true))
        assertEquals("The", EnglishInputPolicy.caseWord("t", "the", true, true))
        assertEquals("Hello", EnglishInputPolicy.caseWord("Hel", "hello", false, true))
    }
    private fun assertEquals(a: Any?, b: Any?) = org.junit.Assert.assertEquals(a, b)
}
