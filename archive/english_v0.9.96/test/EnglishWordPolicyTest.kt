package com.milaniem

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [EnglishWordPolicy] 纯 JVM 回归：整串常用英文词判定、纯拼音保护、混输不介入、短词不介入，
 * 以及主线程查表性能基准（10 万次 match，平均耗时宽松断言，打印实际数字）。
 */
class EnglishWordPolicyTest {

    @Test fun longEnglishWordsAreExcludedFromPinyinCandidates() {
        // 真机反馈：shipping/teacher/glass/class 这类长英文词不得再注入拼音候选
        for (word in listOf("shipping", "teacher", "glass", "class", "meeting", "hello", "world", "school")) {
            assertNull("长英文词不应进入拼音候选: $word", EnglishWordPolicy.match(word))
            assertFalse(EnglishWordPolicy.isAllowedPinyinEnglishWord(word))
        }
        // 英文模式直输仍能识别这些词（不受拼音候选收紧影响）
        assertEquals("shipping", EnglishWordPolicy.lookupEnglishModeDisplay("shipping"))
        assertEquals("teacher", EnglishWordPolicy.lookupEnglishModeDisplay("teacher"))
        assertEquals("glass", EnglishWordPolicy.lookupEnglishModeDisplay("glass"))
    }

    @Test fun shortHotwordsAndAbbreviationsRemainAvailable() {
        for ((raw, display) in listOf("ipo" to "IPO", "etf" to "ETF", "ai" to "AI", "kxian" to "K线", "gpu" to "GPU")) {
            val m = EnglishWordPolicy.match(raw)
            assertNotNull("短热词应保留: $raw", m)
            assertEquals(display, m!!.word)
            assertEquals(EnglishWordPolicy.Verdict.TOP, m.verdict)
        }
        assertTrue(EnglishWordPolicy.isHotword("ipo"))
        assertTrue(EnglishWordPolicy.isHotword("AI"))
    }

    @Test fun commonEnglishWordThatSegmentsAsPinyinGoesAppendOnly() {
        // you / are / can 既在常用英文词表内，又能切成合法拼音音节；只允许低优先级追加，绝不置顶
        for (word in listOf("you", "are", "can")) {
            val m = EnglishWordPolicy.match(word)
            assertNotNull(m)
            assertEquals(word, m!!.word)
            assertEquals(EnglishWordPolicy.Verdict.APPEND, m.verdict)
        }
    }

    @Test fun purePinyinStringsAreNotIntercepted() {
        for (word in listOf("nihao", "shijian", "zongguo", "diushi", "jin'tian'tian'qi")) {
            assertNull("纯拼音串不应注入英文候选: $word", EnglishWordPolicy.match(word))
        }
    }

    @Test fun mixedInputIsLeftToExistingTailPolicy() {
        assertNull(EnglishWordPolicy.match("wo'yao'meeting"))
        assertNull(EnglishWordPolicy.match("woyaomeeting"))
        assertNull(EnglishWordPolicy.match("wo'yao'wifi"))
    }

    @Test fun shortWordsAreNotInterceptedHere() {
        // 单字母不注入；AI 作为明确短热词保留（见 shortHotwordsAndAbbreviationsRemainAvailable）
        assertNull(EnglishWordPolicy.match("go"))
        assertNotNull(EnglishWordPolicy.match("ai"))
    }

    @Test fun nonLettersAreRejected() {
        assertNull(EnglishWordPolicy.match("teacher1"))
        assertNull(EnglishWordPolicy.match("teacher!"))
        assertNull(EnglishWordPolicy.match("Teacher"))
        assertNull(EnglishWordPolicy.match(""))
    }

    @Test fun displayKeepsDictionaryCase() {
        val m = EnglishWordPolicy.match("dvd")
        if (m != null) assertEquals("DVD", m.word)
    }

    @Test fun matchBenchmark100k() {
        val samples = arrayOf(
            "teacher", "glass", "class", "shipping", "meeting", "hello", "world",
            "nihao", "shijian", "you", "are", "can", "water", "phone", "diushi"
        )
        repeat(5_000) {
            EnglishWordPolicy.match(samples[it % samples.size])
        }
        val rounds = 100_000
        val t0 = System.nanoTime()
        var sink = 0
        for (i in 0 until rounds) {
            val m = EnglishWordPolicy.match(samples[i % samples.size])
            if (m != null) sink += m.word.length
        }
        val totalNs = System.nanoTime() - t0
        val avgUs = totalNs / rounds / 1_000.0
        println("EnglishWordPolicy.match 10 万次平均耗时: %.3f µs/次 (sink=%d)".format(avgUs, sink))
        assertTrue("每键判定应远低于主线程预算: $avgUs µs", avgUs < 5.0)
        assertTrue(sink > 0)
    }

    @Test fun financeAbbreviationsMatchEvenWithEngineSyllableSeparators() {
        // v0.9.86 真机：输入 ip'o 候选中没有 IPO；同批验证 etf→ETF、kxian→K线
        val ipo = EnglishWordPolicy.match("ip'o")
        assertNotNull("ip'o 应命中英文候选 IPO", ipo)
        assertEquals("IPO", ipo!!.word)
        assertEquals(EnglishWordPolicy.Verdict.TOP, ipo.verdict)
        // 不带撇号直接输入 ipo 也必须置顶 IPO
        val ipoPlain = EnglishWordPolicy.match("ipo")
        assertNotNull("ipo 应命中英文候选 IPO", ipoPlain)
        assertEquals("IPO", ipoPlain!!.word)
        assertEquals(EnglishWordPolicy.Verdict.TOP, ipoPlain.verdict)

        val etf = EnglishWordPolicy.match("etf")
        assertNotNull(etf); assertEquals("ETF", etf!!.word); assertEquals(EnglishWordPolicy.Verdict.TOP, etf.verdict)

        val kxian = EnglishWordPolicy.match("kxian")
        assertNotNull(kxian); assertEquals("K线", kxian!!.word); assertEquals(EnglishWordPolicy.Verdict.TOP, kxian.verdict)
        val kxianSep = EnglishWordPolicy.match("k'xian")
        assertNotNull(kxianSep); assertEquals("K线", kxianSep!!.word)

        // 分隔撇号去掉后仍必须是完整英文词，不能把任意拼音串当英文
        assertNull(EnglishWordPolicy.match("ni'hao"))
        assertNull(EnglishWordPolicy.match("wo'yao'meeting"))
        assertNull(EnglishWordPolicy.match("ip'o'l"))
    }
}
