package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-2 低风险回归：邻键/换位/漏键纠错召回；正常输入不触发纠错，首选稳定；变体去重有界。 */
class PinyinCorrectionTouchRegressionTest {
    private fun validAll(v: List<String>) = v.all { CandidateRanker.segmentCount(it) > 0 }

    @Test fun neighborKeysAndTranspositionAndMissingKey() {
        // 左/右/上/下邻键误触（s/q/z 与 a 在 QWERTY 8 邻域内）
        for (raw in listOf("nihso", "nihqo", "nihzo")) {
            val v = PinyinCorrection.variants(raw)
            assertTrue("邻键误触 $raw 应召回 nihao，实际=$v", v.contains("nihao"))
            assertTrue(validAll(v))
            assertEquals(v.toSet().size, v.size)
        }
        // 相邻换位 nihoa -> nihao；漏打 nhao -> nihao
        assertTrue(PinyinCorrection.variants("nihoa").contains("nihao"))
        assertTrue(PinyinCorrection.variants("nhao").contains("nihao"))
    }

    @Test fun normalInputNeverCorrectedAndFirstCandidateStable() {
        // 正常全拼/合法连写不触发纠错（不误改正常输入）
        for (ok in listOf("nihao", "ni'hao", "bianxiao", "jintiantianqihenhao")) {
            assertTrue("$ok 不应被纠错层改动", PinyinCorrection.variants(ok).isEmpty())
        }
        // v0.9.95：zhongguo 的末两位换位恰为另一个合法音节串 zhonggou，只生成探针候选交给引擎权重门禁；
        // 正常词频（中国>>中冓）下 probe 不会返回，不会改动首选（见 typo_recovery_regression Rust 测试）
        assertTrue(PinyinCorrection.variants("zhongguo").contains("zhonggou"))
        assertTrue(!PinyinCorrection.isRecoverableValidTypo("nihao"))
        // 正常输入候选排序不被纠错扰动：无邻键偏移时首选仍稳定
        val words = listOf("你好", "尼好", "你")
        val ranked = CandidateRanker.rerank("ni'hao", words, intArrayOf(0, 1, 2), emptyList())
        val out = ranked?.words ?: words
        assertEquals("你好", out.first())
    }

    @Test fun shortInvalidPreeditPromotionPolicyIsBounded() {
        // 短非法错拼（经 probe 确认更优后）可提到首位；正常拼音/简拼/长句/混输不提升
        assertTrue(PinyinCorrection.shouldPromoteShortCorrection("nih'kao"))
        assertTrue(PinyinCorrection.shouldPromoteShortCorrection("nihoa"))
        assertTrue(!PinyinCorrection.shouldPromoteShortCorrection("nihao"))
        assertTrue(!PinyinCorrection.shouldPromoteShortCorrection("ni'hao"))
        assertTrue(!PinyinCorrection.shouldPromoteShortCorrection("w's'y'w"))
        assertTrue(!PinyinCorrection.shouldPromoteShortCorrection("jintiantianqizhenhao"))
        assertTrue(!PinyinCorrection.shouldPromoteShortCorrection("wo'yao'meeting"))
        assertTrue(!PinyinCorrection.shouldPromoteShortCorrection("xie'x'e"))
        assertTrue(!PinyinCorrection.shouldPromoteShortCorrection("wo'yao'ip'o"))
    }

    @Test fun touchOffsetsPreferNeighborAndStayDeduplicated() {
        val raw = "nihao"
        // 人工构造 x 键位偏移：给中间位置传偏到邻键的向量，结果须合法且去重、有界
        val dx = floatArrayOf(Float.NaN, Float.NaN, 0.8f, Float.NaN, Float.NaN)
        val dy = floatArrayOf(Float.NaN, Float.NaN, 0.8f, Float.NaN, Float.NaN)
        val v = PinyinCorrection.variants("nihkao", dx, dy)
        assertTrue(v.size <= PinyinCorrection.MAX_VARIANTS)
        assertEquals(v.toSet().size, v.size)
        assertTrue(validAll(v))
        assertTrue(v.contains("nihao"))
    }

    @Test fun shortCorrectionMergePromotesExistingEngineCandidateWithoutDuplicate() {
        // nihkao：纠错词 你好 已在引擎候选第 12 位，应移动到首位并保留引擎下标，而不是再合成一条或把次优词顶到首位
        val existing = listOf("您靠", "您", "你好", "你好像", "拟好")
        val corr = listOf("你好", "你好像", "你好好", "你好多")
        val order = PinyinCorrection.correctionOrder("nih'kao", corr, existing)
        assertEquals(listOf("你好", "你好像"), order.front)
        assertEquals(listOf("你好好", "你好多"), order.tail)
        val merged = PinyinCorrection.mergeCorrections(order, existing, null, null)!!
        assertEquals(listOf("你好", "你好像", "您靠", "您", "拟好", "你好好", "你好多"), merged.words)
        assertEquals(2, merged.map[0])
        assertEquals(3, merged.map[1])
        assertEquals(0, merged.map[2])
    }

    @Test fun shortCorrectionNeverOverridesPlausibleTopCandidate() {
        // xiexe：引擎首选「谢谢」权重 367k，纠错候选「写的」944k 仅 2.57 倍；不应提升覆盖，产品层保持谢谢首位
        val existing = listOf("谢谢", "写下", "谢谢大家")
        val order = PinyinCorrection.correctionOrder("xie'x'e", listOf("写的", "写得"), existing)
        assertTrue(order.front.isEmpty())
        assertTrue(order.tail.contains("写的"))
        val merged = PinyinCorrection.mergeCorrections(order, existing, null, null)!!
        assertEquals("谢谢", merged.words.first())
        // 非法多段 raw 不做按预编辑分段数的词长治理（避免把谢谢降级到 3 字词之后）
        val ranked = CandidateRanker.rerank("xie'x'e", existing, intArrayOf(0, 1, 2), emptyList())
        assertEquals("谢谢", ranked?.words?.first() ?: existing.first())
    }

    @Test fun recoverableValidTypoVariantsAndPromotionAreBounded() {
        // 末尾重复字母：删掉最后一个重复字母后仍合法 → 生成纠错探针，并允许 probe 确认后置顶
        assertTrue(PinyinCorrection.variants("wan'shang'hao'o").contains("wanshanghao"))
        assertTrue(PinyinCorrection.variants("zhong'guo'o").contains("zhongguo"))
        assertTrue(PinyinCorrection.variants("jin'tian'tian'qi'zhen'hao'o").contains("jintiantianqizhenhao"))
        assertTrue(PinyinCorrection.isRecoverableValidTypo("zhong'guo'o"))
        assertTrue(PinyinCorrection.isRecoverableValidTypo("jin'tian'tian'qi'zhen'hao'o"))
        // 合法音节相邻换位（6 字母及以上）：zhong'gou → zhongguo
        assertTrue(PinyinCorrection.variants("zhong'gou").contains("zhongguo"))
        assertTrue(PinyinCorrection.isRecoverableValidTypo("zhong'gou"))
        // 短词（<6 且非重复尾）与声母简拼不触发
        assertTrue(!PinyinCorrection.isRecoverableValidTypo("ni'hao"))
        assertTrue(!PinyinCorrection.isRecoverableValidTypo("h'l'l"))
        assertTrue(PinyinCorrection.variants("h'l'l").isEmpty())
        // probe 确认的纠错词可提到前 2 位，其余仍按尾部追加、不重复
        val existing = listOf("中冓", "中够", "中", "种")
        val order = PinyinCorrection.correctionOrder("zhong'gou", listOf("中国", "种过"), existing)
        assertEquals(listOf("中国", "种过"), order.front)
        assertTrue(order.tail.isEmpty())
        val longOrder = PinyinCorrection.correctionOrder(
            "jin'tian'tian'qi'zhen'hao'o",
            listOf("今天天气真好", "今天天启真好"),
            listOf("今天天气真好哦", "今天天启真好哦", "今天天气真好"),
        )
        assertEquals(listOf("今天天气真好", "今天天启真好"), longOrder.front)
        // hll 简拼末尾重复声母不能当多打字母笔误：2 字词「后来」不得顶掉「回来了」
        val hllWords = listOf("回来了", "换来了", "忽略了", "后来")
        val hllRanked = CandidateRanker.rerank("h'l'l", hllWords, intArrayOf(0, 1, 2, 3), emptyList())
        assertEquals("回来了", hllRanked?.words?.first() ?: hllWords.first())
    }
}
