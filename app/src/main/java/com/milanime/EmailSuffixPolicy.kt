package com.milanime

import java.util.Locale

/**
 * 邮箱后缀候选（v0.9.232，学习水杉 0.11.0 的离线小工具思路，纯 Kotlin 重写）：
 *
 * 只看光标前最多 [MAX_CONTEXT] 个字符，末尾须是 `<本地部分>@<已打域名>`：
 * 本地部分至少一个 ASCII 字母/数字/._%+-，已打域名只含 ASCII 字母/数字/./-；
 * 以最后一个 `@` 为准，全角 `＠` 不触发。给出以已打域名开头（忽略大小写）的后缀，
 * 已打域名本身已是完整后缀时不再给。不联网、不落盘、不增加权限。
 */
object EmailSuffixPolicy {
    const val MAX_CONTEXT = 64

    /** 常用邮箱后缀：国内常用在前，其后海外；与设置说明/候选栏共用同一顺序。 */
    val SUFFIXES: List<String> = listOf(
        "@qq.com", "@163.com", "@126.com", "@foxmail.com", "@139.com", "@189.cn", "@aliyun.com",
        "@gmail.com", "@icloud.com", "@yahoo.com",
        "@proton.me", "@protonmail.com", "@aol.com", "@mail.com", "@gmx.com", "@naver.com", "@yahoo.co.jp",
    )

    data class Match(val typedDomain: String, val suffixes: List<String>)

    /**
     * 点选某个后缀时对编辑器的动作：先删光标前 [deleteCount] 个字符（已打域名），
     * 再插入 [insert]（后缀去掉 `@`，统一小写）。
     */
    data class Replacement(val deleteCount: Int, val insert: String)

    fun match(beforeCursor: CharSequence?): Match? {
        if (beforeCursor == null) return null
        val end = beforeCursor.length
        var at = end
        while (at > 0 && domainChar(beforeCursor[at - 1])) at--
        if (at == 0 || beforeCursor[at - 1] != '@') return null
        val atIndex = at - 1
        if (atIndex == 0 || !localChar(beforeCursor[atIndex - 1])) return null
        val typed = beforeCursor.subSequence(at, end).toString()
        val needle = "@" + typed.lowercase(Locale.ROOT)
        val matches = ArrayList<String>(SUFFIXES.size)
        for (suffix in SUFFIXES) {
            if (suffix == needle) return null
            if (suffix.startsWith(needle)) matches.add(suffix)
        }
        return if (matches.isEmpty()) null else Match(typed, matches)
    }

    /** 后缀不属于本次候选时返回 null，调用方不得上屏。 */
    fun replacement(match: Match?, suffix: String?): Replacement? {
        if (match == null || suffix == null || suffix !in match.suffixes) return null
        return Replacement(match.typedDomain.length, suffix.substring(1))
    }

    fun replacement(beforeCursor: CharSequence?, suffix: String?): Replacement? =
        replacement(match(beforeCursor), suffix)

    private fun isAsciiLetterOrDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z'

    private fun domainChar(c: Char): Boolean = isAsciiLetterOrDigit(c) || c == '.' || c == '-'

    private fun localChar(c: Char): Boolean =
        isAsciiLetterOrDigit(c) || c == '.' || c == '_' || c == '%' || c == '+' || c == '-'
}