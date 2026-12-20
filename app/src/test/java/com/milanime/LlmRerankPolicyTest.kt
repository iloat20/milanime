package com.milanime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class LlmRerankPolicyTest {
    @Test fun keepsEngineTopWhenScoresClose() {
        // 首选 -3.0，最高候选 -2.7 未超过 0.35 裕量：保留 0 在首位，仅重排尾部
        val order = LlmRerankPolicy.reorder(floatArrayOf(-3.0f, -2.9f, -2.8f, -3.1f, -2.7f), 5)
        assertArrayEquals(intArrayOf(0, 4, 2, 1, 3), order)
    }

    @Test fun promotesClearlyBetterCandidate() {
        val order = LlmRerankPolicy.reorder(floatArrayOf(-3.0f, -1.0f, -2.0f, -4.0f), 4)
        assertArrayEquals(intArrayOf(1, 2, 0, 3), order)
    }

    @Test fun invalidScoresKeepIdentity() {
        val scores = floatArrayOf(-1e30f, -1.0f, -2.0f)
        assertArrayEquals(intArrayOf(0, 1, 2), LlmRerankPolicy.reorder(scores, 3))
        assertArrayEquals(intArrayOf(0, 1), LlmRerankPolicy.reorder(floatArrayOf(Float.NaN, -1f), 2))
    }

    @Test fun unscoredTailPreservedAfterScored() {
        val order = LlmRerankPolicy.reorder(floatArrayOf(-3.0f, -3.1f, -2.8f), 6)
        // 前 3 个参与打分并按策略排序，后 3 个保持原顺序追加
        assertArrayEquals(intArrayOf(0, 2, 1, 3, 4, 5), order)
    }

    @Test fun reorderRemapsSelectionIndexEvenWhenOriginalMapIsIdentity() {
        // 真机「点中的词 ≠ 上屏的词」：LLM 重排后点新位置 i 必须回指旧位置 order[i] / 原引擎下标
        val order = LlmRerankPolicy.reorder(floatArrayOf(-3.0f, -1.0f, -2.0f, -4.0f), 4)
        assertArrayEquals(intArrayOf(1, 2, 0, 3), order)
        val words = listOf("津贴表", "剪贴板", "交通部", "今天")
        val wordsAfter = order.map { words[it] }
        val newMapIdentity = IntArray(order.size) { LlmRerankPolicy.remapEngineIndex(order[it], null) }
        assertArrayEquals(intArrayOf(1, 2, 0, 3), newMapIdentity)
        // 点击新展示第 1 项（剪贴板）应映射回引擎下标 1
        assertEquals(1, newMapIdentity[0])
        assertEquals("剪贴板", wordsAfter[0])
        assertEquals(words[newMapIdentity[0]], wordsAfter[0])
        // 原展示映射非恒等（含本地合成 -1 与过滤后的引擎下标）也要保持对应
        val oldMap = intArrayOf(5, 7, -1, 9)
        val newMap = IntArray(order.size) { LlmRerankPolicy.remapEngineIndex(order[it], oldMap) }
        assertArrayEquals(intArrayOf(7, -1, 5, 9), newMap)
        for (i in newMap.indices) assertEquals(order[i], oldMap.indexOf(newMap[i]))
    }
}