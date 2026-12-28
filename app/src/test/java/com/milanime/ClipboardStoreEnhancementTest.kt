package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardStoreEnhancementTest {
    @Test fun rejectsBlankAndOversizeEntries() {
        val items = mutableListOf<ClipEntry>()
        assertFalse(ClipboardStore.add(items, "   \n ", 1L))
        assertFalse(ClipboardStore.add(items, "x".repeat(ClipboardStore.MAX_ITEM_CHARS + 1), 2L))
        assertTrue(ClipboardStore.add(items, "y".repeat(ClipboardStore.MAX_ITEM_CHARS), 3L))
        assertTrue(ClipboardStore.isStorable("x".repeat(ClipboardStore.MAX_ITEM_CHARS)))
        assertFalse(ClipboardStore.isStorable("　"))
    }

    @Test fun utf8LengthCountsMultibyteCodePoints() {
        assertEquals(1, ClipboardStore.utf8Length("a"))
        assertEquals(3, ClipboardStore.utf8Length("中"))
        assertEquals(4, ClipboardStore.utf8Length("\uD83D\uDE00"))
        assertEquals(9, ClipboardStore.utf8Length("a中😀b"))
    }

    @Test fun updateAtKeepsPinAndReordersByTime() {
        val items = mutableListOf(
            ClipEntry("pinned", 300L, pinned = true),
            ClipEntry("b", 200L),
            ClipEntry("a", 100L),
        )
        assertTrue(ClipboardStore.updateAt(items, 2, "  a2  ", 400L))
        assertEquals(listOf("pinned", "a2", "b"), items.map { it.text })
        assertTrue(items.first().pinned)
        assertFalse(ClipboardStore.updateAt(items, 0, "   ", 500L))
        assertFalse(ClipboardStore.updateAt(items, 9, "z", 500L))
    }

    @Test fun filterIsCaseInsensitiveSubstring() {
        val items = listOf(
            ClipEntry("Hello World", 1L),
            ClipEntry("https://example.com/ABC", 2L),
            ClipEntry("中文剪贴板", 3L),
        )
        assertEquals(listOf("Hello World"), ClipboardStore.filter(items, "hello").map { it.text })
        assertEquals(listOf("https://example.com/ABC"), ClipboardStore.filter(items, "abc").map { it.text })
        assertEquals(3, ClipboardStore.filter(items, "  ").size)
    }
}
