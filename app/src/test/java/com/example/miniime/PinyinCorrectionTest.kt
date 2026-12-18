package com.example.miniime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinyinCorrectionTest {
    @Test fun correctsInvalidInputWithDeletionVariants() {
        val v = PinyinCorrection.variants("nih'kao")
        assertTrue("应包含删去多余字母 k 后的 nihao，实际=$v", v.contains("nihao"))
        assertTrue("变体数不超过上限", v.size <= PinyinCorrection.MAX_VARIANTS)
    }

    @Test fun skipsValidPinyinAndShorthand() {
        assertTrue(PinyinCorrection.variants("ni'hao").isEmpty())
        assertTrue(PinyinCorrection.variants("nihao").isEmpty())
        assertTrue(PinyinCorrection.variants("w's'y'w").isEmpty())
        assertTrue(PinyinCorrection.variants("ha'o").isEmpty())
    }

    @Test fun touchPredecoderPrefersDirectionalNeighbor() {
        val right = TouchPredecoder.preferredNeighbors('h', 0.38f, -0.05f)
        assertTrue("向右落点应优先 j，实际=$right", right.firstOrNull() == 'j')
        val left = TouchPredecoder.preferredNeighbors('h', -0.38f, 0.0f)
        assertTrue("向左落点应优先 g，实际=$left", left.firstOrNull() == 'g')
        assertTrue(TouchPredecoder.preferredNeighbors('h', 0.05f, 0.02f).isEmpty())
    }

    @Test fun touchPreferredNeighborComesFirstInVariants() {
        val raw = "nifkao"
        val dx = FloatArray(raw.length) { Float.NaN }
        val dy = FloatArray(raw.length) { Float.NaN }
        // 第三个字母 f 的落点偏向右边的 g（实际可能是想按 g）
        dx[2] = 0.35f; dy[2] = 0.0f
        val v = PinyinCorrection.variants(raw, dx, dy)
        assertTrue("触点预解码应把 f→g 的 nihao? 或合法邻键变体排在首位，实际=$v",
            v.isNotEmpty() && !v[0].startsWith("nif"))
        assertEquals("变体应去重", v.toSet().size, v.size)
        assertFalse(v.any { it == raw })
    }
}
