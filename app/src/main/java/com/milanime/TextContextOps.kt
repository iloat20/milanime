package com.milanime

/** 文本上下文的纯 JVM 裁剪/删除辅助，便于在不依赖 Android 环境的单测中验证代理对与边界行为。 */
internal object TextContextOps {
    const val CONTEXT_LIMIT = 64
    private const val HAN_TOKEN_LIMIT = 6

    /** 把上下文裁剪到最多 [CONTEXT_LIMIT] 个 UTF-16 单元，且不把代理对从中间切开。 */
    fun trimToLastLimit(sb: StringBuilder) {
        if (sb.length <= CONTEXT_LIMIT) return
        var cut = sb.length - CONTEXT_LIMIT
        if (cut > 0 && Character.isLowSurrogate(sb[cut])) cut++
        sb.delete(0, cut)
    }

    /** 删除末尾一个码点（BMP 字符 1 个 char，代理对 2 个 char）。 */
    fun deleteLastCodePoint(sb: StringBuilder): Int {
        if (sb.isEmpty()) return 0
        var n = 1
        val last = sb.length - 1
        if (last > 0 && Character.isLowSurrogate(sb[last]) && Character.isHighSurrogate(sb[last - 1])) {
            n = 2
        }
        sb.setLength(sb.length - n)
        return n
    }

    /** 截取末尾最多 6 个汉字的上下文作为本地联想 token；非汉字结尾返回空串。 */
    fun trailingHanToken(sb: CharSequence): String {
        var end = sb.length
        var begin = end
        while (begin > 0 && end - begin < HAN_TOKEN_LIMIT) {
            val ch = sb[begin - 1]
            if (ch.code !in 0x4E00..0x9FFF) break
            begin--
        }
        return if (begin < end) sb.subSequence(begin, end).toString() else ""
    }

    /** 从末尾删除最多 [count] 个 UTF-16 单元，避免切出孤立高位代理。 */
    fun trimTail(sb: StringBuilder, count: Int): Int {
        if (count <= 0 || sb.isEmpty()) return 0
        var n = count.coerceAtMost(sb.length)
        // 裁剪边界落在低位代理上说明切开了代理对，多删一个高位
        if (n < sb.length && n > 0 && Character.isLowSurrogate(sb[sb.length - n])) n++
        sb.setLength(sb.length - n)
        return n
    }
}
