package com.milaniem

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/** 英文前缀留出验证：读取 eval/en_prefix_holdout.tsv，验证高频补全/低频精确词排序不靠 en_eval 过拟合。 */
class EnglishHoldoutEvalTest {
    @Test fun prefixHoldoutTop1() {
        val lex = File("../eval/en_lexicon.tsv")
        val hold = File("../eval/en_prefix_holdout.tsv")
        assertTrue(lex.isFile && hold.isFile)
        val entries = lex.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.mapNotNull { line ->
            val p = line.split('\t'); if (p.size < 2) null else EnglishSession.Entry(p[0], p[1].toLongOrNull() ?: 1L)
        }
        val tailFile = listOf(File("src/main/assets/dict/msime-english-tail.bin"), File("../app/src/main/assets/dict/msime-english-tail.bin")).first { it.isFile }
        val s = EnglishSession(entries, tail = EnglishTailIndex.open(tailFile))
        val sb = StringBuilder()
        sb.appendLine("# 英文前缀留出验证（en_prefix_holdout.tsv，12 例，非 en_eval 训练集）")
        sb.appendLine("prefix\texpected\ttop1\tok")
        var hit = 0
        var total = 0
        for (raw in hold.readLines()) {
            val line = raw.trim(); if (line.isEmpty() || line.startsWith("#")) continue
            val c = line.split('\t'); if (c.size < 2) continue
            val got = s.candidates(c[0]).firstOrNull().orEmpty()
            val ok = got in c[1].split('|')
            total++; if (ok) hit++
            sb.appendLine("${c[0]}\t${c[1]}\t$got\t${if (ok) "OK" else "MISS"}")
        }
        val line = String.format(Locale.ROOT, "OVERALL top1=%d/%d (%.1f%%)", hit, total, if (total == 0) 0.0 else 100.0 * hit / total)
        sb.appendLine(line)
        File("../eval/eval_report_en_holdout.txt").writeText(sb.toString())
        println(sb.toString())
        assertTrue("留出前缀 Top1 应 >= 75%: $line", total > 0 && hit * 100 >= total * 75)
    }
}
