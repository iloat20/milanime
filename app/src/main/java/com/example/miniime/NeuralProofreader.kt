package com.example.miniime

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max

/**
 * 端侧神经拼写校对（完全离线）：
 * 1. 用本机 SCOWL 英文词频表（filesDir/dict/msime-english.db）生成编辑距离 ≤2 的候选；
 * 2. 提取 10 维特征（编辑距离、首尾/前后缀、颠倒、键盘邻键、词频等）；
 * 3. 用随 APK 打包的 ONNX 小模型（assets/models/english_proofreader.onnx，10→16→1 MLP）打分；
 * 4. 只有最高分 ≥ 阈值且与输入不同才返回纠正词，模型缺失/异常时静默降级为 null。
 *
 * 不联网、不上传输入内容，词表与模型全部来自本机。
 */
class NeuralProofreader(private val context: Context) {
    companion object {
        private const val TAG = "MiniIME"
        private const val MODEL_ASSET = "models/english_proofreader.onnx"
        private const val MAX_WORDS = 12000
        private const val MIN_SCORE = 0.88f
        private const val MAX_EDIT = 2
        private const val QWERTY = "qwertyuiopasdfghjklzxcvbnm"
        private val ROW = IntArray(26) { (QWERTY.indexOf('a' + it) / 10) }
        private val COL = IntArray(26) { (QWERTY.indexOf('a' + it) % 10) }

        @Volatile private var instance: NeuralProofreader? = null

        fun get(context: Context): NeuralProofreader =
            instance ?: synchronized(this) {
                instance ?: NeuralProofreader(context.applicationContext).also { instance = it }
            }
    }

    private val env: OrtEnvironment? = try { OrtEnvironment.getEnvironment() } catch (t: Throwable) {
        Log.w(TAG, "ONNX 环境初始化失败，降级为无神经校对", t); null
    }
    private val session: OrtSession? = createSession()
    private val wordsByLen: Map<Int, List<WordEntry>> = loadWords()
    private val valid: HashSet<String> = HashSet<String>().apply {
        for (list in wordsByLen.values) for (w in list) add(w.word)
    }
    private val cache: MutableMap<String, String?> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String?>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?): Boolean = size > 128
        }
    )
    private val maxWeight = wordsByLen.values.flatten().maxOfOrNull { it.weight }?.coerceAtLeast(1) ?: 1
    private val logMaxWeight = ln(1.0 + maxWeight)

    private data class WordEntry(val word: String, val weight: Int)

    private fun createSession(): OrtSession? {
        val env = env ?: return null
        return try {
            val bytes = context.assets.open(MODEL_ASSET).use { it.readBytes() }
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            env.createSession(bytes, opts)
        } catch (t: Throwable) {
            Log.w(TAG, "加载端侧校对模型失败，静默降级", t)
            null
        }
    }

    private fun loadWords(): Map<Int, List<WordEntry>> {
        val out = HashMap<Int, MutableList<WordEntry>>()
        val dbFile = File(DictInstaller.targetDir(context), "msime-english.db")
        if (!dbFile.isFile) return out
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            db.rawQuery(
                "SELECT word, weight FROM english_words WHERE length(word) BETWEEN 3 AND 16 " +
                    "ORDER BY weight DESC LIMIT $MAX_WORDS", null
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0).lowercase(Locale.ROOT)
                    if (w.length < 3 || w.any { it !in 'a'..'z' }) continue
                    out.getOrPut(w.length) { ArrayList() }.add(WordEntry(w, c.getInt(1)))
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "读取本地英文词表失败", t)
        } finally {
            try { db?.close() } catch (_: Throwable) {}
        }
        return out
    }

    /** 返回高置信度纠正词；无需纠正/模型不可用/敏感场景由调用方决定是否调用 */
    fun suggest(raw: String): String? {
        if (session == null || wordsByLen.isEmpty()) return null
        val q = raw.lowercase(Locale.ROOT)
        if (q.length < 3 || q.length > 16 || q.any { it !in 'a'..'z' }) return null
        cache[q]?.let { return it }
        // 已是词表中的合法单词：不改写
        if (q in valid) {
            cache[q] = null
            return null
        }
        val candidates = ArrayList<Pair<Float, String>>()
        val qLen = q.length
        // 复用两块 DP 行缓冲（最长 16 字母 + 1），避免为每个词分配 2 个 IntArray；
        // 带提前退出与长度剪枝的编辑距离，把原来的 O(词数 × 编辑距离DP) 降到只保留距离 ≤2 的少量候选。
        val dpA = IntArray(20)
        val dpB = IntArray(20)
        for (len in (qLen - 2)..(qLen + 2)) {
            if (abs(qLen - len) > MAX_EDIT) continue
            val list = wordsByLen[len] ?: continue
            for (e in list) {
                if (e.word == q) continue
                val dist = editDistanceBounded(q, e.word, MAX_EDIT, dpA, dpB)
                if (dist > MAX_EDIT) continue
                val score = infer(features(q, e.word, e.weight, dist))
                if (score != null && score.isFinite()) candidates.add(score to e.word)
            }
        }
        candidates.sortByDescending { it.first }
        val best = candidates.firstOrNull()
        val ans = if (best != null && best.first >= MIN_SCORE) {
            // 最高分需明显领先，避免多候选接近时误改
            val second = candidates.getOrNull(1)?.first ?: 0f
            if (best.first - second >= 0.003f || candidates.size == 1) best.second else null
        } else null
        cache[q] = ans
        return ans
    }

    private fun infer(f: FloatArray): Float? {
        val env = env ?: return null
        val sess = session ?: return null
        return try {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(f), longArrayOf(1, 10)).use { tensor ->
                sess.run(mapOf("features" to tensor)).use { result ->
                    val any = result.get(0).value
                    when (any) {
                        is Array<*> -> ((any[0] as? FloatArray)?.get(0)) ?: 0f
                        is FloatArray -> any[0]
                        else -> 0f
                    }
                }
            }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 有界 Levenshtein 距离：长度差 > maxDist 直接剪枝；某一行最小值已 > maxDist 时提前退出；
     * 只复用调用方传入的两块行缓冲，热路径零分配。用于替代对每个词分配 IntArray 的旧实现。
     */
    private fun editDistanceBounded(
        a: String,
        b: String,
        maxDist: Int,
        bufA: IntArray,
        bufB: IntArray,
    ): Int {
        val n = a.length
        val m = b.length
        if (abs(n - m) > maxDist) return maxDist + 1
        var prev = bufA
        var cur = bufB
        for (j in 0..m) prev[j] = j
        for (i in 1..n) {
            cur[0] = i
            var rowMin = i
            val ca = a[i - 1]
            for (j in 1..m) {
                val cost = if (ca == b[j - 1]) 0 else 1
                val v = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                cur[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > maxDist) return maxDist + 1
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[m]
    }

    private fun keyNear(a: Char, b: Char): Boolean {
        if (a == b) return true
        val ia = a - 'a'; val ib = b - 'a'
        if (ia !in 0..25 || ib !in 0..25) return false
        return abs(ROW[ia] - ROW[ib]) <= 1 && abs(COL[ia] - COL[ib]) <= 1
    }

    /** 与 scripts/train_proofreader_onnx.py 的 feats() 严格一致；dist 由调用方预计算并传入，避免重复 DP。 */
    private fun features(q: String, c: String, weight: Int, dist: Int): FloatArray {
        val n = q.length; val m = c.length
        val mx = max(n, m).coerceAtLeast(1)
        var trans = 0
        for (i in 0 until (minOf(n, m) - 1)) if (q[i] == c[i + 1] && q[i + 1] == c[i]) trans++
        val qc = IntArray(26); val cc = IntArray(26)
        for (ch in q) if (ch in 'a'..'z') qc[ch - 'a']++
        for (ch in c) if (ch in 'a'..'z') cc[ch - 'a']++
        var overlap = 0
        for (i in 0 until 26) overlap += minOf(qc[i], cc[i])
        var cp = 0
        while (cp < n && cp < m && q[cp] == c[cp]) cp++
        var sp = 0
        while (sp < n && sp < m && q[n - 1 - sp] == c[m - 1 - sp]) sp++
        val aligned = minOf(n, m)
        var near = 0
        for (i in 0 until aligned) if (keyNear(q[i], c[i])) near++
        return floatArrayOf(
            dist.toFloat() / mx,
            if (q[0] == c[0]) 1f else 0f,
            if (q[n - 1] == c[m - 1]) 1f else 0f,
            abs(n - m).toFloat() / mx,
            trans.toFloat() / mx,
            overlap.toFloat() / mx,
            cp.toFloat() / mx,
            sp.toFloat() / mx,
            (ln(1.0 + weight) / logMaxWeight).toFloat(),
            near.toFloat() / aligned.coerceAtLeast(1)
        )
    }
}