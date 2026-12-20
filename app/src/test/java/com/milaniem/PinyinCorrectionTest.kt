package com.milaniem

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

    // ------------------------------------------------------------------
    // 用户反馈的四个例子：逐条记录纠错层实际输出与理由
    // ------------------------------------------------------------------

    /**
     * 例 1："na'a's's'x"。
     * 分隔符去掉后整串 naassx 无法完整切分（x 残留），且并非纯声母简拼（na 为多字母段），
     * 纠错层介入。分段级纠错把辅音段 s/x 补成合法音节（sa/se/si/su、xi/xu），
     * 基线候选为 na+a+sa+sa+xi = naasasaxi；下列候选均能被 segmentCount 完整切分。
     */
    @Test fun exampleNaAssxProducesSegmentedVariants() {
        val v = PinyinCorrection.variants("na'a's's'x")
        val expected = listOf(
            "naasasaxi", "naasesaxi", "naasisaxi", "naasusaxi",
            "naasasexi", "naasasixi", "naasasuxi", "naasasaxu"
        )
        assertEquals(expected, v)
        assertTrue("每个候选都必须是合法全拼序列", v.all { CandidateRanker.segmentCount(it) > 0 })
        assertEquals("候选去重", v.toSet().size, v.size)
    }

    /**
     * 例 2："bian'xiao"。
     * 两段 bian、xiao 本身都是合法全拼，去掉分隔符后的整串 bianxiao 也能被
     * segmentCount 切分为 2 个音节（bian|xiao）——输入本身合法，纠错层无需介入，返回空。
     * 若实际选词错误，属于引擎排序/词典层问题，不在本纠错层重复生成变体。
     */
    @Test fun exampleBianXiaoValidRawReturnsEmpty() {
        assertTrue(CandidateRanker.segmentCount("bianxiao") == 2)
        assertTrue(PinyinCorrection.variants("bian'xiao").isEmpty())
        assertTrue(PinyinCorrection.variants("bianxiao").isEmpty())
    }

    /**
     * 例 3："o'o'y"。
     * 三段都是单字母，但 o 是元音、不是合法声母，因此不能按纯简拼跳过；整串 ooy 切分失败，
     * 纠错层介入。输出以低代价的颠倒/删除/邻键/插入改法为主，候选均为合法音节序列。
     */
    @Test fun exampleOoOyProducesValidVariants() {
        val v = PinyinCorrection.variants("o'o'y")
        val expected = listOf(
            "oyo", "oo", "oou", "ooya", "ooye", "ooyi", "ooyo", "ooyu"
        )
        assertEquals(expected, v)
        assertTrue(v.all { CandidateRanker.segmentCount(it) > 0 })
        assertEquals(v.toSet().size, v.size)
    }

    /**
     * 例 4："q'w'd'w"。
     * 四段 q/w/d/w 全部是合法单字母声母，属于纯声母简拼，不是错拼，纠错层直接跳过返回空。
     */
    @Test fun exampleQwdwPureInitialsReturnsEmpty() {
        assertTrue(PinyinCorrection.variants("q'w'd'w").isEmpty())
    }

    /**
     * 截图反馈例："s'j'a'k'n'z"。
     * 单字母段中夹杂元音 a（非声母），不能按纯简拼跳过；分段级纠错把辅音段补成合法音节，
     * 产出可被引擎结合词频/上下文择优的候选串（截图里的「时间啊/使劲啊…」由引擎层给出）。
     */
    @Test fun screenshotMixedShorthandWithVowelSegmentProducesVariants() {
        val v = PinyinCorrection.variants("s'j'a'k'n'z")
        assertTrue(v.isNotEmpty())
        assertTrue(v.all { CandidateRanker.segmentCount(it) > 0 })
        assertEquals(v.toSet().size, v.size)
        assertTrue(v.size <= PinyinCorrection.MAX_VARIANTS)
    }
}
