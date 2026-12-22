package com.milanime

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.Locale

/**
 * 已上屏文本记忆：同一个拼音再次输入时，把上次选过的字/词排在候选最前。
 * 纯本机 SharedPreferences 存储，无网络、无权限；最多保留 300 组拼音→文本。
 */
object TypedHistory {
    const val MAX_ENTRIES = 300

    /** 拼音归一化键：去首尾空白、转小写；保留分隔符，避免把 xian 与 xi'an 混为同一组 */
    fun normalizeKey(preedit: String): String {
        // v0.9.129：快照摘要/记忆查找每键都会调用；已规范的小写预编辑直接复用原串，避免每次分配新 String。
        val n = preedit.length
        if (n == 0) return preedit
        var needsNorm = false
        for (i in 0 until n) {
            val ch = preedit[i]
            if (ch.isUpperCase() || ((i == 0 || i == n - 1) && ch.isWhitespace())) {
                needsNorm = true
                break
            }
        }
        return if (needsNorm) preedit.trim().lowercase(Locale.ROOT) else preedit
    }

    /** 记忆表条目上限：超出时淘汰最久未使用的键（LinkedHashMap 插入顺序重排） */
    fun rememberIn(map: MutableMap<String, String>, preedit: String, text: String): Boolean {
        val key = normalizeKey(preedit)
        if (key.isEmpty() || text.isEmpty()) return false
        map.remove(key)
        map[key] = text
        while (map.size > MAX_ENTRIES) {
            val it = map.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
        return true
    }

    fun lookupIn(map: Map<String, String>, preedit: String): String? {
        if (preedit.isEmpty()) return null
        return map[normalizeKey(preedit)]
    }

    /** 持久化编码：每条 "归一化键\u0001上屏文本"；编解码可逆，供重启后恢复与 JVM 测试 */
    fun encode(map: Map<String, String>): Set<String> {
        val out = HashSet<String>(map.size * 2 + 2)
        for ((k, v) in map) if (k.isNotEmpty() && v.isNotEmpty()) out.add(k + "\u0001" + v)
        return out
    }

    fun decode(entries: Set<String>?): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (entries == null) return out
        for (raw in entries) {
            val p = raw.split('\u0001')
            if (p.size != 2) continue
            val key = normalizeKey(p[0])
            val text = p[1]
            if (key.isNotEmpty() && text.isNotEmpty()) out[key] = text
        }
        while (out.size > MAX_ENTRIES) {
            val it = out.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
        return out
    }

    /** 记忆词是否允许提升：隐藏词/敏感为空不允许；纯 ASCII 词必须正好等于当前预编辑（去撇号），
     * 防止历史里曾误上屏的英文前缀补全（如 gao→gaol）永远压在中文首选上；v0.9.97 移除英文尾词豁免。 */
    fun isPromotable(preedit: String, remembered: String, hiddenWords: Set<String>): Boolean {
        if (remembered.isEmpty() || remembered in hiddenWords) return false
        var pureAscii = true
        for (ch in remembered) {
            if (!(ch in 'a'..'z' || ch in 'A'..'Z' || ch == '\'' || ch == '-')) { pureAscii = false; break }
        }
        if (!pureAscii) return true
        val raw = preedit.replace("'", "")
        return remembered.equals(raw, ignoreCase = true)
    }

    data class Promoted(
        val words: List<String>,
        val map: IntArray?,
        val localWords: Array<String?>?
    )

    /**
     * 把 remembered 提到候选首位：
     * - 仍在列表里：移动到首位并同步 engine 下标映射；
     * - 若 remembered 属于补全/纠错/辅助来源，而列表里已有精确/简拼/模糊主层候选，
     *   则不越级置顶（避免曾选过的长补全词如 你还可以 永久压住 你好）；
     * - 不在列表里：补成合成候选（map=-1），保证下次仍能显示在第一位；
     * - 已在首位或无候选时返回 null，表示无需调整。
     */
    fun promote(remembered: String, words: List<String>, map: IntArray?, sources: IntArray? = null): Promoted? {
        if (remembered.isEmpty() || words.isEmpty()) return null
        val idx = words.indexOf(remembered)
        if (idx == 0) return null
        val n = words.size
        if (idx > 0 && sources != null && sources.size == n && CandidateSources.layerOf(sources[idx]) > 0) {
            for (s in sources) {
                if (CandidateSources.layerOf(s) == 0) return null
            }
        }
        val oldIds = IntArray(n) { map?.getOrNull(it) ?: it }
        val newWords: List<String>
        val newIds: IntArray
        if (idx < 0) {
            val list = ArrayList<String>(n + 1)
            list.add(remembered)
            list.addAll(words)
            newWords = list
            newIds = IntArray(n + 1)
            newIds[0] = -1
            for (i in 0 until n) newIds[i + 1] = oldIds[i]
        } else {
            val list = ArrayList<String>(n)
            list.add(words[idx])
            for (i in 0 until n) if (i != idx) list.add(words[i])
            newWords = list
            newIds = IntArray(n)
            newIds[0] = oldIds[idx]
            for (k in 1 until n) {
                val oldPos = if (k - 1 < idx) k - 1 else k
                newIds[k] = oldIds[oldPos]
            }
        }
        var identity = true
        var hasSynthetic = false
        for (i in newIds.indices) {
            if (newIds[i] != i) identity = false
            if (newIds[i] < 0) hasSynthetic = true
        }
        val newMap = if (identity) null else newIds
        val local = if (hasSynthetic) Array(newWords.size) { if (newIds[it] < 0) newWords[it] else null } else null
        return Promoted(newWords, newMap, local)
    }
}

/** 纯本地持久化：初始化在后台线程完成，主线程只读写内存映射；写入按 600ms 防抖合并。 */
class TypedHistoryStore(context: Context) {
    private val appCtx = context.applicationContext
    // 兼容旧版上屏历史的 prefs 文件名：保留 "milanime_typed_history"
    private val sp = appCtx.getSharedPreferences("milanime_typed_history", Context.MODE_PRIVATE)
    // 兼容旧版 prefs 文件名：与 Prefs.FILE 同一份旧数据，保留 "milanime_prefs"
    private val prefs = appCtx.getSharedPreferences("milanime_prefs", Context.MODE_PRIVATE)
    private val map = LinkedHashMap<String, String>()
    private var loadedVersion = -1
    private val mainHandler = Handler(Looper.getMainLooper())
    private var dirty = false
    private var persistScheduled = false
    private val persistRunnable = Runnable { persistNow() }

    init {
        reload()
    }

    fun flush() {
        mainHandler.removeCallbacks(persistRunnable)
        persistScheduled = false
        persistNow()
    }

    /** 设置页「重置学习数据」会递增 hidden_words_ver，这里按版本号清空已打过的文本。 */
    fun reload() {
        if (dirty) flush()
        val ver = try { prefs.getInt("hidden_words_ver", 0) } catch (_: Throwable) { 0 }
        if (loadedVersion == ver) return
        map.clear()
        loadedVersion = ver
        val savedVer = try { sp.getInt("ver", -1) } catch (_: Throwable) { -1 }
        if (savedVer != ver) {
            try { sp.edit().clear().putInt("ver", ver).apply() } catch (_: Throwable) {}
            return
        }
        try {
            val set = sp.getStringSet("entries", null) ?: return
            map.putAll(TypedHistory.decode(set))
            trimToLimit()
        } catch (_: Throwable) {}
    }

    private fun syncVersion() {
        val ver = try { prefs.getInt("hidden_words_ver", 0) } catch (_: Throwable) { 0 }
        if (ver != loadedVersion) reload()
    }

    fun lookup(preedit: String): String? {
        syncVersion()
        return TypedHistory.lookupIn(map, preedit)
    }

    /** v0.9.149：导出当前记忆表（`key\u0001text`）同步给 Rust 引擎；仅主线程调用 */
    fun entries(): Array<String> {
        syncVersion()
        return TypedHistory.encode(map).toTypedArray()
    }

    fun remember(preedit: String, text: String) {
        val key = TypedHistory.normalizeKey(preedit)
        if (key.isEmpty() || text.isEmpty()) return
        syncVersion()
        TypedHistory.rememberIn(map, key, text)
        dirty = true
        if (!persistScheduled) {
            persistScheduled = true
            mainHandler.postDelayed(persistRunnable, PERSIST_DELAY_MS)
        }
    }

    private fun trimToLimit() {
        while (map.size > TypedHistory.MAX_ENTRIES) {
            val it = map.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    private fun persistNow() {
        if (!dirty) return
        dirty = false
        try {
            val set = TypedHistory.encode(map)
            sp.edit().putStringSet("entries", set).putInt("ver", loadedVersion).apply()
        } catch (_: Throwable) {}
    }

    companion object {
        private const val PERSIST_DELAY_MS = 600L
    }
}
