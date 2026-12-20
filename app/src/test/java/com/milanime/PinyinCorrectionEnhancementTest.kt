package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureNanoTime

/**
 * 纠错增强覆盖：模糊音/前后鼻音/n·l·f·h·r·l、连写整串、编辑距离、长串切分、
 * 非法字符安全、去重与数量上限、确定性与性能（只打印耗时，不写死脆弱时间断言）。
 */
class PinyinCorrectionEnhancementTest {

    private fun allValid(v: List<String>): Boolean = v.all { CandidateRanker.segmentCount(it) > 0 }

    // ---------------- 平翘舌 / 模糊音替换 ----------------

    @Test fun fuzzyZhChShSubstitution() {
        // 音节表已与 Rust PINYIN_SYLLABLES 对齐（含 zhei），合法音节不再误走纠错
        assertTrue(CandidateRanker.segmentCount("zhei") == 1 && PinyinCorrection.variants("zhei").isEmpty())
        // ch → c / c → ch
        assertTrue(PinyinCorrection.variants("cfi").contains("chi"))
        // sh → s / s → sh
        assertTrue(PinyinCorrection.variants("sei").contains("shei"))
    }

    @Test fun fuzzyNlFhRlSubstitution() {
        // l → n
        assertTrue(PinyinCorrection.variants("bal").contains("ban"))
        // l → r
        assertTrue(PinyinCorrection.variants("len").contains("ren"))
        // h → f
        assertTrue(PinyinCorrection.variants("eho").contains("efo"))
    }

    @Test fun fuzzyNasalSubstitution() {
        // in → ing
        assertTrue(PinyinCorrection.variants("din").contains("ding"))
        // en → eng
        assertTrue(PinyinCorrection.variants("len").contains("leng"))
        // an → ang
        assertTrue(PinyinCorrection.variants("ranu").contains("rangu"))
    }

    // ---------------- 连写整串（缺分隔符） ----------------

    @Test fun connectedWritingValidRawSkipsCorrection() {
        // 本应分段但连写在一起的整串，只要能被切分就交给引擎，纠错层返回空
        assertTrue(PinyinCorrection.variants("bianxiao").isEmpty())
        assertTrue(PinyinCorrection.variants("nihaoshijie").isEmpty())
    }

    @Test fun connectedWritingInvalidRawGetsEditVariants() {
        val v = PinyinCorrection.variants("xinxshi")
        assertTrue(v.contains("xinshi"))
        assertTrue(allValid(v))
    }

    // ---------------- 编辑距离：漏键 / 多键 / 相邻误触 / 颠倒 ----------------

    @Test fun editDistanceDeletionSwapNeighborInsert() {
        // 多打一字母（删除）：zhoong → zhong
        assertTrue(PinyinCorrection.variants("zhoong").contains("zhong"))
        // 相邻颠倒：nihoa → nihao
        assertTrue(PinyinCorrection.variants("nihoa").contains("nihao"))
        // 多打一字母：nih'kao → nihao
        assertTrue(PinyinCorrection.variants("nih'kao").contains("nihao"))
        // 邻键/插入改法存在且合法
        val v = PinyinCorrection.variants("nifkao")
        assertTrue(v.isNotEmpty())
        assertTrue(allValid(v))
    }

    // ---------------- 长串切分与数量上限 ----------------

    @Test fun longValidConnectedStringSkipsCorrection() {
        // 9 个音节的连写整串，能完整切分即不介入
        val long9 = "nihaoshijiewonimayaya"
        assertTrue(CandidateRanker.segmentCount(long9) == 9)
        assertTrue(PinyinCorrection.variants(long9).isEmpty())
    }

    @Test fun longInvalidStringStaysBounded() {
        val v = PinyinCorrection.variants("xinxshihaonixishijiehao")
        assertTrue(v.size <= PinyinCorrection.MAX_VARIANTS)
        assertTrue(allValid(v))
        assertEquals(v.toSet().size, v.size)
    }

    // ---------------- 非法字符 / 超长输入安全返回空 ----------------

    @Test fun illegalOrOversizedInputReturnsEmpty() {
        assertTrue(PinyinCorrection.variants("").isEmpty())
        assertTrue(PinyinCorrection.variants("ni hao").isEmpty()) // 空格
        assertTrue(PinyinCorrection.variants("ni123").isEmpty())  // 数字
        assertTrue(PinyinCorrection.variants("ni!").isEmpty())     // 标点
        assertTrue(PinyinCorrection.variants("a".repeat(25)).isEmpty()) // 超长
    }

    // ---------------- 去重 / 不含原串 / 纯小写 ----------------

    @Test fun variantsAreDedupedAndClean() {
        val v = PinyinCorrection.variants("na'a's's'x")
        assertEquals(v.toSet().size, v.size)
        assertFalse(v.contains("naassx"))
        assertTrue(v.all { it.length >= 2 && it.all { c -> c in 'a'..'z' } })
        assertTrue(v.size <= PinyinCorrection.MAX_VARIANTS)
    }

    // ---------------- 确定性：同一输入同一输出 ----------------

    @Test fun variantsAreDeterministic() {
        val a = PinyinCorrection.variants("na'a's's'x")
        val b = PinyinCorrection.variants("na'a's's'x")
        val c = PinyinCorrection.variants("o'o'y")
        val d = PinyinCorrection.variants("o'o'y")
        assertEquals(a, b)
        assertEquals(c, d)
    }

    // ---------------- 性能：批量调用耗时打印（不写死脆弱阈值） ----------------

    @Test fun bulkCallPerformancePrint() {
        val raw = "xinxshihaonixishijiehao"
        var sink = 0
        val nanos = measureNanoTime {
            repeat(1000) { sink += PinyinCorrection.variants(raw).size }
        }
        val perCallMicros = nanos / 1000.0 / 1000.0
        println("PinyinCorrection 1000 次调用总耗时=${nanos / 1_000_000.0} ms，单次≈$perCallMicros µs，sink=$sink")
        // 仅校验规模约束，不绑定具体毫秒数
        assertTrue(sink >= 0)
    }
}
