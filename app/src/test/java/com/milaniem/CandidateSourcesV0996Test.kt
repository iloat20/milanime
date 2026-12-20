package com.milaniem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.96（P2-3）：来源编码、Filter/Ranker 透传与配额隔离真的生效，且保持 map/local 一致。 */
class CandidateSourcesV0996Test {
    @Test fun jniEncodingRoundTripsAllSevenSources() {
        for (s in 0..6) {
            val d = CandidateSources.decode(CandidateSources.encode("你好", s))
            assertEquals("你好", d.word)
            assertEquals(s, d.source)
        }
        val legacy = CandidateSources.decode("plain")
        assertEquals("plain", legacy.word)
        assertEquals(CandidateSources.EXACT, legacy.source)
    }

    @Test fun filterAndRankerCarrySourcesAndQuotaKeepsPrimaryFirst() {
        // 模拟长句变体（动态）排在前面 + 大量纠错，正常精确候选在中后部
        val words = ArrayList<String>()
        val sources = ArrayList<Int>()
        repeat(6) { words.add("变体$it"); sources.add(CandidateSources.DYNAMIC) }
        repeat(10) { words.add("纠错$it"); sources.add(CandidateSources.CORRECTION) }
        words.add("你好"); sources.add(CandidateSources.EXACT)
        words.add("你号"); sources.add(CandidateSources.DYNAMIC)
        val filtered = CandidateFilter.filter(words, emptySet(), "nihao", sources.toIntArray())
        assertEquals(words, filtered.words)
        assertNotNull(filtered.sources)
        assertEquals(CandidateSources.EXACT, filtered.sources!![16])
        // 动态首项被移到正常候选之后，纠错配额保留前 4 条，其余稳定移到尾部
        val quota = CandidateSources.enforceQuota(words, null, null, sources.toIntArray())
        assertNotNull(quota)
        val q = quota!!
        assertEquals("你好", q.words[0])
        assertEquals(CandidateSources.EXACT, q.sources[0])
        // 配额是“前段最多 4 条，溢出稳定移尾部”，不丢候选；第 5 条纠错必须位于所有非纠错候选之后
        val corrPositions = q.sources.indices.filter { q.sources[it] == CandidateSources.CORRECTION }
        assertEquals(10, corrPositions.size)
        val lastNonCorr = q.sources.indices.last { q.sources[it] != CandidateSources.CORRECTION }
        assertTrue(corrPositions[3] < lastNonCorr)
        assertTrue(corrPositions[4] > lastNonCorr)
        assertTrue(q.words.size == words.size)
        // 对应 map 随机打乱后仍保持词面绑定
        val map = IntArray(words.size) { words.size - 1 - it }
        val quota2 = CandidateSources.enforceQuota(words, map, null, sources.toIntArray())!!
        for (i in quota2.words.indices) assertEquals(words[words.size - 1 - quota2.map!![i]], quota2.words[i])
    }

    @Test fun rankerAppliesSourceQuotaWithoutChangingExistingNormalOrder() {
        val words = ArrayList<String>()
        val src = ArrayList<Int>()
        repeat(6) { words.add("变体$it"); src.add(CandidateSources.DYNAMIC) }
        repeat(10) { words.add("纠错$it"); src.add(CandidateSources.CORRECTION) }
        words.add("你好"); src.add(CandidateSources.EXACT)
        val r = CandidateRanker.rerank("nihao", words, IntArray(words.size) { it }, emptyList(), src.toIntArray())
        assertNotNull("动态首项/超配额纠错时必须产出受限结果", r)
        val out = r!!
        // 正常首选提到第一；纠错前 4 条保留在前段，溢出 6 条稳定移到所有非纠错候选之后
        assertEquals("你好", out.words[0])
        assertEquals(CandidateSources.EXACT, out.sources!![0])
        val corrPos = out.sources!!.indices.filter { out.sources!![it] == CandidateSources.CORRECTION }
        assertEquals(10, corrPos.size)
        // 配额保持原始相对顺序：前 4 条纠错仍在原相对位置，溢出 6 条稳定移到所有候选尾部。
        val n = out.words.size
        assertEquals(6, n - corrPos[4])
        for (k in 0 until 6) assertEquals(CandidateSources.CORRECTION, out.sources!![n - 1 - k])
        assertTrue(corrPos[3] < corrPos[4])
        assertTrue(out.words.size == words.size)
    }

    @Test fun noPrimaryKeepsOrderUntouched() {
        val words = listOf("甲", "乙", "丙")
        val src = intArrayOf(CandidateSources.DYNAMIC, CandidateSources.DYNAMIC, CandidateSources.DYNAMIC)
        assertNull(CandidateSources.enforceQuota(words, null, null, src))
    }
}
