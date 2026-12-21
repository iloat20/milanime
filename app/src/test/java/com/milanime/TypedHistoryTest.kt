package com.milanime

import org.junit.Assert.assertArrayEquals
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

    @Test fun promoteMoveExistingToFrontWithoutMap() {
        val p = TypedHistory.promote("拟好", listOf("你好", "拟好", "你好像"), null)!!
        assertEquals(listOf("拟好", "你好", "你好像"), p.words)
        assertArrayEquals(intArrayOf(1, 0, 2), p.map)
        assertNull(p.localWords)
    }

    @Test fun promoteMoveExistingToFrontWithEngineMap() {
        val p = TypedHistory.promote("乙", listOf("甲", "乙", "丙"), intArrayOf(5, 2, 9))!!
        assertEquals(listOf("乙", "甲", "丙"), p.words)
        assertArrayEquals(intArrayOf(2, 5, 9), p.map)
        assertNull(p.localWords)
    }

    @Test fun promoteMissingInsertsSyntheticFirst() {
        val p = TypedHistory.promote("上过的词", listOf("甲", "乙"), intArrayOf(3, 7))!!
        assertEquals(listOf("上过的词", "甲", "乙"), p.words)
        assertArrayEquals(intArrayOf(-1, 3, 7), p.map)
        val local = p.localWords!!
        assertEquals("上过的词", local[0])
        assertNull(local[1])
        assertNull(local[2])
    }

    @Test fun promoteAlreadyFirstOrEmptyIsNoop() {
        assertNull(TypedHistory.promote("你好", listOf("你好", "拟好"), null))
        assertNull(TypedHistory.promote("", listOf("你好"), null))
        assertNull(TypedHistory.promote("你好", emptyList(), null))
    }

    @Test fun rememberEncodeDecodeRestartAndPromoteCustomWordToFront() {
        // 模拟：输入自定义拼音串并上屏非词库词 → 清空输入框/进程重启后从存储恢复 → 再打同拼音置顶
        val table = LinkedHashMap<String, String>()
        assertTrue(TypedHistory.rememberIn(table, "che'shi'ming", "车世铭"))
        val encoded = TypedHistory.encode(table)
        val reloaded = TypedHistory.decode(encoded)
        val hit = TypedHistory.lookupIn(reloaded, "Che'Shi'Ming")
        assertEquals("车世铭", hit)
        val p = TypedHistory.promote(hit!!, listOf("测试", "车市", "车"), null)!!
        assertEquals("车世铭", p.words.first())
        assertEquals("车世铭", p.localWords!!.first())
        assertEquals(4, p.words.size)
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

    @Test fun promoteRememberedFirstAfterEnglishTop() {
        // 先注入英文自动置顶再提升已上屏记忆，记忆词必须仍排第一
        val afterEnglish = listOf("IPO", "一坡", "水平")
        val promoted = TypedHistory.promote("一坡测", afterEnglish, null)!!
        assertEquals("一坡测", promoted.words.first())
        assertEquals(listOf("一坡测", "IPO", "一坡", "水平"), promoted.words)
    }

    @Test fun rememberedCompletionDoesNotOverridePrimaryCandidates() {
        // ni'h：曾选过的补全长词「你还可以」不得压住主层简拼候选「你好/你会/你还/你和」
        val words = listOf("你好", "你会", "你还", "你和", "你还可以")
        val sources = intArrayOf(
            CandidateSources.JIANPIN, CandidateSources.JIANPIN, CandidateSources.JIANPIN,
            CandidateSources.JIANPIN, CandidateSources.COMPLETION
        )
        assertNull(
            "补全来源的已上屏词不应越过主层候选置顶",
            TypedHistory.promote("你还可以", words, null, sources)
        )
        // 用户主动选中的主层词（如 你和）仍可置顶
        val promoted = TypedHistory.promote("你和", words, null, sources)!!
        assertEquals("你和", promoted.words.first())
        // 列表里只有补全候选时，记忆补全词仍可正常置顶
        val completionOnly = listOf("你还可以吧", "你还可以呀")
        val onlySources = intArrayOf(CandidateSources.COMPLETION, CandidateSources.COMPLETION)
        assertEquals(
            "你还可以呀",
            TypedHistory.promote("你还可以呀", completionOnly, null, onlySources)!!.words.first()
        )
    }
}