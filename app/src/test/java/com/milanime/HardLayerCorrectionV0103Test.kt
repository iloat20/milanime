package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.103：准确纠错硬分层、加权代价表编辑距离与逐类规则掩码回归。 */
class HardLayerCorrectionV0103Test {

    @Test fun sourceEncodingRoundTripsCompletionAndInlineSources() {
        for (s in 0..9) {
            val d = CandidateSources.decode(CandidateSources.encode("候选$s", s))
            assertEquals("候选$s", d.word)
            assertEquals(s, d.source)
        }
        assertEquals(0, CandidateSources.layerOf(CandidateSources.EXACT))
        assertEquals(0, CandidateSources.layerOf(CandidateSources.JIANPIN))
        assertEquals(0, CandidateSources.layerOf(CandidateSources.FUZZY))
        assertEquals(1, CandidateSources.layerOf(CandidateSources.COMPLETION))
        assertEquals(2, CandidateSources.layerOf(CandidateSources.CORRECTION))
        assertEquals(3, CandidateSources.layerOf(CandidateSources.DYNAMIC))
        assertEquals(3, CandidateSources.layerOf(CandidateSources.PREFIX))
        assertTrue(CandidateSources.hasHigherPriorityThanCorrection(intArrayOf(CandidateSources.EXACT)))
        assertTrue(CandidateSources.hasHigherPriorityThanCorrection(intArrayOf(CandidateSources.COMPLETION)))
        assertFalse(CandidateSources.hasHigherPriorityThanCorrection(intArrayOf(CandidateSources.CORRECTION, CandidateSources.DYNAMIC)))
    }

    @Test fun enforceQuotaKeepsFuzzyWithPrimaryThenCompletionThenCorrectionThenAux() {
        val words = listOf("纠错A", "动态A", "模糊A", "补全A", "精确A", "纠错B", "动态B", "模糊B", "精确B", "补全B")
        val src = intArrayOf(
            CandidateSources.CORRECTION, CandidateSources.DYNAMIC, CandidateSources.FUZZY, CandidateSources.COMPLETION,
            CandidateSources.EXACT, CandidateSources.CORRECTION, CandidateSources.DYNAMIC, CandidateSources.FUZZY,
            CandidateSources.EXACT, CandidateSources.COMPLETION
        )
        val map = IntArray(words.size) { words.size - 1 - it }
        val q = CandidateSources.enforceQuota(words, map, null, src)
        assertNotNull(q)
        val out = q!!
        assertEquals(listOf("模糊A", "精确A", "模糊B", "精确B", "补全A", "补全B", "纠错A", "纠错B", "动态A", "动态B"), out.words)
        // map 与来源必须跟随词面，不因分层错位
        for (i in out.words.indices) {
            val old = words.indexOf(out.words[i])
            assertEquals(map[old], out.map!![i])
            assertEquals(src[old], out.sources[i])
        }
        // 桶内相对顺序稳定：原 纠错A 在 纠错B 前，动态A 在 动态B 前
        val corr = out.sources.indices.filter { out.sources[it] == CandidateSources.CORRECTION }.map { out.words[it] }
        assertEquals(listOf("纠错A", "纠错B"), corr)
        val dyn = out.sources.indices.filter { out.sources[it] == CandidateSources.DYNAMIC }.map { out.words[it] }
        assertEquals(listOf("动态A", "动态B"), dyn)
    }

    @Test fun correctionCandidateCannotBePromotedOverExactCandidate() {
        val existing = listOf("中冓", "中够", "中")
        val corr = listOf("中国", "种过")
        // allowPromote=false 时纠错只追加尾部，不得替换或前移
        val blocked = PinyinCorrection.correctionOrder("zhong'gou", corr, existing, allowPromote = false)
        assertTrue(blocked.front.isEmpty())
        assertEquals(listOf("中国", "种过"), blocked.tail)
        val merged = PinyinCorrection.mergeCorrections(blocked, existing, null, null)!!
        assertEquals("中冓", merged.words.first())
        assertEquals(listOf("中冓", "中够", "中", "中国", "种过"), merged.words)
        // 精确候选不足（只有纠错/辅助）时才允许 probe 通过的短纠错补位
        val allowed = PinyinCorrection.correctionOrder("nih'kao", listOf("你好", "你好像"), listOf("您靠"), allowPromote = true)
        assertEquals(listOf("你好", "你好像"), allowed.front)
        // 生产判定：来源里存在精确/补全时不得放行
        val sources = intArrayOf(CandidateSources.COMPLETION, CandidateSources.CORRECTION)
        assertTrue(CandidateSources.hasHigherPriorityThanCorrection(sources))
        val onlyLow = intArrayOf(CandidateSources.CORRECTION, CandidateSources.DYNAMIC)
        assertFalse(CandidateSources.hasHigherPriorityThanCorrection(onlyLow))
        // v0.9.125：只有模糊/补全/前缀存在时允许纠错补位；强精确（精确/简拼）需要换位笔误豁免。
        assertFalse(CandidateSources.hasStrongExactCandidate(intArrayOf(CandidateSources.FUZZY, CandidateSources.PREFIX)))
        assertTrue(CandidateSources.hasStrongExactCandidate(intArrayOf(CandidateSources.EXACT)))
        assertTrue(PinyinCorrection.isRecoverableTransposition("zhong'gou"))
        assertFalse(PinyinCorrection.isRecoverableTransposition("zhong'guo'o"))
        assertTrue(PinyinCorrection.isRecoverableValidTypo("zhong'guo'o"))
    }

    @Test fun weightedEditCostRanksFuzzyLowerThanGenericSubstitutionAndRespectsRuleMasks() {
        val zh = PinyinEditCost.distance("zongguo", "zhongguo")
        val generic = PinyinEditCost.distance("xongguo", "zhongguo")
        assertEquals(0.3f, zh, 0.0001f)
        assertTrue("普通替换/插入应比模糊音昂贵: generic=$generic", generic > 1.0f)
        assertTrue(zh < generic)
        // 前后鼻音模糊代价 0.2，低于 n/l 0.3 与普通替换
        val nasal = PinyinEditCost.distance("jintian", "jintiang")
        assertTrue(nasal <= 0.2f + 0.0001f)
        val nl = PinyinEditCost.distance("n" + "ihao", "lihao")
        assertEquals(0.3f, nl, 0.0001f)
        // 新增 13 组规则：k/g 与 un/ong 均走低代价模糊替换
        assertEquals(0.3f, PinyinEditCost.distance("k" + "ai", "gai"), 0.0001f)
        assertTrue(PinyinEditCost.distance("dun", "dong") <= 0.25f + 0.0001f)
        // 规则逐类开关：删除/换位关闭后同一对串的代价明显升高
        val delOn = PinyinEditCost.distance("nihkao", "nihao", PinyinEditCost.RULE_ALL)
        val delOff = PinyinEditCost.distance("nihkao", "nihao", PinyinEditCost.RULE_ALL xor PinyinEditCost.RULE_DELETION)
        assertEquals(0.6f, delOn, 0.0001f)
        assertTrue(delOff > delOn)
        val swapOn = PinyinEditCost.distance("nihoa", "nihao", PinyinEditCost.RULE_ALL)
        val swapOff = PinyinEditCost.distance("nihoa", "nihao", PinyinEditCost.RULE_ALL xor PinyinEditCost.RULE_TRANSPOSITION)
        assertTrue(swapOn < swapOff)
    }

    @Test fun variantsRuleMaskTurnsOffDeletionAndTranspositionIndependently() {
        // 默认全开：nihkao 可通过删除 k 召回 nihao；nihoa 可通过相邻换位召回 nihao
        assertTrue(PinyinCorrection.variants("nihkao").contains("nihao"))
        assertTrue(PinyinCorrection.variants("nihoa").contains("nihao"))
        // 关闭删除：不再生成 nihao（避免删字类误纠错）
        val noDelete = PinyinCorrection.RULE_ALL xor PinyinCorrection.RULE_DELETION
        assertFalse(PinyinCorrection.variants("nihkao", rules = noDelete).contains("nihao"))
        // 关闭换位：不再生成 nihao（避免相邻颠倒误纠错）
        val noSwap = PinyinCorrection.RULE_ALL xor PinyinCorrection.RULE_TRANSPOSITION
        assertFalse(PinyinCorrection.variants("nihoa", rules = noSwap).contains("nihao"))
        // 规则掩码不同必须命中不同缓存条目，不能复用旧变体
        val all = PinyinCorrection.variants("nihkao")
        val restricted = PinyinCorrection.variants("nihkao", rules = noDelete)
        assertTrue(all !== restricted)
    }

    @Test fun cleanPinyinNeverTriggersCorrectionUnderAnyRuleMask() {
        for (clean in listOf("nihao", "xiexie", "jintiantianqihenhao", "women", "gongyuan", "hll", "w's'y'w", "ha'o")) {
            assertTrue("$clean 不应生成纠错候选", PinyinCorrection.variants(clean).isEmpty())
            assertNull(CandidateSources.enforceQuota(listOf(clean), null, null, intArrayOf(CandidateSources.EXACT)))
        }
    }
}
