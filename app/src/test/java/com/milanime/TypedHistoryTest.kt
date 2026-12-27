package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TypedHistoryTest {
    @Test fun normalizeKeyTrimsAndLowercases() {
        assertEquals("ni'hao", TypedHistory.normalizeKey("  Ni'Hao "))
        assertEquals("xian", TypedHistory.normalizeKey("XIAN"))
        assertEquals("xi'an", TypedHistory.normalizeKey("Xi'An"))
    }

    @Test fun encodeDecodeRestartRestoresEntries() {
        val table = LinkedHashMap<String, String>()
        assertTrue(TypedHistory.rememberIn(table, "che'shi'ming", "车世铭"))
        val reloaded = TypedHistory.decode(TypedHistory.encode(table))
        assertEquals("车世铭", TypedHistory.lookupIn(reloaded, "Che'Shi'Ming"))
    }

    @Test fun rememberKeepsLast300AndBlocksEmpty() {
        val table = LinkedHashMap<String, String>()
        for (i in 0 until 305) assertTrue(TypedHistory.rememberIn(table, "k$i", "词$i"))
        assertEquals(TypedHistory.MAX_ENTRIES, table.size)
        assertNull(TypedHistory.lookupIn(table, "k0"))
        assertEquals("词304", TypedHistory.lookupIn(table, "k304"))
        assertFalse(TypedHistory.rememberIn(table, "  ", "词"))
        assertFalse(TypedHistory.rememberIn(table, "abc", ""))
    }
}
