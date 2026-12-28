package com.milanime

/** 设置页关键词搜索的纯策略（v0.9.232）：大小写不敏感，多个关键词按空白拆分并须全部命中。 */
object SettingsSearchPolicy {
    fun tokens(query: String): List<String> =
        query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }

    /** 搜索词为空视为不筛选；每个 token 都须出现在任一可搜索文本里。 */
    fun matches(query: String, searchableText: String): Boolean {
        val ts = tokens(query)
        if (ts.isEmpty()) return true
        val hay = searchableText.lowercase()
        return ts.all { hay.contains(it) }
    }

    /** 返回第一条命中的下标；空查询或没有命中返回 -1。 */
    fun firstMatch(query: String, entries: List<String>): Int {
        if (tokens(query).isEmpty()) return -1
        return entries.indexOfFirst { matches(query, it) }
    }
}
