package com.example.miniime

import java.util.Locale

/**
 * 个人词库文本解析（纯 Kotlin，无 Android 依赖，便于 JVM 自测）。
 *
 * 支持两种格式：
 * 1. MiniIME 文本：每行「拼音编码 词语」，制表符或空格分隔，例如 `woshiceshi 我是测试`；
 * 2. Rime 词典（.dict.yaml 的 `...` 之后条目）：每行「词语 拼音编码 [权重]」，拼音可带空格/声调数字/分隔符。
 *
 * 解析失败的行直接跳过；同编码后出现的词条覆盖先出现的词条。
 */
object PhraseImport {
    data class Item(val key: String, val text: String)

    fun parse(text: String): List<Item> {
        val out = LinkedHashMap<String, String>()
        var first = true
        // Rime .dict.yaml 以 `...` 结束头部，之后才是词条；没有 `...` 时按行猜测格式。
        var rimeEntries = false
        for (raw in text.lineSequence()) {
            var line = raw
            if (first) {
                first = false
                if (line.startsWith("\uFEFF")) line = line.substring(1)
            }
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (trimmed == "---") {
                rimeEntries = false
                continue
            }
            if (trimmed == "...") {
                rimeEntries = true
                continue
            }
            if (trimmed.endsWith(":") && !line.contains('\t')) continue

            val item = if (rimeEntries) {
                parseRimeLine(trimmed)
            } else {
                parseMiniLine(line, trimmed) ?: parseRimeLine(trimmed)
            }
            if (item != null) out[item.key] = item.text
        }
        return out.map { Item(it.key, it.value) }
    }

    private fun parseMiniLine(line: String, trimmed: String): Item? {
        val tab = line.indexOf('\t')
        if (tab > 0) {
            val key = normalizeKey(line.substring(0, tab))
            if (!isValidKey(key) || containsCjk(key)) return null
            val word = line.substring(tab + 1).trim()
            if (!isValidText(word)) return null
            return Item(key, word)
        }
        val parts = trimmed.split(Regex("\\s+"))
        if (parts.size < 2) return null
        val key = normalizeKey(parts[0])
        if (!isValidKey(key) || containsCjk(parts[0])) return null
        val word = trimmed.substring(parts[0].length).trim()
        if (!isValidText(word)) return null
        return Item(key, word)
    }

    private fun parseRimeLine(trimmed: String): Item? {
        val parts = if (trimmed.contains('\t')) {
            trimmed.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
        } else {
            trimmed.split(Regex("\\s+"))
        }
        if (parts.size < 2) return null
        val word = parts[0]
        if (!isValidText(word) || !containsCjk(word)) return null
        // Rime 词条列为：词语、编码、可选权重；无制表符时编码可含空格，尾部纯数字视为权重。
        val rest = parts.drop(1)
        val codeParts = if (rest.size > 1 && rest.last().let(::isWeight)) rest.dropLast(1) else rest
        val key = normalizeRimeCode(codeParts.joinToString(""))
        if (!isValidKey(key)) return null
        return Item(key, word)
    }

    private fun isWeight(s: String): Boolean = s.isNotEmpty() && s.all { it.isDigit() || it == '.' }

    /** Rime 拼音编码归一化：小写、ü→v，去掉声调数字、空格、隔音符号与连字符；其余字符视为非法返回空串。 */
    fun normalizeRimeCode(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim().lowercase(Locale.ROOT)) {
            when {
                ch in 'a'..'z' -> sb.append(ch)
                ch == 'ü' -> sb.append('v')
                ch in '0'..'9' || ch == '\'' || ch == ' ' || ch == '\t' || ch == '_' || ch == '-' -> {}
                else -> return ""
            }
        }
        val key = sb.toString()
        return if (isValidKey(key)) key else ""
    }

    private fun containsCjk(s: String): Boolean {
        for (ch in s) {
            val c = ch.code
            if (c in 0x3400..0x9FFF || c in 0xF900..0xFAFF || c in 0x20000..0x2FA1F) return true
        }
        return false
    }

    private fun normalizeKey(key: String): String = key.trim().lowercase(Locale.ROOT)

    private fun isValidKey(key: String): Boolean =
        key.length in 1..32 && key.all { it in 'a'..'z' }

    private fun isValidText(text: String): Boolean =
        text.isNotEmpty() && text.length <= 64 && text.none { it.isISOControl() }
}
