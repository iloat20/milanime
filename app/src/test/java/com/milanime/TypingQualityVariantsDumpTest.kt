package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 为真实失败案例评测集生成纠错变体输入（真实 PinyinCorrection.variants）。 */
class TypingQualityVariantsDumpTest {
    @Test fun dumpVariantsForTypingQualitySnapshots() {
        val snap = File("../eval/typing_quality_snapshots.tsv")
        assertTrue("缺 eval/typing_quality_snapshots.tsv（先运行 eval_typing_quality）", snap.isFile)
        val seen = LinkedHashSet<String>()
        val sb = StringBuilder("# engine_preedit\tvariants(space)\n")
        for (raw in snap.readLines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val cols = line.split('\t')
            if (cols.size < 4) continue
            val pre = cols[2]
            if (!seen.add(pre)) continue
            val variants = PinyinCorrection.variants(pre)
            if (variants.isNotEmpty()) sb.append(pre).append('\t').append(variants.joinToString(" ")).append('\n')
        }
        File("../eval/typing_quality_variants.tsv").writeText(sb.toString())
        println("typing quality variants dumped: ${seen.size} preedits, ${sb.lines().size - 1} invalid with variants")
    }
}