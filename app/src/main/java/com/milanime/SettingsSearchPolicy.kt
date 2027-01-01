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

    /**
     * 两级定位：先只匹配设置项可见标题（primary），全部未命中才降级到折叠说明/无障碍描述（secondary）。
     * 避免搜索「剪贴板」先命中诊断按钮说明里的「放进剪贴板」，而跳过真正的剪贴板历史开关。
     */
    fun bestMatch(query: String, primaryTexts: List<String>, secondaryTexts: List<String>): Int {
        if (tokens(query).isEmpty()) return -1
        val titleHit = primaryTexts.indexOfFirst { matches(query, it) }
        if (titleHit >= 0) return titleHit
        for (i in primaryTexts.indices) {
            val merged = primaryTexts[i] + " " + secondaryTexts.getOrElse(i) { "" }
            if (matches(query, merged)) return i
        }
        return -1
    }
}
