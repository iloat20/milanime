package com.milanime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhonoCandidateMergerTest {
    @Test fun phonoCandidatesInsertAfterEightEngineCandidatesAndKeepEngineOrder() {
        val engine = (0 until 10).map { "词$it" }
        val merged = PhonoCandidateMerger.merge(engine, listOf("你号", "词0", "你号", "尼浩"))
        requireNotNull(merged)
        assertEquals(engine.take(8) + listOf("你号", "尼浩") + engine.drop(8), merged.words)
        assertArrayEquals(intArrayOf(0,1,2,3,4,5,6,7,-1,-1,8,9), merged.map)
        assertEquals(listOf(null,null,null,null,null,null,null,null,"你号","尼浩",null,null), merged.local.toList())
    }

    @Test fun shortEngineListShowsPhonoAfterAllEngineCandidates() {
        val merged = PhonoCandidateMerger.merge(listOf("你好", "拟好"), listOf("你号", "你好", "尼浩"), insertAfter = 8)
        requireNotNull(merged)
        assertEquals(listOf("你好", "拟好", "你号", "尼浩"), merged.words)
        assertArrayEquals(intArrayOf(0, 1, -1, -1), merged.map)
        assertEquals(listOf(null, null, "你号", "尼浩"), merged.local.toList())
    }

    @Test fun emptyOrAllDuplicatePhonoReturnsNull() {
        assertNull(PhonoCandidateMerger.merge(listOf("你好"), emptyList()))
        assertNull(PhonoCandidateMerger.merge(listOf("你好"), listOf("你好", "你好")))
        assertNull(PhonoCandidateMerger.merge(listOf("你好"), listOf(" ", "")))
    }

    @Test fun capsPhonoCountAndWordLength() {
        val merged = PhonoCandidateMerger.merge(
            listOf("甲"),
            listOf("一".repeat(49), "乙", "丙", "丁", "戊"),
            maxPhono = 3,
            maxWordChars = 48,
        )
        requireNotNull(merged)
        assertEquals(listOf("甲", "乙", "丙", "丁"), merged.words)
        assertArrayEquals(intArrayOf(0, -1, -1, -1), merged.map)
    }
}
