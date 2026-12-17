package com.example.miniime

import android.content.Context

/**
 * 本地联想增强：记录用户实际连续上屏的汉语词对（A→B），按次数排序预测 B。
 *
 * 纯本地 SharedPreferences 存储，无网络、无权限；数据条目上限 600 对，避免无限增长。
 * 设置页“重置学习数据”会递增 miniime_prefs 里的 hidden_words_ver，这里检测到版本变化时清空。
 */
class LocalPredictor(context: Context) {
    private val appCtx = context.applicationContext
    private val sp = appCtx.getSharedPreferences("miniime_assoc", Context.MODE_PRIVATE)
    private val prefs = appCtx.getSharedPreferences("miniime_prefs", Context.MODE_PRIVATE)

    /** key = 上下文词，value = (下一词 → 次数)，保持插入顺序便于同次数时稳定排序 */
    private val map = HashMap<String, LinkedHashMap<String, Int>>()
    private var loadedVersion = -1
    private var pairCount = 0

    init {
        reload()
    }

    /** 若设置页刚重置过学习数据则清空本地词对 */
    fun reload() {
        val ver = try { prefs.getInt("hidden_words_ver", 0) } catch (_: Throwable) { 0 }
        map.clear()
        pairCount = 0
        val savedVer = try { sp.getInt("ver", -1) } catch (_: Throwable) { -1 }
        if (savedVer != ver) {
            try { sp.edit().clear().putInt("ver", ver).apply() } catch (_: Throwable) {}
            loadedVersion = ver
            return
        }
        loadedVersion = ver
        try {
            val set = sp.getStringSet("pairs", null) ?: return
            for (raw in set) {
                val p = raw.split('\u0001')
                if (p.size != 3) continue
                val prev = p[0]
                val next = p[1]
                val cnt = p[2].toIntOrNull() ?: continue
                if (prev.isEmpty() || next.isEmpty() || cnt <= 0) continue
                val inner = map.getOrPut(prev) { LinkedHashMap() }
                inner[next] = (inner[next] ?: 0) + cnt
                pairCount++
            }
        } catch (_: Throwable) {}
    }

    private fun syncVersion() {
        val ver = try { prefs.getInt("hidden_words_ver", 0) } catch (_: Throwable) { 0 }
        if (ver != loadedVersion) reload()
    }

    /** 返回该上下文词之后最常出现的下一词（最多 limit 个） */
    fun predict(prev: String, limit: Int): List<String> {
        if (prev.isEmpty() || limit <= 0) return emptyList()
        syncVersion()
        val inner = map[prev] ?: return emptyList()
        if (inner.isEmpty()) return emptyList()
        // 条目通常 <= 20，直接排序即可，避免额外结构
        val entries = inner.entries.sortedByDescending { it.value }
        val out = ArrayList<String>(minOf(limit, entries.size))
        for (e in entries) {
            if (e.key != prev) out.add(e.key)
            if (out.size >= limit) break
        }
        return out
    }

    /** 记录一次真实输入转移：prev → next */
    fun learn(prev: String, next: String) {
        if (prev.isEmpty() || next.isEmpty() || prev == next) return
        if (prev.length > 6 || next.length > 6) return
        syncVersion()
        val inner = map.getOrPut(prev) { LinkedHashMap() }
        val old = inner[next] ?: 0
        if (old == 0) pairCount++
        inner[next] = old + 1
        // 单个上下文最多保留 12 个后继，全局最多 600 对
        if (inner.size > 12) {
            val keep = inner.entries.sortedByDescending { it.value }.take(12)
            inner.clear()
            for (e in keep) inner[e.key] = e.value
        }
        if (pairCount > 600) pruneTo(600)
        persist()
    }

    private fun pruneTo(maxPairs: Int) {
        val all = ArrayList<Triple<String, String, Int>>(pairCount)
        for ((prev, inner) in map) {
            for ((next, cnt) in inner) all.add(Triple(prev, next, cnt))
        }
        all.sortByDescending { it.third }
        map.clear()
        pairCount = 0
        for (t in all.take(maxPairs)) {
            val inner = map.getOrPut(t.first) { LinkedHashMap() }
            inner[t.second] = t.third
            pairCount++
        }
    }

    private fun persist() {
        try {
            val set = HashSet<String>(pairCount * 2 + 4)
            for ((prev, inner) in map) {
                for ((next, cnt) in inner) set.add("$prev\u0001$next\u0001$cnt")
            }
            sp.edit().putStringSet("pairs", set).putInt("ver", loadedVersion).apply()
        } catch (_: Throwable) {}
    }

    companion object {
        fun isHanToken(text: String): Boolean {
            if (text.isEmpty() || text.length > 6) return false
            for (ch in text) {
                if (ch.code !in 0x4E00..0x9FFF) return false
            }
            return true
        }

        /** 长词取末尾两字作为联想上下文，既有上下文感也更容易命中本地学习；1~2 字词原样保留 */
        fun normToken(text: String): String {
            if (!isHanToken(text)) return ""
            return if (text.length > 2) text.substring(text.length - 2) else text
        }
    }
}
