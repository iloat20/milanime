package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * 主线程预算纪律的 JVM 侧度量（v0.9.84）。
 *
 * 引擎解码/重排在 milanime-engine 线程完成（ImeService.pushSnapshotAsync），主线程只做：
 * 候选过滤 CandidateFilter.filter + 重排 CandidateRanker.rerank + 候选栏 setState。
 * 这里度量其中纯 Kotlin 的「过滤 + 重排」部分，确认远低于每键 8ms 预算。
 * 只做本机 JVM 代理度量（不代表真机 ART），断言留有宽松余量避免 CI 抖动。
 */
class MainThreadBudgetTest {

    private fun pct(sorted: DoubleArray, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val i = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
        return sorted[i]
    }

    private fun bench(preedit: String, words: List<String>, rounds: Int): DoubleArray {
        val ids = IntArray(words.size) { it }
        val plan = CandidateRanker.plan(preedit)
        // warmup
        repeat(50) {
            val f = CandidateFilter.filter(words, emptySet(), preedit)
            CandidateRanker.rerank(plan, preedit, f.words, ids, emptyList())
        }
        val samples = DoubleArray(rounds)
        for (r in 0 until rounds) {
            val t0 = System.nanoTime()
            val f = CandidateFilter.filter(words, emptySet(), preedit)
            val planned = CandidateRanker.plan(preedit)
            val out = CandidateRanker.rerank(planned, preedit, f.words, ids, emptyList())?.words ?: f.words
            // 模拟候选栏 setState 需要的最少工作：持有结果
            @Suppress("UNUSED_VARIABLE") val n = out.size
            samples[r] = (System.nanoTime() - t0) / 1_000_000.0
        }
        samples.sort()
        return samples
    }

    @Test fun mainThreadPostProcessWithinBudget() {
        val pool = listOf(
            "今天", "今天天", "金田", "进天", "近田", "津贴", "仅填", "紧贴", "斤田", "锦田",
            "今天天气", "今天天汽", "今天天器", "今天天齐", "今天天棋", "今天甜气", "今天添气",
            "今天天启", "今天恬气", "今天天奇", "今天填气", "今天天弃", "今天天泣", "今天天起",
            "今天天七", "今天天妻", "今天天欺", "今天天漆", "今天天砌", "今天天息"
        )
        val cases = listOf(
            "jin'tian'tian'qi" to pool,
            "ni'hao" to listOf("你好", "拟好", "你号", "泥壕", "你豪", "逆号", "尼豪", "匿号"),
            "n's's'd" to listOf("你身上", "年少时", "你是谁", "你身上啊", "你试试", "年少的", "你说的"),
            "diushi" to listOf("丢失", "都市", "都是", "笃实", "堵市", "读诗", "度日", "毒誓")
        )
        val all = StringBuilder()
        for ((pre, words) in cases) {
            val s = bench(pre, words, 300)
            val mean = s.average()
            val p50 = pct(s, 0.50); val p95 = pct(s, 0.95); val p99 = pct(s, 0.99)
            all.append(String.format(Locale.ROOT, "%s mean=%.3f p50=%.3f p95=%.3f p99=%.3f max=%.3f ms%n", pre, mean, p50, p95, p99, s.last()))
            // 预算：主线程纯 Kotlin 后处理均值 < 8ms（目标远低于此，实测应为亚毫秒）
            assertTrue("$pre mean=${mean}ms 超过 8ms 预算", mean < 8.0)
        }
        println("[MainThreadBudgetTest] 主线程过滤+重排代理耗时:\n$all")
    }

    /** 精确优先：diushi 的精确结果「丢失」不能被纠错/联想候选挤掉首位。 */
    @Test fun exactMatchKeepsHeadForDiushi() {
        val words = listOf("丢失", "都市", "都是", "笃实")
        val f = CandidateFilter.filter(words, emptySet(), "diu'shi")
        val r = CandidateRanker.rerank("diu'shi", f.words, IntArray(f.words.size) { it }, emptyList())
        val out = r?.words ?: f.words
        assertEquals("丢失", out.first())
    }

    /** 组字态下纠错型预编辑 n's's'd：引擎给的首选（你身上的）仍保留在前列，不被后处理改写为其它词。 */
    @Test fun shortenedPreeditKeepsEngineHead() {
        val words = listOf("你身上的", "年少时", "你是谁", "你身上", "你试试")
        val f = CandidateFilter.filter(words, emptySet(), "n's's'd")
        val r = CandidateRanker.rerank("n's's'd", f.words, IntArray(f.words.size) { it }, emptyList())
        val out = r?.words ?: f.words
        assertEquals("你身上的", out.first())
        assertTrue(out.containsAll(listOf("你身上的", "年少时", "你是谁")))
    }
}