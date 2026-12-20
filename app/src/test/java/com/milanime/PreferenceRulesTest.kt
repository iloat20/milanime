package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreferenceRulesTest {
    @Test fun candidateMaxNormalization() {
        assertEquals(4, PreferenceRules.normalizeCandMax(4))
        assertEquals(5, PreferenceRules.normalizeCandMax(5))
        assertEquals(6, PreferenceRules.normalizeCandMax(6))
        assertEquals(8, PreferenceRules.normalizeCandMax(8))
        assertEquals(8, PreferenceRules.normalizeCandMax(3))
        assertEquals(8, PreferenceRules.normalizeCandMax(99))
    }

    @Test fun candidateSlotsByLength() {
        // 单字保持所选个数；两字词最多 6；三字/四字固定 5（受设置上限约束）
        assertEquals(8, PreferenceRules.candidateSlotLimit(8, "看"))
        assertEquals(8, PreferenceRules.candidateSlotLimit(8, "\uD83D\uDC40"))
        assertEquals(6, PreferenceRules.candidateSlotLimit(8, "你好"))
        assertEquals(5, PreferenceRules.candidateSlotLimit(8, "你好吗"))
        assertEquals(5, PreferenceRules.candidateSlotLimit(8, "四个汉字"))
        assertEquals(6, PreferenceRules.candidateSlotLimit(8, "五个汉字啊"))
        assertEquals(5, PreferenceRules.candidateSlotLimit(6, "你好吗"))
        assertEquals(4, PreferenceRules.candidateSlotLimit(4, "你好吗"))
    }

    @Test fun fiveSlotPreferenceOnlyForThreeAndFourCodePoints() {
        assertTrue(PreferenceRules.prefersFiveSlots("你好吗"))
        assertTrue(PreferenceRules.prefersFiveSlots("四个汉字"))
        assertFalse(PreferenceRules.prefersFiveSlots("你好"))
        assertFalse(PreferenceRules.prefersFiveSlots("看"))
        assertFalse(PreferenceRules.prefersFiveSlots("\uD83D\uDC40\uD83D\uDC40"))
        assertFalse(PreferenceRules.prefersFiveSlots(null))
    }

    @Test fun fontAndHeightNormalization() {
        assertTrue(PreferenceRules.CAND_FONT_DEFAULT >= 19f) // v0.9.86：固定候选字号 20sp
        assertEquals(19f, PreferenceRules.CAND_FONT_DEFAULT, 0.0001f)
        // 产品决策：字号彻底固定单一常量，任何历史设置值均归一为 20sp
        assertEquals(19f, PreferenceRules.normalizeCandFontSp(17.5f), 0.0001f)
        assertEquals(19f, PreferenceRules.normalizeCandFontSp(13.2f), 0.0001f)
        assertEquals(19f, PreferenceRules.normalizeCandFontSp(19f), 0.0001f)
        assertEquals(19f, PreferenceRules.normalizeCandFontSp(19f), 0.0001f)
        assertEquals(19f, PreferenceRules.normalizeCandFontSp(22f), 0.0001f)
        assertEquals(19f, PreferenceRules.normalizeCandFontSp(Float.NaN), 0.0001f)
        // v0.9.120：默认高度再调低 1.10→1.00，允许 0.92 紧凑档；旧默认/旧档位迁移到 1.00。
        assertEquals(1.00f, PreferenceRules.HEIGHT_DEFAULT, 0.0001f)
        assertEquals(0.92f, PreferenceRules.HEIGHT_MIN, 0.0001f)
        assertEquals(1.00f, PreferenceRules.normalizeHeightScale(1.18f), 0.0001f)
        assertEquals(1.00f, PreferenceRules.normalizeHeightScale(1.10f), 0.0001f)
        assertEquals(1.00f, PreferenceRules.normalizeHeightScale(1.08f), 0.0001f)
        assertEquals(1.00f, PreferenceRules.normalizeHeightScale(0.90f), 0.0001f)
        assertEquals(0.92f, PreferenceRules.normalizeHeightScale(0.92f), 0.0001f)
        assertEquals(1.00f, PreferenceRules.normalizeHeightScale(1.00f), 0.0001f)
        assertEquals(1.30f, PreferenceRules.normalizeHeightScale(1.30f), 0.0001f)
        assertEquals(1.40f, PreferenceRules.normalizeHeightScale(2.0f), 0.0001f)
        assertEquals(1.00f, PreferenceRules.normalizeHeightScale(Float.NaN), 0.0001f)
    }
}
