package com.milanime

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 诊断 ZIP 构建（v0.9.232，纯 JVM）：把调用方传入的固定类别文本打成 ZIP 字节。
 * 只接受文件名→文本映射；调用方负责过滤隐私（不写输入内容、剪贴板正文、凭据）。
 */
object DiagnosticsZipBuilder {
    const val MAX_ENTRY_CHARS = 200_000

    fun build(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((rawName, rawText) in entries) {
                val name = sanitizeName(rawName)
                if (name.isEmpty()) continue
                zip.putNextEntry(ZipEntry(name))
                val text = if (rawText.length > MAX_ENTRY_CHARS) rawText.take(MAX_ENTRY_CHARS) + "\n…(truncated)" else rawText
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** 去掉路径分隔符与控制字符，避免压缩包内出现目录穿越/空名。 */
    fun sanitizeName(raw: String): String {
        val cleaned = raw.map { c ->
            when {
                c == '/' || c == '\\' -> '_'
                c.code < 0x20 || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|' -> '_'
                else -> c
            }
        }.joinToString("").trim().trim('.')
        return cleaned.take(80)
    }
}
