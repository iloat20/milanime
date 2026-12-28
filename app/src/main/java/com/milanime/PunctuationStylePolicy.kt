package com.milanime

/**
 * 中文标点样式（v0.9.232）：可选的直角引号样式，把符号页的双引号/单引号键输出为
 * `『』` / `「」`，其余映射与 v0.9.231 保持一致。纯 Kotlin，可在 JVM 单测。
 *
 * 默认关闭（保留“”‘’）；成对标点开关开启时，『和「会被 PairedPunctuationPolicy 自动补全。
 */
object PunctuationStylePolicy {
    fun mapChinese(key: String, cornerQuotes: Boolean): String = when (key) {
        "," -> "，"
        "." -> "。"
        "?" -> "？"
        "!" -> "！"
        ":" -> "："
        ";" -> "；"
        "(" -> "（"
        ")" -> "）"
        "~" -> "～"
        "“" -> if (cornerQuotes) "『" else "“"
        "”" -> if (cornerQuotes) "』" else "”"
        "‘" -> if (cornerQuotes) "「" else "‘"
        "’" -> if (cornerQuotes) "」" else "’"
        else -> key
    }
}
