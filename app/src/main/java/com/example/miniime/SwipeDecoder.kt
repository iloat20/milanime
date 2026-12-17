package com.example.miniime

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln

/**
 * 端侧英文滑行输入解码（完全离线）：
 * 键盘触摸轨迹会记录依次划过的字母键，这里用本地 SCOWL 词频表对候选词做
 * 轨迹子序列 + 首尾键 + 长度 + 键盘邻键 + 词频打分，返回最多 8 个候选供点击上屏。
 */
class SwipeDecoder(context: Context) {
    private data class Entry(val word: String, val weight: Int)

    private val words: List<Entry> = load(context)
    private val logMax: Double = ln(1.0 + (words.maxOfOrNull { it.weight } ?: 1))
    private val qwerty = "qwertyuiopasdfghjklzxcvbnm"
    private val row = IntArray(26) { qwerty.indexOf('a' + it) / 10 }
    private val col = IntArray(26) { qwerty.indexOf('a' + it) % 10 }

    private fun load(context: Context): List<Entry> {
        val out = ArrayList<Entry>(12000)
        val dbFile = File(DictInstaller.targetDir(context), "msime-english.db")
        if (!dbFile.isFile) return out
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            db.rawQuery(
                "SELECT word, weight FROM english_words WHERE length(word) BETWEEN 2 AND 14 " +
                    "ORDER BY weight DESC LIMIT 12000", null
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0).lowercase(Locale.ROOT)
                    if (w.length >= 2 && w.all { it in 'a'..'z' }) out.add(Entry(w, c.getInt(1)))
                }
            }
        } catch (t: Throwable) {
            Log.w("MiniIME", "滑行词表读取失败", t)
        } finally {
            try { db?.close() } catch (_: Throwable) {}
        }
        return out
    }

    private fun keyNear(a: Char, b: Char): Boolean {
        if (a == b) return true
        val ia = a - 'a'; val ib = b - 'a'
        if (ia !in 0..25 || ib !in 0..25) return false
        return abs(row[ia] - row[ib]) <= 1 && abs(col[ia] - col[ib]) <= 1
    }

    /** 返回候选词（保持大小写友好：全部小写，由调用方按需首字母大写） */
    fun decode(trace: String): List<String> {
        val seq = trace.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        if (seq.length < 2 || words.isEmpty()) return emptyList()
        val first = seq[0]
        val last = seq[seq.length - 1]
        val scored = ArrayList<Pair<Double, String>>()
        for (e in words) {
            val w = e.word
            if (abs(w.length - seq.length) > 5) continue
            // 轨迹首尾键与词首尾一致（允许首/尾错位一个键）
            val firstOk = w[0] == first || (seq.length > 1 && w.length > 1 && keyNear(w[0], first))
            val lastOk = w[w.length - 1] == last || keyNear(w[w.length - 1], last)
            if (!firstOk && !lastOk) continue
            val lcs = lcs(seq, w)
            val cover = lcs.toDouble() / w.length.coerceAtLeast(1)
            if (cover < 0.45 && !w.startsWith(seq)) continue
            // 轨迹中对齐字符的键盘邻键比例
            val align = minOf(seq.length, w.length)
            var near = 0
            for (i in 0 until align) if (keyNear(seq[i], w[i])) near++
            val nearRatio = near.toDouble() / align.coerceAtLeast(1)
            val freq = ln(1.0 + e.weight) / logMax
            val lenScore = 1.0 - abs(w.length - seq.length).toDouble() / 6.0
            val score = cover * 0.50 + (if (firstOk) 0.12 else 0.0) + (if (lastOk) 0.12 else 0.0) +
                nearRatio * 0.10 + lenScore * 0.06 + freq * 0.10
            scored.add(score to w)
        }
        scored.sortByDescending { it.first }
        val out = ArrayList<String>(8)
        val seen = HashSet<String>()
        for (p in scored) {
            if (seen.add(p.second)) out.add(p.second)
            if (out.size >= 8) break
        }
        return out
    }

    private fun lcs(a: String, b: String): Int {
        val n = a.length; val m = b.length
        var prev = IntArray(m + 1); var cur = IntArray(m + 1)
        for (i in 1..n) {
            for (j in 1..m) {
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else maxOf(prev[j], cur[j - 1])
            }
            val tmp = prev; prev = cur; cur = tmp
            cur.fill(0)
        }
        return prev[m]
    }
}