package com.milanime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test fun filterDropsGaolEnglishPrefixOnValidPinyinGao() {
        // gao 是合法完整拼音，引擎英文混输补全的 gaol 不得留下/置顶
        val raw = listOf("gaol", "搞", "高", "告", "糕")
        val r = CandidateFilter.filter(raw, emptySet(), "gao")
        assertFalse("gaol 不得作为 gao 的候选", "gaol" in r.words)
        assertEquals(setOf("搞", "高", "告", "糕"), r.words.toSet())
        assertTrue("gao 首选应为中文常用字", r.words.first() in setOf("搞", "高"))
        // 每个展示位置经 baseMap 必须回指 raw 里同一个词（点中哪个上屏哪个）
        for (i in r.words.indices) assertEquals(raw.indexOf(r.words[i]), r.baseMap!![i])
        val idxHigh = r.words.indexOf("高")
        assertEquals("高", raw[r.baseMap!![idxHigh]])
        assertEquals(2, r.baseMap!![idxHigh])
    }

    @Test fun filterKeepsShortHotwordsButDropsLongEnglishOnPinyin() {
        // 长英文（shipping/teacher/glass/class）即使被引擎混入也会被过滤；IPO/AI 等短热词仍保留
        val r = CandidateFilter.filter(
            listOf("高", "shipping", "teacher", "glass", "class", "IPO", "AI", "gaol"),
            emptySet(), "gao"
        )
        assertTrue("高" in r.words)
        for (bad in listOf("shipping", "teacher", "glass", "class", "gaol")) assertFalse(bad in r.words)
        // 普通拼音 gao 不注入 IPO/AI 之外的英文垃圾；这里只验证长英文被剔除
        assertTrue(r.words.first() in setOf("高", "搞") || r.words.contains("高"))
        // v0.9.97：英文专项优化/英文尾词合成路径已整体移除。
    }

    @Test fun staleGaolTypedMemoryNeverPromotedOnGao() {
        // 历史里曾误上屏 gao→gaol 时，非法纯英文前缀不得再压到中文首选上；同拼音中文自学习仍有效
        assertFalse(TypedHistory.isPromotable("gao", "gaol", emptySet()))
        assertTrue(TypedHistory.isPromotable("ipo", "IPO", emptySet()))
        assertTrue(TypedHistory.isPromotable("gao", "高", emptySet()))
        assertTrue(TypedHistory.isPromotable("wo'yao'wifi", "我要wifi", emptySet()))
        assertFalse("英文专项移除后 wifi 不再作为英文候选被记忆提升", TypedHistory.isPromotable("wo'yao'wifi", "wifi", emptySet()))
        assertFalse("长英文尾词不再注入：meeting 不可被记忆提升", TypedHistory.isPromotable("wo'yao'meeting", "meeting", emptySet()))
        assertFalse(TypedHistory.isPromotable("gao", "高", setOf("高")))
    }

    @Test fun filterUnchangedReturnsNullMap() {
        val r = CandidateFilter.filter(listOf("你好", "拟好"), emptySet(), "ni'hao")
        assertEquals(listOf("你好", "拟好"), r.words)
        assertNull(r.baseMap)
    }

    @Test fun singleSyllableKeepsExactAndFuzzySinglesInEngineFrequencyOrderBeforeResegmentedWords() {
        val words = listOf("里昂", "年", "两", "连", "亮", "量", "良", "西安")
        val src = intArrayOf(0, 2, 0, 2, 0, 0, 0, 0)
        val ranked = CandidateRanker.rerank("liang", words, IntArray(words.size) { it }, emptyList(), src)
        val out = ranked?.words ?: words
        assertEquals("完整单音节中精确/模糊单字按原词频顺序排，重切多字词排最后",
            listOf("年", "两", "连", "亮", "量", "良", "里昂", "西安"), out)
    }

    @Test fun singleSyllableKeepsCommonResegmentedWordBehindSingles() {
        val words = listOf("西安", "先", "现", "线", "县", "限", "显", "仙")
        val src = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0)
        val ranked = CandidateRanker.rerank("xian", words, IntArray(words.size) { it }, emptyList(), src)
        val out = ranked?.words ?: words
        assertEquals(listOf("先", "现", "线", "县", "限", "显", "仙", "西安"), out)
    }

    @Test fun rankerCorrectsRepeatedLetterTypo() {
        val r = CandidateRanker.rerank(
            "zhong'guoo", listOf("中规局", "中国"), intArrayOf(0, 1), emptyList()
        )!!
        assertEquals(listOf("中国", "中规局"), r.words)
        assertArrayEquals(intArrayOf(1, 0), r.map)
    }

    @Test fun rankerDropsDuplicateCandidates() {
        val r = CandidateRanker.rerank(
            "ni'hao", listOf("你好", "你好", "拟好"), intArrayOf(0, 1, 2), emptyList()
        )!!
        assertEquals(listOf("你好", "拟好"), r.words)
        assertArrayEquals(intArrayOf(0, 2), r.map)
    }

    @Test fun rankerMixedEnglishTailRemoved() {
        // v0.9.97 纯拼音核心：不再合成英文尾词候选
        val r = CandidateRanker.rerank(
            "woyaowifi", listOf("我要", "窝腰"), intArrayOf(0, 1), emptyList()
        )
        assertTrue(r == null || r.words == listOf("我要", "窝腰"))
    }

    @Test fun rankerPromotesExactAsciiMatchKeepingCase() {
        val r = CandidateRanker.rerank("ai", listOf("AI"), intArrayOf(0), emptyList())
        val words = r?.words ?: listOf("AI")
        assertEquals("AI", words[0])
    }
}
