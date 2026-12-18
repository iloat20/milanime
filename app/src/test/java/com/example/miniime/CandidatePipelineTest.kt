package com.example.miniime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CandidatePipelineTest {
    @Test fun filterRemovesHiddenWordsAndRemapsEngineIds() {
        val r = CandidateFilter.filter(listOf("你好", "你好像", "你好好", "拟好"), setOf("你好像"))
        assertEquals(listOf("你好", "你好好", "拟好"), r.words)
        assertArrayEquals(intArrayOf(0, 2, 3), r.baseMap)
    }

    @Test fun filterDropsPseudoMixedCandidates() {
        val r = CandidateFilter.filter(
            listOf("变小", "变小nxiao", "边笑nxiao", "边笑"), emptySet(), "bian'xiao"
        )
        assertEquals(listOf("变小", "边笑"), r.words)
        assertArrayEquals(intArrayOf(0, 3), r.baseMap)
    }

    @Test fun filterDropsEnglishWhenCompletePinyinHasChinese() {
        val r = CandidateFilter.filter(listOf("你", "night", "泥", "拟"), emptySet(), "ni")
        assertEquals(listOf("你", "泥", "拟"), r.words)
        assertArrayEquals(intArrayOf(0, 2, 3), r.baseMap)
    }

    @Test fun filterUnchangedReturnsNullMap() {
        val r = CandidateFilter.filter(listOf("你好", "拟好"), emptySet(), "ni'hao")
        assertEquals(listOf("你好", "拟好"), r.words)
        assertNull(r.baseMap)
    }

    @Test fun rankerCorrectsRepeatedLetterTypo() {
        val r = CandidateRanker.rerank(
            "zhong'guoo", listOf("中规局", "中国"), intArrayOf(0, 1), emptyList()
        )!!
        assertEquals(listOf("中国", "中规局"), r.words)
        assertArrayEquals(intArrayOf(1, 0), r.map)
    }

    @Test fun rankerBuildsMixedEnglishTail() {
        val r = CandidateRanker.rerank(
            "wo'yao'meeting", listOf("我要", "窝腰"), intArrayOf(0, 1), emptyList()
        )!!
        assertEquals(listOf("我要meeting", "窝腰meeting", "我要", "窝腰"), r.words)
        assertArrayEquals(intArrayOf(-1, -1, 0, 1), r.map)
    }

    @Test fun rankerDropsDuplicateCandidates() {
        val r = CandidateRanker.rerank(
            "ni'hao", listOf("你好", "你好", "拟好"), intArrayOf(0, 1, 2), emptyList()
        )!!
        assertEquals(listOf("你好", "拟好"), r.words)
        assertArrayEquals(intArrayOf(0, 2), r.map)
    }
}
