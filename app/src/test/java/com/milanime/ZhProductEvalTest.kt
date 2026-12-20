package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * 中文产品路径离线评测（可重复）：
 * 输入为 Rust 生产全局引擎快照（eval_snapshots 导出，已含 snapshot_of 去重 + MAX_CANDIDATES=40），
 * 在 JVM 上真实执行 Kotlin 产品层：CandidateFilter → CandidateRanker.rerank → PinyinCorrection.correctionOrder
 * （TypedHistory 为空、hiddenWords 为空、无联想、injectEnglishWord 恒 null，对应全新安装无历史状态）。
 * 原 eval/zh_eval.tsv 标签不动；若存在 zh_eval_reviewed.tsv 则额外输出复核口径。
 */
class ZhProductEvalTest {

    private data class Row(val cat: String, val input: String, val enginePreedit: String, val cands: List<String>, val sources: IntArray?)

    private fun readTsv(path: String): List<List<String>> =
        File(path).let { f ->
            if (!f.isFile) emptyList()
            else f.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { it.split('\t') }
        }

    private fun readProbes(suffix: String = ""): Map<String, List<String>> {
        val m = HashMap<String, List<String>>()
        for (c in readTsv("../eval/zh_correction_probes$suffix.tsv")) {
            if (c.size >= 3) m[c[0]] = c[2].split('|').filter { it.isNotEmpty() }
        }
        return m
    }

    private fun loadSnapshots(path: String): List<Row> =
        readTsv(path).map {
            val cands = if (it.size > 3 && it[3].isNotEmpty()) it[3].split('|') else emptyList()
            val src = if (it.size > 4 && it[4].length == cands.size) IntArray(cands.size) { i -> it[4][i] - '0' } else null
            Row(it[0], it[1], it[2], cands, src)
        }

    /** 复刻 ImeService.applySnapshot 组字态（无隐藏词/无历史记忆/无预测/英文合成关闭）的最终候选顺序。 */
    private fun productCandidates(row: Row, probes: Map<String, List<String>>): List<String> {
        val preedit = row.enginePreedit
        val plan = CandidateRanker.plan(preedit)
        val filtered = CandidateFilter.filter(row.cands, emptySet(), preedit, row.sources)
        var words: List<String> = filtered.words
        val baseMap = filtered.baseMap
        var sources: IntArray? = filtered.sources
        val engineIds = IntArray(words.size) { i -> baseMap?.get(i) ?: i }
        val ranked = CandidateRanker.rerank(plan, preedit, words, engineIds, emptyList(), sources)
        var map: IntArray? = baseMap
        var local: Array<String?>? = null
        if (ranked != null) {
            words = ranked.words
            map = ranked.map
            sources = ranked.sources ?: sources
            var hasSynthetic = false
            for (id in ranked.map) if (id < 0) { hasSynthetic = true; break }
            local = if (hasSynthetic) Array(ranked.words.size) { if (ranked.map[it] < 0) ranked.words[it] else null } else null
        }
        var curMap = map
        var curLocal = local
        val corr = (probes[preedit] ?: emptyList()).take(4) // ImeService.scheduleCorrectionProbe 只保留前 4 个词
        val allowPromote = sources == null || sources.size != words.size ||
            !CandidateSources.hasHigherPriorityThanCorrection(sources)
        val order = PinyinCorrection.correctionOrder(preedit, corr, words, allowPromote)
        val merged = PinyinCorrection.mergeCorrections(order, words, curMap, curLocal)
        if (merged != null) {
            val oldSrc = sources
            if (oldSrc != null && oldSrc.size == words.size) {
                val srcMap = HashMap<String, Int>()
                for (i in words.indices) if (!srcMap.containsKey(words[i])) srcMap[words[i]] = oldSrc[i]
                val front = if (order.front.isEmpty()) emptySet() else order.front.toHashSet()
                sources = IntArray(merged.words.size) { i ->
                    val w = merged.words[i]
                    if (w in front) CandidateSources.CORRECTION else (srcMap[w] ?: CandidateSources.CORRECTION)
                }
            }
            words = merged.words
            curMap = merged.map
            curLocal = merged.local
        }
        // TypedHistory 无历史（remembered=""）：promote 返回 null；injectEnglishWord 产品策略恒 null。
        val quota = CandidateSources.enforceQuota(words, curMap, curLocal, sources)
        if (quota != null) words = quota.words
        return words
    }

    private fun pct(a: Int, b: Int) = if (b == 0) 0.0 else a * 100.0 / b

    private fun eval(path: String, labels: List<List<String>>, probes: Map<String, List<String>>, title: String, out: StringBuilder): Boolean {
        val rows = loadSnapshots(path)
        if (rows.isEmpty()) return false
        assertTrue("快照与标签数量不一致: ${rows.size} vs ${labels.size}", rows.size == labels.size)
        val buckets = LinkedHashSet<String>()
        for (r in rows) buckets.add(r.cat)
        out.append("# $title\n")
        out.append("# 口径：raw=Rust 小写引擎 display_snapshot（已含 MAX_CANDIDATES=40 截断）；product=raw 再经真实 Kotlin CandidateFilter/CandidateRanker（含来源标签配额隔离）/PinyinCorrection.correctionOrder（TypedHistory 无历史、hiddenWords 空）\n")
        out.append("category\ttotal\traw_top1\traw_top5\traw_top8\traw_top1%\traw_top5%\traw_top8%\tprod_top1\tprod_top5\tprod_top8\tprod_top1%\tprod_top5%\tprod_top8%\n")
        data class Stat(var total: Int = 0, var r1: Int = 0, var r5: Int = 0, var r8: Int = 0, var p1: Int = 0, var p5: Int = 0, var p8: Int = 0)
        val stats = LinkedHashMap<String, Stat>()
        val misses = ArrayList<String>()
        val deltas = ArrayList<String>()
        for ((i, r) in rows.withIndex()) {
            val expected = labels[i][2].split('|').filter { it.isNotEmpty() }
            val raw = r.cands
            val prod = productCandidates(r, probes)
            fun hit(list: List<String>, k: Int) = list.take(k).any { it in expected }
            fun idx(list: List<String>) = expected.minOfOrNull { e -> list.indexOf(e).let { if (it < 0) 9999 else it } } ?: 9999
            val st = stats.getOrPut(r.cat) { Stat() }
            st.total++
            if (hit(raw, 1)) st.r1++
            if (hit(raw, 5)) st.r5++
            if (hit(raw, 8)) st.r8++
            if (hit(prod, 1)) st.p1++
            if (hit(prod, 5)) st.p5++
            if (hit(prod, 8)) st.p8++
            val ri = idx(raw); val pi = idx(prod)
            if (ri != pi) deltas.add("${r.cat}\t${r.input}\texpected=${expected.joinToString("|")}\traw_idx=$ri\tprod_idx=$pi\traw_top=${raw.take(3)}\tprod_top=${prod.take(3)}")
            if (!hit(prod, 8)) misses.add("${r.cat}\t${r.input}\texpected=${expected.joinToString("|")}\tprod_top8=${prod.take(8)}\traw_idx=$ri")
        }
        fun line(name: String, s: Stat) {
            out.append("$name\t${s.total}\t${s.r1}\t${s.r5}\t${s.r8}\t${"%.1f".format(Locale.ROOT, pct(s.r1, s.total))}\t${"%.1f".format(Locale.ROOT, pct(s.r5, s.total))}\t${"%.1f".format(Locale.ROOT, pct(s.r8, s.total))}\t${s.p1}\t${s.p5}\t${s.p8}\t${"%.1f".format(Locale.ROOT, pct(s.p1, s.total))}\t${"%.1f".format(Locale.ROOT, pct(s.p5, s.total))}\t${"%.1f".format(Locale.ROOT, pct(s.p8, s.total))}\n")
        }
        val all = Stat()
        for ((k, s) in stats) {
            line(k, s)
            all.total += s.total; all.r1 += s.r1; all.r5 += s.r5; all.r8 += s.r8; all.p1 += s.p1; all.p5 += s.p5; all.p8 += s.p8
        }
        line("OVERALL", all)
        out.append("\n## 产品路径相对 raw 命中位次变化的样例（${deltas.size}）\n")
        for (d in deltas) out.append(d).append('\n')
        out.append("\n## 产品路径 Top8 未命中样例（${misses.size}）\n")
        for (m in misses) out.append(m).append('\n')
        out.append('\n')
        println("[$title] raw ${all.r1}/${all.r5}/${all.r8} prod ${all.p1}/${all.p5}/${all.p8} (n=${all.total}) deltas=${deltas.size}")
        return true
    }

    @Test fun evaluateProductPath() {
        val probes = readProbes("")
        val labels = readTsv("../eval/zh_eval.tsv")
        assertTrue("缺 eval/zh_eval.tsv", labels.size == 62)
        val sb = StringBuilder()
        sb.append("# milanime 中文产品路径离线评测报告（合成/词典样例，无真实用户数据，无真机数据）\n")
        eval("../eval/zh_product_snapshots.tsv", labels, probes, "原始标签 zh_eval.tsv", sb)
        val reviewed = readTsv("../eval/zh_eval_reviewed.tsv")
        if (reviewed.isNotEmpty()) {
            assertTrue("reviewed 应同为 62 例", reviewed.size == 62)
            // v0.9.95：各数据集使用各自的 probe 结果（此前 reviewed/holdout 误用原标签 probes）
            eval("../eval/zh_product_snapshots_reviewed.tsv", reviewed, readProbes("_reviewed"),
                "人工复核标签 zh_eval_reviewed.tsv（不改原表）", sb)
        }
        val holdoutLabels = readTsv("../eval/zh_eval_holdout.tsv")
        if (holdoutLabels.isNotEmpty()) {
            eval("../eval/zh_product_snapshots_holdout.tsv", holdoutLabels, readProbes("_holdout"),
                "中文留出集 zh_eval_holdout.tsv（不参与调参）", sb)
        }
        File("../eval/eval_report_zh_product.txt").writeText(sb.toString())
        assertTrue(File("../eval/eval_report_zh_product.txt").length() > 0)
    }
}
