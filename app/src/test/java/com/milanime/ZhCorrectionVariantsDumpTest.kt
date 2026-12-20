package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 生成中文产品路径纠错探测的输入：对原始快照的 engine_preedit 调用真实 PinyinCorrection.variants。 */
class ZhCorrectionVariantsDumpTest {
    @Test fun dumpVariantsForSnapshots() {
        for (suffix in listOf("", "_reviewed", "_holdout")) {
            val snap = File("../eval/zh_product_snapshots$suffix.tsv")
            if (suffix.isEmpty()) assertTrue("缺 zh_product_snapshots.tsv（先运行 eval_snapshots）", snap.isFile)
            if (!snap.isFile) continue
            val seen = LinkedHashSet<String>()
            val sb = StringBuilder("# engine_preedit\tvariants(space)\n")
            for (raw in snap.readLines()) {
                val line = raw.trim(); if (line.isEmpty() || line.startsWith("#")) continue
                val cols = line.split('\t'); if (cols.size < 4) continue
                val pre = cols[2]
                if (!seen.add(pre)) continue
                val variants = PinyinCorrection.variants(pre)
                if (variants.isNotEmpty()) sb.append(pre).append('\t').append(variants.joinToString(" ")).append('\n')
            }
            File("../eval/zh_correction_variants$suffix.tsv").writeText(sb.toString())
            println("variants dumped$suffix: ${seen.size} preedits, ${sb.lines().size - 1} invalid with variants")
        }
    }
}
