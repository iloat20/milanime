package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P2-3：Kotlin PinyinSegmenter.SYLLABLES 与 Rust PINYIN_SYLLABLES 必须完全一致，防重复漂移。 */
class SyllableTableConsistencyTest {
    private fun kotlinSet(): List<String> {
        val s = File("src/main/java/com/milanime/PinyinSegmenter.kt").readText()
        val m = Regex("private const val SYLLABLES = \"([^\"]+)\"").find(s) ?: error("找不到 Kotlin SYLLABLES")
        return m.groupValues[1].split(' ')
    }
    private fun rustSet(): List<String> {
        val f = File("../rust/src/engine.rs")
        assertTrue("找不到 Rust engine.rs: ${f.absolutePath}", f.isFile)
        val s = f.readText()
        val block = Regex("const PINYIN_SYLLABLES: &\\[&str\\] = &\\[(.*?)\\];", RegexOption.DOT_MATCHES_ALL)
            .find(s)?.groupValues?.get(1) ?: error("找不到 Rust PINYIN_SYLLABLES")
        return Regex("\"([a-z]+)\"").findAll(block).map { it.groupValues[1] }.toList()
    }

    @Test fun kotlinAndRustSyllableTablesMatchExactly() {
        val k = kotlinSet()
        val r = rustSet()
        assertEquals("Kotlin 音节数应唯一", k.size, k.toSet().size)
        assertEquals("Rust 音节数应唯一", r.size, r.toSet().size)
        assertEquals("Kotlin 音节表应有序", k.sorted(), k)
        assertEquals("Rust 音节表应有序（binary_search 前提）", r.sorted(), r)
        val onlyK = k.toSet() - r.toSet()
        val onlyR = r.toSet() - k.toSet()
        assertTrue("仅 Kotlin 有: $onlyK；仅 Rust 有: $onlyR", onlyK.isEmpty() && onlyR.isEmpty())
        assertEquals(k, r)
        // 对齐后共同覆盖双方原有稀有音节
        for (syl in listOf("zhei", "eng", "nou", "nun", "biang", "cei", "kei", "tei", "zhang", "shuang", "lv", "nve")) {
            assertTrue("缺少 $syl", syl in k)
            assertEquals("PinyinSegmenter 应能切分 $syl", 1, PinyinSegmenter.segmentCount(syl))
        }
        assertTrue("Rust binary_search 验证 zhang", r.binarySearch("zhang") >= 0)
        assertTrue("Rust binary_search 验证 shuang", r.binarySearch("shuang") >= 0)
    }
}
