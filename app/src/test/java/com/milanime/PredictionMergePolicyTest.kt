package com.milanime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PredictionMergePolicyTest {
    @Test fun predictionClickMapsEveryDisplaySlotIncludingLocalAndEngineDuplicates() {
        val engine = listOf("你好", "你", "拟好", "今天")
        val merged = PredictionMergePolicy.merge(engine, null, listOf("你好吗", "你好", "今天天气"))
        // 本地联想排前，引擎重复词只保留一次并回指引擎快照下标
        assertEquals(listOf("你好吗", "你好", "今天天气", "你", "拟好", "今天"), merged.words)
        assertArrayEquals(intArrayOf(-1, 0, -1, 1, 2, 3), merged.map)
        val local = merged.localWords
        for (i in merged.words.indices) {
            val engineIndex = merged.map!![i]
            if (engineIndex < 0) {
                assertEquals("纯本地联想点击必须上屏显示词", merged.words[i], local[i])
            } else {
                assertNull(local[i])
                assertEquals("引擎联想点击必须命中显示词对应的快照词", merged.words[i], engine[engineIndex])
            }
        }
    }

    @Test fun predictionMergeRespectsBaseMapAfterFilteringAndHidden() {
        // 过滤后 list=[丙,甲,乙]，baseMap=[快照下标2,0,1]（原始快照=[甲,乙,丙]）
        val engine = listOf("丙", "甲", "乙")
        val snapshot = listOf("甲", "乙", "丙")
        val baseMap = intArrayOf(2, 0, 1)
        val merged = PredictionMergePolicy.merge(engine, baseMap, listOf("丙", "本地词"))
        assertEquals(listOf("丙", "本地词", "甲", "乙"), merged.words)
        assertArrayEquals(intArrayOf(2, -1, 0, 1), merged.map)
        assertEquals(-1, merged.map!![1])
        assertEquals("本地词", merged.localWords[1])
        assertNull(merged.localWords[0])
        assertEquals(2, merged.map!![0]) // 点「丙」选引擎快照下标2
        assertEquals("丙", snapshot[merged.map!![0]]) // 必须命中快照里同一个词，不能落到 1（乙）
    }

    @Test fun predictionMergeIdentityHasNullMap() {
        val merged = PredictionMergePolicy.merge(listOf("甲", "乙"), null, emptyList())
        assertNull(merged.map)
        assertEquals(listOf("甲", "乙"), merged.words)
    }

    @Test fun predictionMergeStaysWithinFortyAndKeepsLocalFirst() {
        val engine = (1..48).map { "引擎$it" }
        val local = (1..12).map { "本地$it" } + listOf("引擎1", "本地1")
        val merged = PredictionMergePolicy.merge(engine, null, local)
        assertEquals(40, merged.words.size)
        assertEquals("本地1", merged.words.first())
        assertEquals(merged.words.size, merged.words.toSet().size)
        assertTrue("本地词应优先展示", merged.words.take(12).all { it.startsWith("本地") })
        assertEquals("本地1", merged.localWords[0])
        assertNull(merged.localWords[12])
        assertEquals(0, merged.map!![12])
    }

    @Test fun predictionBackspaceDismissesOnlyInPredictionState() {
        org.junit.Assert.assertTrue(PredictionMergePolicy.shouldDismissPredictionOnBackspace(true, true, false))
        org.junit.Assert.assertFalse("组字态退格仍删拼音", PredictionMergePolicy.shouldDismissPredictionOnBackspace(true, true, true))
        org.junit.Assert.assertFalse("普通态退格仍删字", PredictionMergePolicy.shouldDismissPredictionOnBackspace(true, false, false))
        org.junit.Assert.assertFalse("英文态不受影响", PredictionMergePolicy.shouldDismissPredictionOnBackspace(false, true, false))
    }
}
