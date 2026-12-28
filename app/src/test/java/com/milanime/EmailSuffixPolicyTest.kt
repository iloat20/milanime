package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmailSuffixPolicyTest {
    @Test fun atAfterLocalPartOffersAllSuffixes() {
        val m = EmailSuffixPolicy.match("abc@")
        assertNotNull(m)
        assertEquals("", m!!.typedDomain)
        assertEquals(EmailSuffixPolicy.SUFFIXES, m.suffixes)
        assertEquals("@qq.com", m.suffixes.first())
    }

    @Test fun typedDomainPrefixFiltersCaseInsensitively() {
        val m = EmailSuffixPolicy.match("abc@1")
        assertNotNull(m)
        assertEquals("1", m!!.typedDomain)
        assertTrue(m.suffixes.contains("@163.com"))
        assertTrue(m.suffixes.contains("@126.com"))
        assertTrue(m.suffixes.contains("@139.com"))
        assertTrue(m.suffixes.contains("@189.cn"))
        assertTrue(m.suffixes.none { it == "@qq.com" })

        val upper = EmailSuffixPolicy.match("abc@QQ")
        assertEquals(listOf("@qq.com"), upper!!.suffixes)
    }

    @Test fun completeSuffixStopsOffering() {
        assertNull(EmailSuffixPolicy.match("abc@qq.com"))
        assertNull(EmailSuffixPolicy.match("abc@QQ.COM"))
    }

    @Test fun nonEmailContextsDoNotTrigger() {
        assertNull(EmailSuffixPolicy.match(null))
        assertNull(EmailSuffixPolicy.match(""))
        assertNull(EmailSuffixPolicy.match("@"))
        assertNull(EmailSuffixPolicy.match("abc@＠"))
        assertNull(EmailSuffixPolicy.match("abc＠"))
        assertNull(EmailSuffixPolicy.match("@qq"))
        assertNull(EmailSuffixPolicy.match("中文@qq"))
        assertNull(EmailSuffixPolicy.match("abc@zzz"))
    }

    @Test fun replacementDeletesTypedDomainAndInsertsSuffixWithoutAt() {
        val m = EmailSuffixPolicy.match("abc@1")
        assertEquals(EmailSuffixPolicy.Replacement(1, "163.com"), EmailSuffixPolicy.replacement(m, "@163.com"))
        assertEquals(EmailSuffixPolicy.Replacement(0, "qq.com"), EmailSuffixPolicy.replacement(EmailSuffixPolicy.match("abc@"), "@qq.com"))
        assertNull(EmailSuffixPolicy.replacement(m, "@qq.com"))
        assertNull(EmailSuffixPolicy.replacement(m, null))
    }
}
