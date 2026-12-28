package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Test

class PunctuationStylePolicyTest {
    @Test fun defaultKeepsCurlyQuotesAndBaseMapping() {
        assertEquals("“", PunctuationStylePolicy.mapChinese("“", false))
        assertEquals("”", PunctuationStylePolicy.mapChinese("”", false))
        assertEquals("‘", PunctuationStylePolicy.mapChinese("‘", false))
        assertEquals("’", PunctuationStylePolicy.mapChinese("’", false))
        assertEquals("，", PunctuationStylePolicy.mapChinese(",", false))
        assertEquals("？", PunctuationStylePolicy.mapChinese("?", false))
    }

    @Test fun cornerQuotesMapDoubleAndSingle() {
        assertEquals("『", PunctuationStylePolicy.mapChinese("“", true))
        assertEquals("』", PunctuationStylePolicy.mapChinese("”", true))
        assertEquals("「", PunctuationStylePolicy.mapChinese("‘", true))
        assertEquals("」", PunctuationStylePolicy.mapChinese("’", true))
        assertEquals("。", PunctuationStylePolicy.mapChinese(".", true))
        assertEquals("@", PunctuationStylePolicy.mapChinese("@", true))
        // 直角引号可被成对策略自动补全
        assertEquals("」", PairedPunctuationPolicy.closingFor(PunctuationStylePolicy.mapChinese("‘", true)))
        assertEquals("』", PairedPunctuationPolicy.closingFor(PunctuationStylePolicy.mapChinese("“", true)))
    }
}
