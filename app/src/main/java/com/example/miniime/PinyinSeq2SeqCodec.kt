package com.example.miniime

/**
 * 离线拼音纠错模型的纯 Kotlin 编解码（无 Android/TFLite 依赖，可在 JVM 单测）。
 *
 * 模型规格（tools/train_pinyin_seq2seq.py 同步）：
 * - 输入：16 个 int32 token，PAD=0，a-z = 1..26，右侧补 0；
 * - 输出：48 个槽位（每个输入字符 3 个对齐槽位）× 27 维 logits；
 * - 解码：逐槽位 argmax，跳过 PAD，按序拼回 a-z 字母串。
 */
object PinyinSeq2SeqCodec {
    const val MAX_IN = 16
    const val SLOTS_PER_CHAR = 3
    const val MAX_OUT = MAX_IN * SLOTS_PER_CHAR
    const val VOCAB = 27
    const val PAD = 0

    /** 把用户输入的拼音字母编码为模型输入；含非字母/分隔符或超长时返回 null */
    fun encode(preedit: String): IntArray? {
        val lower = preedit.lowercase()
        if (lower.isEmpty()) return null
        val out = IntArray(MAX_IN)
        var n = 0
        for (ch in lower) {
            when {
                ch in 'a'..'z' -> {
                    if (n >= MAX_IN) return null
                    out[n++] = ch - 'a' + 1
                }
                ch == '\'' -> Unit
                else -> return null
            }
        }
        if (n < 3) return null
        return out
    }

    /** 从模型输出 logits（长度 48*27）解码为纠错后的拼音串 */
    fun decode(logits: FloatArray): String {
        if (logits.size < MAX_OUT * VOCAB) return ""
        val sb = StringBuilder(MAX_IN)
        for (slot in 0 until MAX_OUT) {
            val base = slot * VOCAB
            var best = 0
            var bestScore = logits[base]
            for (v in 1 until VOCAB) {
                val score = logits[base + v]
                if (score > bestScore) {
                    bestScore = score
                    best = v
                }
            }
            if (best in 1..26) sb.append(('a'.code + best - 1).toChar())
        }
        return sb.toString()
    }
}
