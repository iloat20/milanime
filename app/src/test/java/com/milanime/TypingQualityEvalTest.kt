package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * 真实失败案例评测（产品路径）：
 * - Rust `eval_typing_quality` 导出引擎快照与联想数量；
 * - 本测试在 JVM 上真实执行 CandidateFilter → CandidateRanker → CandidateSources.enforceQuota → PinyinCorrection（probe 合并）；
 * - 指标：准确率 Top1/Top5、简拼命中率 Top1/Top5、纠错命中率 Top1/Top5、联想平均/最小数量。
 * 口径：全新安装（无历史、无隐藏词、无本地联想），候选上限 40。
 */
class TypingQualityEvalTest {

    private data class Label(val cat: String, val input: String, val expected: List<String>, val note: String)
    private data class Row(val cat: String, val input: String, val enginePreedit: String, val cands: List<String>, val sources: IntArray?)
    private data class Pred(val input: String, val expected: String, val committed: String, val count: Int, val flag: Boolean)

    private fun readTsv(path: String): List<List<String>> =
        File(path).let { f ->
            if (!f.isFile) emptyList()
            else f.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { it.split('\t') }
        }

    private fun loadLabels(): List<Label> = readTsv("../eval/typing_quality_failures.tsv").map {
        assertTrue("评测集应为 4 列: $it", it.size >= 4)
        Label(it[0], it[1], it[2].split('|').filter { s -> s.isNotEmpty() }, it[3])
    }

    private fun loadSnapshots(): List<Row> = readTsv("../eval/typing_quality_snapshots.tsv").map {
        val cands = if (it.size > 3 && it[3].isNotEmpty()) it[3].split('|') else emptyList()
        val src = if (it.size > 4 && it[4].length == cands.size) IntArray(cands.size) { i -> it[4][i] - '0' } else null
        Row(it[0], it[1], it[2], cands, src)
    }

    private fun readProbes(): Map<String, List<String>> {
        val m = HashMap<String, List<String>>()
        for (c in readTsv("../eval/typing_quality_probes.tsv")) {
            if (c.size >= 3) m[c[0]] = c[2].split('|').filter { it.isNotEmpty() }
        }
        return m
    }

    private fun loadPredictions(): List<Pred> = readTsv("../eval/typing_quality_predictions.tsv").map {
        assertTrue("联想评测应为 6 列: $it", it.size >= 6)
        Pred(it[0], it[1], it[2], it[4].toInt(), it[5].toBoolean())
    }

    /** 复刻 ImeService.applySnapshot 组字态的最终候选顺序（与 ZhProductEvalTest 同口径）。 */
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
        val quota = CandidateSources.enforceQuota(words, curMap, curLocal, sources)
        if (quota != null) {
            words = quota.words
            curMap = quota.map
            curLocal = quota.local
            sources = quota.sources
        }
        val corr = (probes[preedit] ?: emptyList()).take(4) // ImeService.scheduleCorrectionProbe 只保留前 4 个词
        val strongExact = sources != null && sources.size == words.size && CandidateSources.hasStrongExactCandidate(sources)
        val allowPromote = !strongExact || PinyinCorrection.isRecoverableValidTypo(preedit)
        val order = PinyinCorrection.correctionOrder(preedit, corr, words, allowPromote)
        val merged = PinyinCorrection.mergeCorrections(order, words, curMap, curLocal)
        if (merged != null) {
            val oldSrc = sources
            if (oldSrc != null && oldSrc.size == words.size) {
                val srcMap = HashMap<String, Int>()
                for (i in words.indices) if (!srcMap.containsKey(words[i])) srcMap[words[i]] = oldSrc[i]
                sources = IntArray(merged.words.size) { i -> srcMap[merged.words[i]] ?: CandidateSources.CORRECTION }
            }
            words = merged.words
            curMap = merged.map
            curLocal = merged.local
        }
        return words
    }

    private fun pct(a: Int, b: Int): Double = if (b == 0) 0.0 else a * 100.0 / b
    private fun fmt(v: Double): String = "%.1f".format(Locale.ROOT, v)

    @Test fun evaluateTypingQuality() {
        val labels = loadLabels()
        val rows = loadSnapshots()
        val probes = readProbes()
        val preds = loadPredictions()
        assertTrue("缺 eval/typing_quality_failures.tsv", labels.isNotEmpty())
        assertTrue("快照与标签数量不一致: ${rows.size} vs ${labels.size}", rows.size == labels.size)

        val sb = StringBuilder()
        sb.append("# 米兰键盘（milanime）真实失败案例评测报告\n\n")
        sb.append("口径：产品层真实路径（CandidateFilter → CandidateRanker → CandidateSources.enforceQuota → PinyinCorrection probe 合并），")
        sb.append("全新安装无历史/无隐藏词/无本地联想，候选上限 40；联想数量为常用词首次上屏后引擎返回的候选数。\n\n")
        sb.append("## 指标总览（产品路径）\n\n")
        sb.append("| 指标 | 命中/样本 | 结果 | 达标线 | 判定 |\n|---|---:|---:|---:|---|\n")

        data class Stat(val name: String, var total: Int = 0, var top1: Int = 0, var top5: Int = 0)
        val stats = linkedMapOf(
            "accuracy" to Stat("准确率（全拼/长句）"),
            "jianpin" to Stat("简拼命中率（含混合简拼）"),
            "correction" to Stat("纠错命中率（产品路径）")
        )
        val misses = ArrayList<String>()
        val deltas = ArrayList<String>()
        for ((i, label) in labels.withIndex()) {
            if (label.cat == "prediction") continue
            val row = rows[i]
            val st = stats[label.cat] ?: continue
            val raw = row.cands
            val prod = productCandidates(row, probes)
            fun hit(list: List<String>, k: Int) = list.take(k).any { it in label.expected }
            st.total++
            if (hit(prod, 1)) st.top1++
            if (hit(prod, 5)) st.top5++
            if (hit(prod, 1) != hit(raw, 1) || hit(prod, 5) != hit(raw, 5)) {
                deltas.add("${label.cat}\t${label.input}\texpected=${label.expected.joinToString("|")}\traw=${raw.take(5)}\tprod=${prod.take(5)}")
            }
            if (!hit(prod, 5)) {
                misses.add("${label.cat}\t${label.input}\texpected=${label.expected.joinToString("|")}\tprod_top5=${prod.take(5)}\tnote=${label.note}")
            }
        }
        val predCounts = preds.map { it.count }
        val predAvg = if (predCounts.isEmpty()) 0.0 else predCounts.average()
        val predMin = predCounts.minOrNull() ?: 0
        val predValid = preds.count { it.committed == it.expected && it.flag }

        val acc = stats.getValue("accuracy")
        val jp = stats.getValue("jianpin")
        val corr = stats.getValue("correction")
        fun verdict(ok: Boolean) = if (ok) "达标" else "未达标"
        sb.append("| ${acc.name} Top1 | ${acc.top1}/${acc.total} | ${fmt(pct(acc.top1, acc.total))}% | ≥90% | ${verdict(pct(acc.top1, acc.total) >= 90.0)} |\n")
        sb.append("| ${acc.name} Top5 | ${acc.top5}/${acc.total} | ${fmt(pct(acc.top5, acc.total))}% | ≥95% | ${verdict(pct(acc.top5, acc.total) >= 95.0)} |\n")
        sb.append("| ${jp.name} Top5 | ${jp.top5}/${jp.total} | ${fmt(pct(jp.top5, jp.total))}% | ≥95% | ${verdict(pct(jp.top5, jp.total) >= 95.0)} |\n")
        sb.append("| ${jp.name} Top1 | ${jp.top1}/${jp.total} | ${fmt(pct(jp.top1, jp.total))}% | ≥80% | ${verdict(pct(jp.top1, jp.total) >= 80.0)} |\n")
        sb.append("| ${corr.name} Top1 | ${corr.top1}/${corr.total} | ${fmt(pct(corr.top1, corr.total))}% | ≥90% | ${verdict(pct(corr.top1, corr.total) >= 90.0)} |\n")
        sb.append("| ${corr.name} Top5 | ${corr.top5}/${corr.total} | ${fmt(pct(corr.top5, corr.total))}% | ≥95% | ${verdict(pct(corr.top5, corr.total) >= 95.0)} |\n")
        sb.append("| 联想平均数量 | ${preds.size} 个种子 | ${fmt(predAvg)} | ≥25 | ${verdict(predAvg >= 25.0)} |\n")
        sb.append("| 联想最少数量 | ${preds.size} 个种子 | $predMin | ≥15 | ${verdict(predMin >= 15)} |\n")
        sb.append("| 联想种子有效上屏 | $predValid/${preds.size} | ${fmt(pct(predValid, preds.size))}% | 100% | ${verdict(predValid == preds.size)} |\n\n")

        sb.append("## 分类明细\n\n")
        sb.append("| 类别 | 样本数 | Top1 命中 | Top1% | Top5 命中 | Top5% |\n|---|---:|---:|---:|---:|---:|\n")
        for (st in stats.values) {
            sb.append("| ${st.name} | ${st.total} | ${st.top1} | ${fmt(pct(st.top1, st.total))}% | ${st.top5} | ${fmt(pct(st.top5, st.total))}% |\n")
        }
        sb.append("\n## 产品层相对引擎快照变化的样例（${deltas.size}）\n\n")
        if (deltas.isEmpty()) sb.append("无\n") else for (d in deltas) sb.append("- ").append(d.replace("\t", " ｜ ")).append('\n')

        sb.append("\n## Top5 未命中明细（${misses.size}）\n\n")
        if (misses.isEmpty()) sb.append("无\n") else for (m in misses) sb.append("- ").append(m.replace("\t", " ｜ ")).append('\n')

        sb.append("\n## 联想数量明细\n\n")
        sb.append("| 输入 | 上屏词 | 实际提交 | 联想数 | prediction 标记 |\n|---|---|---|---:|---|\n")
        for (p in preds) {
            sb.append("| ${p.input} | ${p.expected} | ${p.committed.ifEmpty { "（未找到）" }} | ${p.count} | ${p.flag} |\n")
        }
        sb.append("\n> 评测集来源：用户真实反馈 + 历史评测失败样例 + 防回归守卫；不含真实用户隐私数据。\n")

        val out = File("../eval/typing_quality_report.md")
        out.writeText(sb.toString())
        assertTrue(out.length() > 0)
        println("typing quality eval: accuracy ${acc.top1}/${acc.top5} /${acc.total}, jianpin ${jp.top1}/${jp.top5} /${jp.total}, correction ${corr.top1}/${corr.top5} /${corr.total}, pred avg=${fmt(predAvg)} min=$predMin")
    }
}