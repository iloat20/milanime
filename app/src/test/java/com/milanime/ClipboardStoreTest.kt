package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ClipboardStore 纯 JVM 逻辑测试：去重置顶 / 固定区块排序 / 截断策略 /
 * togglePin / removeAt / clear / JSON 往返与旧格式兼容 / 空与边界。
 * 不依赖 Android 框架（org.json 也不参与），可在 JVM 单测环境直接运行。
 */
class ClipboardStoreTest {

    private val t0 = 1_700_000_000_000L

    // ------------------------------------------------------------------
    // 1. add：去重移动置顶、保留 pinned、更新时间
    // ------------------------------------------------------------------

    @Test fun addNewItemGoesToFront() {
        val items = mutableListOf(
            ClipEntry("a", t0 + 2_000),
            ClipEntry("b", t0 + 1_000),
        )
        assertTrue(ClipboardStore.add(items, "c", t0 + 3_000))
        assertEquals(listOf("c", "a", "b"), items.map { it.text })
    }

    @Test fun addExistingMovesToFrontAndUpdatesTime() {
        val items = mutableListOf(
            ClipEntry("a", t0 + 2_000),
            ClipEntry("b", t0 + 1_000),
            ClipEntry("c", t0 + 0),
        )
        assertTrue(ClipboardStore.add(items, "b", t0 + 9_000))
        assertEquals(listOf("b", "a", "c"), items.map { it.text })
        assertEquals(t0 + 9_000, items[0].timeMs)
    }

    @Test fun addExistingKeepsPinnedFlag() {
        val items = mutableListOf(
            ClipEntry("a", t0 + 2_000, pinned = true),
            ClipEntry("b", t0 + 1_000),
        )
        // 固定项重复出现：时间更新，固定标记保留
        assertTrue(ClipboardStore.add(items, "a", t0 + 9_000))
        assertTrue(items[0].pinned)
        assertEquals(t0 + 9_000, items[0].timeMs)

        val unpinned = mutableListOf(
            ClipEntry("x", t0 + 2_000),
            ClipEntry("y", t0 + 1_000),
        )
        assertTrue(ClipboardStore.add(unpinned, "x", t0 + 9_000))
        assertFalse(unpinned[0].pinned)
    }

    @Test fun addTrimmedEmptyReturnsFalse() {
        val items = mutableListOf(ClipEntry("a", t0))
        assertFalse(ClipboardStore.add(items, "   ", t0 + 1_000))
        assertFalse(ClipboardStore.add(items, "\n\t", t0 + 1_000))
        assertEquals(1, items.size)
    }

    @Test fun addFirstDuplicateWithSameTimeReturnsFalse() {
        val items = mutableListOf(ClipEntry("a", t0))
        // 已是首条且内容、时间都相同：不写盘、不重排
        assertFalse(ClipboardStore.add(items, "a", t0))
        assertEquals(1, items.size)
    }

    @Test fun addFirstDuplicateWithNewTimeUpdatesTime() {
        val items = mutableListOf(ClipEntry("a", t0))
        assertTrue(ClipboardStore.add(items, "a", t0 + 5_000))
        assertEquals(t0 + 5_000, items[0].timeMs)
    }

    // ------------------------------------------------------------------
    // 2. pinned 区块永远在前，各自按时间倒序
    // ------------------------------------------------------------------

    @Test fun pinnedBlockStaysFrontAndSortedByTimeDesc() {
        val items = mutableListOf(
            ClipEntry("oldPin", t0 + 1_000, pinned = true),
            ClipEntry("newPin", t0 + 5_000, pinned = true),
            ClipEntry("newest", t0 + 9_000),
            ClipEntry("older", t0 + 2_000),
        )
        ClipboardStore.normalize(items)
        assertEquals(listOf("newPin", "oldPin", "newest", "older"), items.map { it.text })
        assertTrue(items[0].pinned)
        assertTrue(items[1].pinned)
        assertFalse(items[2].pinned)
    }

    @Test fun normalizeIsStableWithinSameTime() {
        val a = ClipEntry("a", t0)
        val b = ClipEntry("b", t0)
        val items = mutableListOf(b, a)
        ClipboardStore.normalize(items)
        assertEquals(listOf("b", "a"), items.map { it.text })
    }

    // ------------------------------------------------------------------
    // 3. MAX_ITEMS 截断：优先丢未固定最旧
    // ------------------------------------------------------------------

    @Test fun truncateDropsOldestUnpinnedFirst() {
        val items = mutableListOf<ClipEntry>()
        // MAX_ITEMS + 2 条：前 2 条固定，其余未固定
        items.add(ClipEntry("pin1", t0 + 100, pinned = true))
        items.add(ClipEntry("pin2", t0 + 90, pinned = true))
        for (i in 0 until ClipboardStore.MAX_ITEMS) {
            items.add(ClipEntry("u$i", t0 + i.toLong()))
        }
        ClipboardStore.normalize(items)
        ClipboardStore.truncate(items)

        assertEquals(ClipboardStore.MAX_ITEMS, items.size)
        // 固定两条全部保留；未固定只留时间最新的 MAX_ITEMS-2 条，最旧的 u0 / u1 被丢
        assertTrue(items.any { it.text == "pin1" })
        assertTrue(items.any { it.text == "pin2" })
        assertFalse(items.any { it.text == "u0" })
        assertFalse(items.any { it.text == "u1" })
        assertTrue(items.any { it.text == "u${ClipboardStore.MAX_ITEMS - 1}" })
    }

    @Test fun truncateKeepsAllPinnedWhenOverflowing() {
        val items = mutableListOf<ClipEntry>()
        repeat(ClipboardStore.MAX_ITEMS + 5) { i ->
            items.add(ClipEntry("p$i", t0 + i.toLong(), pinned = true))
        }
        ClipboardStore.truncate(items)
        // 全部固定时退而删末尾最旧的固定项
        assertEquals(ClipboardStore.MAX_ITEMS, items.size)
    }

    @Test fun addRespectsMaxItems() {
        val items = mutableListOf<ClipEntry>()
        repeat(ClipboardStore.MAX_ITEMS) { i ->
            ClipboardStore.add(items, "item$i", t0 + i.toLong())
        }
        ClipboardStore.add(items, "overflow", t0 + 9_999)
        assertEquals(ClipboardStore.MAX_ITEMS, items.size)
        assertEquals("overflow", items[0].text)
    }

    // ------------------------------------------------------------------
    // 4. togglePin 翻转与重排
    // ------------------------------------------------------------------

    @Test fun togglePinFlipsAndReorders() {
        val items = mutableListOf(
            ClipEntry("a", t0 + 3_000),
            ClipEntry("b", t0 + 2_000, pinned = true),
            ClipEntry("c", t0 + 1_000),
        )
        assertTrue(ClipboardStore.togglePin(items, 0))
        assertTrue(items.first { it.text == "a" }.pinned)
        // a 固定后进入固定区块
        assertEquals("a", items[0].text)
        assertTrue(items[0].pinned)

        assertTrue(ClipboardStore.togglePin(items, 1))
        assertFalse(items.first { it.text == "b" }.pinned)
    }

    @Test fun togglePinOutOfBoundsReturnsFalse() {
        val items = mutableListOf(ClipEntry("a", t0))
        assertFalse(ClipboardStore.togglePin(items, -1))
        assertFalse(ClipboardStore.togglePin(items, 5))
    }

    // ------------------------------------------------------------------
    // 5. removeAt / clear
    // ------------------------------------------------------------------

    @Test fun removeAtRemovesEntry() {
        val items = mutableListOf(
            ClipEntry("a", t0 + 2_000),
            ClipEntry("b", t0 + 1_000),
            ClipEntry("c", t0),
        )
        assertTrue(ClipboardStore.removeAt(items, 1))
        assertEquals(listOf("a", "c"), items.map { it.text })
        assertFalse(ClipboardStore.removeAt(items, 9))
    }

    @Test fun clearEmptiesList() {
        val items = mutableListOf(ClipEntry("a", t0), ClipEntry("b", t0))
        assertTrue(ClipboardStore.clear(items))
        assertTrue(items.isEmpty())
        assertFalse(ClipboardStore.clear(items))
    }

    // ------------------------------------------------------------------
    // 6. encode / decode 往返 + 旧格式字符串数组兼容
    // ------------------------------------------------------------------

    @Test fun encodeDecodeRoundTrip() {
        val items = mutableListOf(
            ClipEntry("你好，世界", t0 + 1, pinned = true),
            ClipEntry("含\"引号\"和\\反斜杠", t0 + 2),
            ClipEntry("换行\n制表\t符", t0 + 3, pinned = false),
        )
        val encoded = ClipboardStore.encode(items)
        val decoded = ClipboardStore.decode(encoded)
        assertEquals(items, decoded)
    }

    @Test fun decodeLegacyStringArray() {
        // 旧版持久化格式：JSON 字符串数组
        val legacy = """["第一条", "第二条", "带\"转义\""]"""
        val decoded = ClipboardStore.decode(legacy)
        assertEquals(3, decoded.size)
        assertEquals("第一条", decoded[0].text)
        assertEquals(0L, decoded[0].timeMs)
        assertFalse(decoded[0].pinned)
        assertEquals("第二条", decoded[1].text)
        assertEquals("带\"转义\"", decoded[2].text)
    }

    @Test fun decodeNullOrBlankOrBrokenReturnsEmpty() {
        assertTrue(ClipboardStore.decode(null).isEmpty())
        assertTrue(ClipboardStore.decode("").isEmpty())
        assertTrue(ClipboardStore.decode("   ").isEmpty())
        assertTrue(ClipboardStore.decode("not json {{{").isEmpty())
        assertTrue(ClipboardStore.decode("[123, true]").isEmpty())
    }

    // ------------------------------------------------------------------
    // 7. 空 / 超长 / 边界
    // ------------------------------------------------------------------

    @Test fun addToEmptyList() {
        val items = mutableListOf<ClipEntry>()
        assertTrue(ClipboardStore.add(items, "  独立内容  ", t0))
        assertEquals(1, items.size)
        assertEquals("独立内容", items[0].text)
        assertFalse(items[0].pinned)
    }

    @Test fun longTextPreservedInStore() {
        val long = "字".repeat(500)
        val items = mutableListOf(ClipEntry(long, t0))
        val encoded = ClipboardStore.encode(items)
        val decoded = ClipboardStore.decode(encoded)
        assertEquals(long, decoded[0].text)
    }

    @Test fun roundTripEmptyList() {
        val encoded = ClipboardStore.encode(emptyList())
        assertEquals("[]", encoded)
        assertTrue(ClipboardStore.decode(encoded).isEmpty())
    }
}
