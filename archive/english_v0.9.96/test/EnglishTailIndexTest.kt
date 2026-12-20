package com.milaniem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.system.measureNanoTime

/**
 * v0.9.96：英文全量 73k 长尾词的 mmap 紧凑索引：
 * - 离线生成、运行时只映射不加载堆；
 * - 补齐 Top12k 外的 android/docker/iphone/chatgpt/codex/github/kubernetes；
 * - 排序以 Top12k 高频 + 纠错为先，长尾仅后备，不破坏 teh→the 与固定评测/留出。
 */
class EnglishTailIndexTest {
    private fun assetFile(): File =
        listOf(File("src/main/assets/dict/msime-english-tail.bin"), File("../app/src/main/assets/dict/msime-english-tail.bin"))
            .first { it.isFile }

    private fun top12k(): List<EnglishSession.Entry> =
        File("../eval/en_lexicon.tsv").readLines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }.mapNotNull { line ->
                val p = line.split('\t'); if (p.size < 2) null else EnglishSession.Entry(p[0], p[1].toLongOrNull() ?: 1L)
            }

    @Test fun compactIndexMapsWholeFileAndFindsLongTailWordsWithoutHeapList() {
        val f = assetFile()
        val index = EnglishTailIndex.open(f)!!
        assertTrue("应包含全量 73k 长尾词，实际 ${index.entryCount}", index.entryCount > 70_000)
        assertEquals("映射字节数 = 文件大小", f.length(), index.mappedBytes)
        assertTrue("紧凑索引应 < 1.2MB，实际 ${f.length()}", f.length() < 1_200_000)
        val hits = mapOf(
            "android" to "android", "andro" to "android", "docker" to "docker", "iphone" to "iphone",
            "chatgpt" to "chatgpt", "codex" to "codex", "github" to "github", "kube" to "kubernetes",
        )
        for ((q, w) in hits) {
            val m = index.prefixMatches(q, 8)
            assertTrue("长尾索引 $q 应命中 $w，实际=$m", m.any { it.word == w })
        }
        assertTrue("github 零权重词仍应命中", index.prefixMatches("github", 4).first { it.word == "github" }.weight == 0L)
        // 权重排序：dock 前缀里 docker(102615) 高于低权重长尾词
        val dock = index.prefixMatches("dock", 8)
        for (i in 1 until dock.size) assertTrue("权重应降序", dock[i - 1].weight >= dock[i].weight)
        // 非法输入/长度不足不扫描
        assertTrue(index.prefixMatches("an").isEmpty())
        assertTrue(index.prefixMatches("12a").isEmpty())
        assertTrue(index.prefixMatches("AND").isEmpty())
        // 源约束：只 mmap 绝对读取，不整表读入 Kotlin 堆
        val src = listOf(File("src/main/java/com/milaniem/EnglishTailIndex.kt"), File("app/src/main/java/com/milaniem/EnglishTailIndex.kt"))
            .first { it.isFile }.readText()
        assertTrue(src.contains("FileChannel.MapMode.READ_ONLY"))
        assertTrue(!src.contains("readBytes(") && !src.contains("readText("))
    }

    @Test fun sessionAppendsTailFallbackAfterHighFrequencyAndPreservesCorrections() {
        val entries = top12k()
        val tail = EnglishTailIndex.open(assetFile())!!
        val base = EnglishSession(entries)
        val s = EnglishSession(entries, tail = tail)

        // 长尾词补齐：高频/纠错候选优先，长尾词作为后备出现在候选内（不要求压过高频纠错）
        for (w in listOf("android", "iphone", "chatgpt", "codex", "github", "kubernetes", "docker")) {
            val got = s.candidates(w)
            assertTrue("完整词 $w 应作为后备候选出现: $got", got.contains(w))
        }
        assertTrue("部分前缀 andro 应包含 android: ${s.candidates("andro")}", s.candidates("andro").contains("android"))

        // 高频 Top12k 在前，长尾作为后备，不得压过高频词
        val dock = s.candidates("dock", max = 20)
        assertTrue("dock 应保留高频 dock 首位: $dock", dock.first() == "dock")
        assertTrue("docker 应作为后备出现: $dock", dock.contains("docker"))
        assertTrue(dock.indexOf("dock") < dock.indexOf("docker"))
        val code = s.candidates("code", max = 20)
        assertTrue("codex 应作为后备出现: $code", code.contains("codex"))
        assertTrue("code/codes 必须排在 codex 前: $code", code.indexOf("code") < code.indexOf("codex"))
        assertTrue(code.indexOf("codes") < code.indexOf("codex"))

        // 纠错/正常/保护输入与不挂载长尾时完全一致（Top1 不因后备候选改变）
        for (q in listOf("teh", "recieve", "wich", "seperate", "the", "hello", "world", "goo", "comp", "hel", "pro")) {
            assertEquals("$q Top1 不应被长尾索引改变", base.candidates(q).first(), s.candidates(q).first())
            val baseOrder = base.candidates(q)
            val withTail = s.candidates(q)
            // 长尾仅占尾部后备位（最多 2 个）；Top12k 候选的相对顺序保持不变
            val kept = withTail.filter { it in baseOrder }
            assertEquals("$q 保留 Top12k 候选相对顺序", baseOrder.take(kept.size), kept)
            assertTrue("$q 不应丢弃超过 3 个高频候选: base=$baseOrder tail=$withTail", baseOrder.size - kept.size <= 3)
        }
        assertEquals("the", s.candidates("teh").first())
        assertEquals("receive", s.candidates("recieve").first())
        for (q in listOf("user@example.com", "https://a.com", "abc123", "user_name", "a.b")) {
            assertTrue("保护 token $q 必须无候选", s.candidates(q).isEmpty())
        }
        // 无 Top12k 时也可单独依靠长尾工作
        val tailOnly = EnglishSession(emptyList(), tail = tail)
        assertEquals("android", tailOnly.candidates("android").first())
    }

    @Test fun tailLookupLatencyAndMemoryReport() {
        val f = assetFile()
        val entries = top12k()
        val tail = EnglishTailIndex.open(f)!!
        val s = EnglishSession(entries, tail = tail)
        val queries = listOf("android", "andro", "docker", "dock", "iphone", "chatg", "codex", "github", "kube", "teh", "wich", "pro")
        repeat(50) { for (q in queries) s.candidates(q) }
        val lat = ArrayList<Double>()
        for (q in queries) {
            val session = EnglishSession(entries, tail = tail)
            repeat(30) {
                val ns = measureNanoTime { session.candidates(q) }
                lat.add(ns / 1000.0)
            }
        }
        lat.sort()
        fun pct(p: Double) = lat[((lat.size - 1) * p).toInt().coerceIn(0, lat.lastIndex)]
        val fresh = EnglishSession(entries, tail = tail)
        val single = HashMap<String, Double>()
        for (q in listOf("android", "andro", "dock", "code", "github", "kube", "teh", "pro")) {
            val ns = measureNanoTime { fresh.candidates(q) }
            single[q] = ns / 1000.0
        }
        val rt = Runtime.getRuntime()
        System.gc(); Thread.sleep(30)
        val before = rt.totalMemory() - rt.freeMemory()
        val idx2 = EnglishTailIndex.open(f)!!
        val after = rt.totalMemory() - rt.freeMemory()
        val heapDelta = after - before
        assertTrue("映射索引不应把 73k 词加载进堆（堆增量应远小于 4MB，实际 $heapDelta）", heapDelta < 4L * 1024 * 1024)
        assertTrue("索引仅映射文件: ${idx2.mappedBytes}", idx2.mappedBytes == f.length())
        val sb = StringBuilder()
        sb.appendLine("# v0.9.96 英文长尾 mmap 索引评估（开发机 JVM，非真机）")
        sb.appendLine("file_bytes=${f.length()} mapped_bytes=${tail.mappedBytes} entries=${tail.entryCount} heap_delta_bytes=$heapDelta")
        sb.appendLine("latency_us/case(含新会话+缓存): p50=${String.format(java.util.Locale.ROOT, "%.1f", pct(0.5))} p95=${String.format(java.util.Locale.ROOT, "%.1f", pct(0.95))} p99=${String.format(java.util.Locale.ROOT, "%.1f", pct(0.99))} max=${String.format(java.util.Locale.ROOT, "%.1f", lat.last())}")
        sb.appendLine("single_us/query: " + single.entries.joinToString(" ") { "${it.key}=${String.format(java.util.Locale.ROOT, "%.1f", it.value)}" })
        File("../eval/eval_report_en_tail.txt").writeText(sb.toString())
        // 纯长尾索引查询延迟（不含词表前缀/纠错扫描，反映 mmap + 桶扫描本身）
        val pure = ArrayList<Double>()
        for (q in listOf("android", "andro", "docker", "dock", "iphone", "chatgpt", "github", "kube", "code")) {
            repeat(50) { tail.prefixMatches(q, 4) }
            repeat(100) { val ns = measureNanoTime { tail.prefixMatches(q, 4) }; pure.add(ns / 1000.0) }
            repeat(100) { val ns = measureNanoTime { tail.prefixMatches(q, 4) }; pure.add(ns / 1000.0) }
        }
        pure.sort()
        fun purePct(p: Double) = pure[((pure.size - 1) * p).toInt().coerceIn(0, pure.lastIndex)]
        sb.appendLine("pure_tail_index_us: p50=${String.format(java.util.Locale.ROOT, "%.1f", purePct(0.5))} p95=${String.format(java.util.Locale.ROOT, "%.1f", purePct(0.95))} max=${String.format(java.util.Locale.ROOT, "%.1f", pure.last())}")
        File("../eval/eval_report_en_tail.txt").writeText(sb.toString())
        assertTrue("长尾 mmap 索引逐键 p95 应 < 5ms（JVM 开发机；真机待测）: ${pct(0.95)}us", pct(0.95) < 5000.0)
        assertTrue("纯索引查询 p95 应 < 200us: ${purePct(0.95)}us", purePct(0.95) < 200.0)
    }
}
