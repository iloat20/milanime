package com.milaniem

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.io.File

/** 英文词表分级加载与本地用户词频存储（仅本机，无网络）。 */
object EnglishLexiconStore {
    private const val TAG = "milaniem"
    const val MAX_WORDS = 12000
    private const val PREF_WORDS = "english_user_words"
    private const val PREF_PAIRS = "english_user_pairs"

    /** 只读 msime-english.db 高频 Top 12,000（按 weight 降序），调用方应在后台线程执行。 */
    fun loadEntries(context: Context): List<EnglishSession.Entry> {
        val dbFile = File(DictInstaller.targetDir(context), "msime-english.db")
        if (!dbFile.isFile) return emptyList()
        var db: SQLiteDatabase? = null
        val out = ArrayList<EnglishSession.Entry>(MAX_WORDS)
        val seen = HashSet<String>(MAX_WORDS * 2)
        try {
            db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            db.rawQuery(
                "SELECT word, weight FROM english_words WHERE length(word) BETWEEN 1 AND 24 " +
                    "ORDER BY weight DESC LIMIT " + (MAX_WORDS * 2), null
            ).use { c ->
                while (c.moveToNext() && out.size < MAX_WORDS) {
                    val w = c.getString(0).lowercase()
                    if (w.isEmpty() || w.length > 24 || w.any { it !in 'a'..'z' }) continue
                    if (!seen.add(w)) continue
                    out.add(EnglishSession.Entry(w, c.getLong(1).coerceAtLeast(1L)))
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "读取英文高频词表失败", t)
        } finally {
            try { db?.close() } catch (_: Throwable) {}
        }
        return out
    }

    /** v0.9.96：打开英文长尾 mmap 索引（不加载进堆）；缺失时先在后台补齐。失败返回 null，核心 Top12k 不受影响。 */
    fun openTailIndex(context: Context): EnglishTailIndex? {
        val file = File(DictInstaller.targetDir(context), DictInstaller.ENGLISH_TAIL_FILE)
        if (!file.isFile || file.length() != DictInstaller.ENGLISH_TAIL_BYTES) DictInstaller.ensureEnglishTailIndex(context)
        return EnglishTailIndex.open(file)
    }

    fun loadUserCounts(context: Context): Map<String, Int> = loadMap(context, PREF_WORDS)

    fun loadPairCounts(context: Context): Map<String, Map<String, Int>> {
        val flat = HashMap<String, HashMap<String, Int>>()
        val raw = loadMap(context, PREF_PAIRS)
        for ((k, v) in raw) {
            val sep = k.indexOf('\u0001')
            if (sep <= 0 || sep >= k.length - 1) continue
            val prev = k.substring(0, sep)
            val word = k.substring(sep + 1)
            (flat.getOrPut(prev) { HashMap() })[word] = v
        }
        return flat
    }

    private fun loadMap(context: Context, key: String): Map<String, Int> {
        val out = HashMap<String, Int>()
        try {
            Prefs.prefs(context).getStringSet(key, null)?.forEach { entry ->
                val sep = entry.lastIndexOf(':')
                if (sep <= 0 || sep >= entry.length - 1) return@forEach
                val w = entry.substring(0, sep)
                val c = entry.substring(sep + 1).toIntOrNull() ?: return@forEach
                if (w.isNotEmpty() && c > 0) out[w] = c
            }
        } catch (_: Throwable) {}
        return out
    }

    fun save(session: EnglishSession, context: Context) {
        try {
            val words = session.exportUserCounts().entries
                .sortedByDescending { it.value }.take(200)
                .map { "${it.key}:${it.value}" }.toSet()
            val pairs = ArrayList<String>()
            for ((prev, m) in session.exportPairCounts()) {
                for ((w, c) in m) pairs.add("$prev\u0001$w:$c")
            }
            val pairSet = pairs.sortedByDescending { it.substringAfterLast(':').toIntOrNull() ?: 0 }.take(200).toSet()
            Prefs.prefs(context).edit()
                .putStringSet(PREF_WORDS, words)
                .putStringSet(PREF_PAIRS, pairSet)
                .apply()
        } catch (_: Throwable) {}
    }
}
