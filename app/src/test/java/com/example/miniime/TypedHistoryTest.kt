package com.example.miniime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TypedHistoryTest {
    @Test fun normalizeKeyTrimsAndLowercases() {
        assertEquals("ni'hao", TypedHistory.normalizeKey("  Ni'Hao "))
        assertEquals("xian", TypedHistory.normalizeKey("XIAN"))
        assertEquals("xi'an", TypedHistory.normalizeKey("Xi'An"))
    }

    @Test fun promoteMoveExistingToFrontWithoutMap() {
        val p = TypedHistory.promote("拟好", listOf("你好", "拟好", "你好像"), null)!!
        assertEquals(listOf("拟好", "你好", "你好像"), p.words)
        assertArrayEquals(intArrayOf(1, 0, 2), p.map)
        assertNull(p.localWords)
    }

    @Test fun promoteMoveExistingToFrontWithEngineMap() {
        val p = TypedHistory.promote("乙", listOf("甲", "乙", "丙"), intArrayOf(5, 2, 9))!!
        assertEquals(listOf("乙", "甲", "丙"), p.words)
        assertArrayEquals(intArrayOf(2, 5, 9), p.map)
        assertNull(p.localWords)
    }

    @Test fun promoteMissingInsertsSyntheticFirst() {
        val p = TypedHistory.promote("上过的词", listOf("甲", "乙"), intArrayOf(3, 7))!!
        assertEquals(listOf("上过的词", "甲", "乙"), p.words)
        assertArrayEquals(intArrayOf(-1, 3, 7), p.map)
        val local = p.localWords!!
        assertEquals("上过的词", local[0])
        assertNull(local[1])
        assertNull(local[2])
    }

    @Test fun promoteAlreadyFirstOrEmptyIsNoop() {
        assertNull(TypedHistory.promote("你好", listOf("你好", "拟好"), null))
        assertNull(TypedHistory.promote("", listOf("你好"), null))
        assertNull(TypedHistory.promote("你好", emptyList(), null))
    }
}
