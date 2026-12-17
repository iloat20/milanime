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
 *
 * 性能与准确度打磨：
 * - 键盘邻键按真实 QWERTY 三行布局计算（旧实现用 index/10 近似，误判跨行/错列邻键）；
 * - LCS 复用两块固定行缓冲，热路径零分配；
 * - 只维护 Top-8 有序小数组，避免对数千个候选整体排序与装箱。
 */
class SwipeDecoder(context: Context) {
    private data class Entry(val word: String, val weight: Int)

    private val words: List<Entry> = load(context)
    private val logMax: Double = ln(1.0 + (words.maxOfOrNull { it.weight } ?: 1))
    private val row = IntArray(26)
    private val col = IntArray(26)

    init {
        val layout = arrayOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        for (r in layout.indices) {
            val line = layout[r]
            for (c in line.indices) {
                val idx = line[c] - 'a'
                row[idx] = r
                col[idx] = c
            }
        }
    }

    private fun load(context: Context): List<Entry> {
        val out = ArrayList<Entry>(12000)
        val dbFile = File(DictInstaller.targetDir(context), "msime-english.db")
        if (!dbFile.isFile) return out
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            val seen = HashSet<String>(16384)
            db.rawQuery(
                "SELECT word, weight FROM english_words WHERE length(word) BETWEEN 2 AND 14 " +
                    "ORDER BY weight DESC LIMIT 12000", null
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0).lowercase(Locale.ROOT)
                    if (w.length >= 2 && w.all { it in 'a'..'z' } && seen.add(w)) {
                        out.add(Entry(w, c.getInt(1)))
                    }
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
        val topScore = DoubleArray(MAX_RESULTS) { Double.NEGATIVE_INFINITY }
        val topWord = arrayOfNulls<String>(MAX_RESULTS)
        val seen = HashSet<String>(64)
        // 词长 2..14，DP 只需 15 列；复用行缓冲避免每个词分配 IntArray
        val prev = IntArray(20)
        val cur = IntArray(20)
        for (e in words) {
            val w = e.word
            if (abs(w.length - seq.length) > 5) continue
            // 轨迹首尾键与词首尾一致（允许首/尾错位一个键）
            val firstOk = w[0] == first || (seq.length > 1 && w.length > 1 && keyNear(w[0], first))
            val lastOk = w[w.length - 1] == last || keyNear(w[w.length - 1], last)
            if (!firstOk && !lastOk) continue
            if (!seen.add(w)) continue
            val lcs = lcs(seq, w, prev, cur)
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
            // 稳定 Top-8 插入：分数相同时保留词表中更靠前（词频更高）的词
            var pos = MAX_RESULTS
            for (i in 0 until MAX_RESULTS) {
                if (score > topScore[i]) { pos = i; break }
            }
            if (pos < MAX_RESULTS) {
                var j = MAX_RESULTS - 1
                while (j > pos) {
                    topScore[j] = topScore[j - 1]
                    topWord[j] = topWord[j - 1]
                    j--
                }
                topScore[pos] = score
                topWord[pos] = w
            }
        }
        val out = ArrayList<String>(MAX_RESULTS)
        for (w in topWord) if (w != null) out.add(w)
        return out
    }

    private fun lcs(a: String, b: String, bufA: IntArray, bufB: IntArray): Int {
        val m = b.length
        var prev = bufA
        var cur = bufB
        for (j in 0..m) prev[j] = 0
        for (i in 1..a.length) {
            cur[0] = 0
            val ca = a[i - 1]
            for (j in 1..m) {
                cur[j] = if (ca == b[j - 1]) prev[j - 1] + 1 else maxOf(prev[j], cur[j - 1])
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[m]
    }

    private companion object {
        const val MAX_RESULTS = 8
    }
}