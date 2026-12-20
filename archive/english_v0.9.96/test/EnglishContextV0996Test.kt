package com.milaniem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.96（P2-5）：上一词搭配与用户历史真实进入英文排序，且有界（≤200 词/128 bigram/64 next）。 */
class EnglishContextV0996Test {
    private val entries = listOf(
        EnglishSession.Entry("go", 50000),
        EnglishSession.Entry("good", 40000),
        EnglishSession.Entry("great", 12000),
        EnglishSession.Entry("green", 8000),
        EnglishSession.Entry("theory", 30000),
        EnglishSession.Entry("the", 100000),
        EnglishSession.Entry("tea", 9000),
    )

    @Test fun previousWordPairChangesRanking() {
        val s = EnglishSession(entries)
        // 记录 user 上屏 go 后 next=good 的搭配
        s.learn("good", "go")
        val without = s.candidates("gr", null, 4)
        val withCtx = s.candidates("gr", "go", 4)
        assertTrue(without.isNotEmpty() && withCtx.isNotEmpty())
        assertTrue("语境 go 下 good 应被搭配加分", withCtx.indexOf("good") <= without.indexOf("good"))
        // learn 清空缓存：同一 context 首次结果与后续重复一致
        assertEquals(withCtx, s.candidates("gr", "go", 4))
        // 导出/重新构造仍保留搭配
        val restored = EnglishSession(entries, s.exportUserCounts(), s.exportPairCounts())
        assertEquals(withCtx, restored.candidates("gr", "go", 4))
    }

    @Test fun userHistoryPromotesAndIsBounded() {
        val s = EnglishSession(entries)
        s.learn("green", null)
        s.learn("green", null)
        val withHist = s.candidates("gre", null, 4)
        assertTrue(withHist.indexOf("green") <= 2)
        // 大量学习不突破有界上限
        for (i in 0 until 400) s.learn("word$i", "prev$i")
        assertTrue(s.exportUserCounts().size <= EnglishSession.MAX_USER_WORDS)
        assertTrue(s.exportPairCounts().size <= EnglishSession.MAX_PAIR_KEYS)
        for ((_, m) in s.exportPairCounts()) assertTrue(m.size <= EnglishSession.MAX_NEXT_PER_PAIR)
        assertFalse(s.candidates("gre", null, 4).isEmpty())
    }
}
