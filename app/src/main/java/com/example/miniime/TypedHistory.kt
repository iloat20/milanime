package com.example.miniime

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
    fun normalizeKey(preedit: String): String = preedit.trim().lowercase(Locale.ROOT)

    data class Promoted(
        val words: List<String>,
        val map: IntArray?,
        val localWords: Array<String?>?
    )

    /**
     * 把 remembered 提到候选首位：
     * - 仍在列表里：移动到首位并同步 engine 下标映射；
     * - 不在列表里：补成合成候选（map=-1），保证下次仍能显示在第一位；
     * - 已在首位或无候选时返回 null，表示无需调整。
     */
    fun promote(remembered: String, words: List<String>, map: IntArray?): Promoted? {
        if (remembered.isEmpty() || words.isEmpty()) return null
        val idx = words.indexOf(remembered)
        if (idx == 0) return null
        val n = words.size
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
    private val sp = appCtx.getSharedPreferences("miniime_typed_history", Context.MODE_PRIVATE)
    private val prefs = appCtx.getSharedPreferences("miniime_prefs", Context.MODE_PRIVATE)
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
            for (raw in set) {
                val p = raw.split('\u0001')
                if (p.size != 2) continue
                val key = TypedHistory.normalizeKey(p[0])
                val text = p[1]
                if (key.isNotEmpty() && text.isNotEmpty()) map[key] = text
            }
            trimToLimit()
        } catch (_: Throwable) {}
    }

    private fun syncVersion() {
        val ver = try { prefs.getInt("hidden_words_ver", 0) } catch (_: Throwable) { 0 }
        if (ver != loadedVersion) reload()
    }

    fun lookup(preedit: String): String? {
        if (preedit.isEmpty()) return null
        syncVersion()
        return map[TypedHistory.normalizeKey(preedit)]
    }

    fun remember(preedit: String, text: String) {
        val key = TypedHistory.normalizeKey(preedit)
        if (key.isEmpty() || text.isEmpty()) return
        syncVersion()
        map.remove(key)
        map[key] = text
        trimToLimit()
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
            val set = HashSet<String>(map.size * 2 + 2)
            for ((key, text) in map) set.add("$key\u0001$text")
            sp.edit().putStringSet("entries", set).putInt("ver", loadedVersion).apply()
        } catch (_: Throwable) {}
    }

    companion object {
        private const val PERSIST_DELAY_MS = 600L
    }
}
