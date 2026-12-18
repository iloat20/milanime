package com.example.miniime

import org.junit.Assert.assertArrayEquals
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
}
