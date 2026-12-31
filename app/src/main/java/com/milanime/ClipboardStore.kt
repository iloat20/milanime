package com.milanime

import android.content.Context

/**
 * 剪贴板单条记录：文本、收录时间戳、是否固定。
 * 固定项永远排在前面，其余按时间倒序。
 */
data class ClipEntry(
    val text: String,
    val timeMs: Long,
    val pinned: Boolean = false,
)

/**
 * 剪贴板历史（本地 SharedPreferences 持久化，最多 [MAX_ITEMS] 条，自动去重）。
 * 不需要任何权限：输入法窗口有焦点时可以读系统剪贴板。
 *
 * 持久化格式：新格式为对象数组 `[{"t":"...","ts":123,"p":true},...]`；
 * 兼容旧版字符串数组 `["a","b"]`（解码后时间记为 0、未固定）。
 *
 * 排序 / 去重 / 截断 / 固定 / JSON 编解码均放在不依赖 Android 的 internal 纯函数中，
 * 可直接在 JVM 单元测试里调用（编解码不使用 org.json，android.jar 的 stub 在单测里会抛异常）。
 */
object ClipboardStore {

    /** v0.9.232：容量由 30 提到 100 条，固定项保留；旧历史直接兼容。 */
    const val MAX_ITEMS = 100
    /** 单条最多 10,000 UTF-16 单元（与上游同量级），避免剪贴板历史把共享偏好撑爆。 */
    const val MAX_ITEM_CHARS = 10_000
    /** 单条 UTF-8 字节上限 100,000（防止 4 字节 emoji 等长文本占用过大）。 */
    const val MAX_ITEM_BYTES = 100_000

    // 兼容旧版剪贴板历史的 prefs 文件名：保留 "milanime_clipboard"
    private const val PREFS = "milanime_clipboard"
    private const val KEY = "items"

    /** 每次写入递增：输入法服务据此发现设置页/其他入口已修改历史，及时重载内存副本 */
    @Volatile
    var generation: Int = 0
        private set

    // ------------------------------------------------------------------
    // 持久化（仅这里触碰 Context / SharedPreferences）
    // ------------------------------------------------------------------

    fun load(context: Context): MutableList<ClipEntry> {
        val raw = try {
            Prefs.prefs(context, PREFS).getString(KEY, null)
        } catch (_: Throwable) {
            null
        }
        return decode(raw)
    }

    /** 同步落盘并返回是否成功；只有真实写入成功才递增 generation，避免内存副本与磁盘代次错位。 */
    fun save(context: Context, items: List<ClipEntry>): Boolean {
        return try {
            val ok = Prefs.prefs(context, PREFS).edit()
                .putString(KEY, encode(items))
                .commit()
            if (ok) generation++
            ok
        } catch (_: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------
    // 内存操作（纯 JVM 逻辑，无 Android 依赖）
    // ------------------------------------------------------------------

    /**
     * 加入一条剪贴板内容。
     * - trim 后为空、超过单条字数/字节上限 → 返回 false；
     * - 已是首条且内容、时间都相同 → 返回 false（避免每次弹键盘重复写盘）；
     * - 已存在 → 移到对应区块最前并更新时间，保留 pinned 标记；
     * - 新条插到固定区块之后；截断到 [MAX_ITEMS]，优先丢未固定最旧；
     * - 返回是否发生了变化。
     */
    fun add(items: MutableList<ClipEntry>, text: String, nowMs: Long): Boolean =
        addImpl(items, text, nowMs)

    /** 翻转指定条目固定状态，保持 pinned 在前、其余时间倒序；越界返回 false，否则返回 true */
    fun togglePin(items: MutableList<ClipEntry>, index: Int): Boolean {
        if (index !in items.indices) return false
        val old = items[index]
        items[index] = old.copy(pinned = !old.pinned)
        normalize(items)
        return true
    }

    /** 删除指定条目；越界返回 false，否则返回 true */
    fun removeAt(items: MutableList<ClipEntry>, index: Int): Boolean {
        if (index !in items.indices) return false
        items.removeAt(index)
        return true
    }

    /** 清空全部；原本为空返回 false，否则返回 true */
    fun clear(items: MutableList<ClipEntry>): Boolean {
        if (items.isEmpty()) return false
        items.clear()
        return true
    }

    /** 修改指定条目文本（保持固定状态与顺序语义：更新时间后重排）；空/超长/越界返回 false。 */
    fun updateAt(items: MutableList<ClipEntry>, index: Int, text: String, nowMs: Long): Boolean {
        if (index !in items.indices) return false
        val t = text.trim()
        if (!isStorable(t)) return false
        val old = items[index]
        items[index] = old.copy(text = t, timeMs = nowMs)
        normalize(items)
        truncate(items)
        return true
    }

    /** 搜索：大小写不敏感的子串匹配；空查询返回全部（保持原顺序）。 */
    fun filter(items: List<ClipEntry>, query: String): List<ClipEntry> {
        val q = query.trim()
        if (q.isEmpty()) return items
        return items.filter { it.text.contains(q, ignoreCase = true) }
    }

    /** 单条是否可入库：trim 后非空且不超过 UTF-16 字数 / UTF-8 字节上限。 */
    fun isStorable(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.length > MAX_ITEM_CHARS) return false
        return utf8Length(t) <= MAX_ITEM_BYTES
    }

    /** 不分配字节数组的 UTF-8 字节数估算（替换字符按 3 字节，与标准编码器一致）。 */
    internal fun utf8Length(text: String): Int {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            bytes += when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            i += Character.charCount(cp)
        }
        return bytes
    }

    // ------------------------------------------------------------------
    // 纯函数内部实现（供 JVM 单测直接调用）
    // ------------------------------------------------------------------

    internal fun addImpl(items: MutableList<ClipEntry>, text: String, nowMs: Long): Boolean {
        val t = text.trim()
        if (!isStorable(t)) return false

        // 已是最新一条且时间/内容相同：不重排、不写盘
        val first = items.firstOrNull()
        if (first != null && first.text == t && first.timeMs == nowMs) return false

        val existing = items.indexOfFirst { it.text == t }
        if (existing >= 0) {
            val old = items[existing]
            items.removeAt(existing)
            // 已存在：移到最前并更新时间，保留 pinned
            items.add(0, old.copy(timeMs = nowMs))
        } else {
            items.add(ClipEntry(t, nowMs, pinned = false))
        }

        normalize(items)
        truncate(items)
        return true
    }

    /** 原地排序：pinned 在前，各自区块内按时间倒序（稳定）。返回顺序是否发生变化。 */
    internal fun normalize(items: MutableList<ClipEntry>): Boolean {
        val sorted = items.sortedWith(
            compareByDescending<ClipEntry> { it.pinned }
                .thenByDescending { it.timeMs },
        )
        val changed = items != sorted
        if (changed) {
            items.clear()
            items.addAll(sorted)
        }
        return changed
    }

    /** 截断到 [MAX_ITEMS]：优先删除未固定条目里最旧的；全部固定时删末尾最旧。返回是否有删除。 */
    internal fun truncate(items: MutableList<ClipEntry>): Boolean {
        var removed = false
        while (items.size > MAX_ITEMS) {
            val idx = items.indexOfLast { !it.pinned }
            val target = if (idx >= 0) idx else items.size - 1
            items.removeAt(target)
            removed = true
        }
        return removed
    }

    // ------------------------------------------------------------------
    // JSON 编解码（手写最小实现，不依赖 org.json，JVM 可跑）
    // ------------------------------------------------------------------

    internal fun encode(items: List<ClipEntry>): String {
        val sb = StringBuilder("[")
        items.forEachIndexed { i, e ->
            if (i > 0) sb.append(',')
            sb.append("{\"t\":").append(jsonString(e.text))
            sb.append(",\"ts\":").append(e.timeMs)
            sb.append(",\"p\":").append(e.pinned)
            sb.append('}')
        }
        return sb.append(']').toString()
    }

    /** 解码：新格式对象数组；兼容旧版字符串数组。解析失败返回空列表，不抛异常。 */
    internal fun decode(raw: String?): MutableList<ClipEntry> {
        if (raw.isNullOrBlank()) return mutableListOf()
        val out = ArrayList<ClipEntry>()
        return try {
            val root = JsonMini.parse(raw)
            if (root is List<*>) {
                root.forEach { el ->
                    when (el) {
                        is Map<*, *> -> {
                            val t = (el["t"] as? String) ?: return@forEach
                            if (!isStorable(t)) return@forEach
                            val ts = (el["ts"] as? Number)?.toLong() ?: 0L
                            val p = el["p"] as? Boolean ?: false
                            out.add(ClipEntry(t, ts, p))
                        }
                        is String -> if (isStorable(el)) out.add(ClipEntry(el, 0L, false))
                        else -> {}
                    }
                }
            }
            out
        } catch (_: Throwable) {
            mutableListOf()
        }
    }

    private fun jsonString(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c.code < 0x20) {
                    sb.append("\\u%04x".format(c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        return sb.append('"').toString()
    }
}

/**
 * 最小 JSON 解析器：仅覆盖本持久化格式所需（对象 / 数组 / 字符串 / 数字 / 布尔 / null），
 * 供 [ClipboardStore.decode] 在 JVM 单测环境下使用，不依赖 android.jar 的 org.json stub。
 */
private object JsonMini {

    fun parse(s: String): Any? {
        val p = Parser(s)
        val v = p.value()
        p.ws()
        return v
    }

    private class Parser(val s: String) {
        private var i = 0

        fun ws() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun value(): Any? {
            ws()
            if (i >= s.length) return null
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> num()
            }
        }

        private fun obj(): Map<String, Any?> {
            val map = HashMap<String, Any?>()
            i++ // '{'
            ws()
            if (i < s.length && s[i] == '}') { i++; return map }
            while (i < s.length) {
                ws()
                val key = str()
                ws()
                if (i < s.length && s[i] == ':') i++
                map[key] = value()
                ws()
                when {
                    i < s.length && s[i] == ',' -> i++
                    i < s.length && s[i] == '}' -> { i++; break }
                    else -> break
                }
            }
            return map
        }

        private fun arr(): List<Any?> {
            val list = ArrayList<Any?>()
            i++ // '['
            ws()
            if (i < s.length && s[i] == ']') { i++; return list }
            while (i < s.length) {
                list.add(value())
                ws()
                when {
                    i < s.length && s[i] == ',' -> i++
                    i < s.length && s[i] == ']' -> { i++; break }
                    else -> break
                }
            }
            return list
        }

        private fun str(): String {
            val sb = StringBuilder()
            i++ // opening quote
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' -> { i++; return sb.toString() }
                    c == '\\' -> {
                        i++
                        if (i >= s.length) break
                        when (s[i]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            'r' -> sb.append('\r')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                val hex = s.substring(i + 1, minOf(i + 5, s.length))
                                sb.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                                i += 4
                            }
                            else -> sb.append(s[i])
                        }
                        i++
                    }
                    else -> { sb.append(c); i++ }
                }
            }
            return sb.toString()
        }

        private fun num(): Any? {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "-+.eE")) i++
            val raw = s.substring(start, i)
            val asLong = raw.toLongOrNull()
            return asLong ?: raw.toDoubleOrNull() ?: raw
        }

        private fun expect(word: String) {
            if (s.startsWith(word, i)) i += word.length
        }
    }
}
