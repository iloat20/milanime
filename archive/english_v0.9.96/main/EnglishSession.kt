package com.milaniem

import kotlin.math.abs
import kotlin.math.ln

/**
 * 轻量英文输入会话（纯 Kotlin，可 JVM 自测）：
 * - 高频 Top 12,000 词加载进内存按 word 排序支持前缀二分；Top12k 之外的全量长尾由
 *   [EnglishTailIndex]（mmap 紧凑只读索引）在需要时补足后备前缀候选，不加载进 Kotlin 堆；
 * - 候选 = 前缀补全 + Damerau-Levenshtein(含相邻换位) 距离 ≤2 纠错；
 * - 排序综合词频、用户历史词频与上一词搭配；最多返回 max 个候选（默认 8）。
 * 全部在本机内存运行，不联网、不写远端。
 */
class EnglishSession(
    entries: List<Entry> = emptyList(),
    userCounts: Map<String, Int> = emptyMap(),
    pairCounts: Map<String, Map<String, Int>> = emptyMap(),
    private val tail: EnglishTailIndex? = null,
) {
    data class Entry(val word: String, val weight: Long)

    private var words: Array<Entry> = emptyArray()
    private var byLen: Array<ArrayList<Entry>?> = arrayOfNulls(MAX_LEN + 3)
    private var valid: HashSet<String> = HashSet()
    private val user = HashMap<String, Int>()
    private val pairs = HashMap<String, HashMap<String, Int>>()
    private val cache = object : LinkedHashMap<String, List<String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean = size > 96
    }
    private val dpA = IntArray(MAX_LEN + 4)
    private val dpB = IntArray(MAX_LEN + 4)
    private val dpC = IntArray(MAX_LEN + 4)
    private var maxLogWeight = 1.0

    init {
        updateEntries(entries)
        for ((k, v) in userCounts.entries.sortedByDescending { it.value }.take(MAX_USER_WORDS)) {
            if (k.isNotEmpty() && v > 0) user[k.lowercase()] = v.coerceAtMost(50)
        }
        var pairKeys = 0
        for ((prev, nextMap) in pairCounts) {
            if (pairKeys >= MAX_PAIR_KEYS) break
            val p = prev.lowercase()
            if (p.isEmpty() || p.any { it !in 'a'..'z' }) continue
            val m = HashMap<String, Int>()
            for ((w, c) in nextMap.entries.sortedByDescending { it.value }) {
                val nw = w.lowercase()
                if (nw.isEmpty() || nw.any { it !in 'a'..'z' } || c <= 0) continue
                m[nw] = c.coerceAtMost(50)
                if (m.size >= MAX_NEXT_PER_PAIR) break
            }
            if (m.isNotEmpty()) { pairs[p] = m; pairKeys++ }
        }
    }

    val wordCount: Int get() = words.size

    fun updateEntries(entries: List<Entry>) {
        val seen = HashSet<String>(entries.size * 2)
        val cleaned = ArrayList<Entry>(entries.size)
        var maxW = 1L
        for (e in entries) {
            val w = e.word.lowercase()
            if (w.isEmpty() || w.length > MAX_LEN || w.any { it !in 'a'..'z' }) continue
            if (!seen.add(w)) continue
            val wt = e.weight.coerceAtLeast(1L)
            cleaned.add(Entry(w, wt))
            if (wt > maxW) maxW = wt
        }
        words = cleaned.sortedBy { it.word }.toTypedArray()
        val buckets: Array<ArrayList<Entry>?> = arrayOfNulls(MAX_LEN + 3)
        for (e in words) {
            val len = e.word.length
            (buckets[len] ?: ArrayList<Entry>().also { buckets[len] = it }).add(e)
        }
        byLen = buckets
        valid = HashSet<String>(cleaned.size * 2).apply { for (e in words) add(e.word) }
        maxLogWeight = ln(1.0 + maxW)
        cache.clear()
    }

    fun exportUserCounts(): Map<String, Int> = HashMap(user.entries.sortedByDescending { it.value }.take(MAX_USER_WORDS).associate { it.key to it.value })

    fun exportPairCounts(): Map<String, Map<String, Int>> {
        val out = HashMap<String, Map<String, Int>>()
        for ((k, v) in pairs.entries.sortedByDescending { e -> e.value.values.sum() }.take(MAX_PAIR_KEYS)) {
            out[k] = v.entries.sortedByDescending { it.value }.take(MAX_NEXT_PER_PAIR).associate { it.key to it.value }
        }
        return out
    }

    /** 记录用户选定/上屏的英文词：提升用户词频，并记录上一词→当前词搭配。 */
    fun learn(word: String, prevWord: String? = null) {
        val w = word.lowercase()
        if (w.isEmpty() || w.any { it !in 'a'..'z' }) return
        user[w] = ((user[w] ?: 0) + 1).coerceAtMost(50)
        while (user.size > MAX_USER_WORDS) {
            val victim = user.entries.filter { it.key != w }.minByOrNull { it.value }?.key ?: break
            user.remove(victim)
        }
        val p = prevWord?.lowercase().orEmpty()
        if (p.isNotEmpty() && p.all { it in 'a'..'z' }) {
            val m = pairs.getOrPut(p) { HashMap() }
            m[w] = ((m[w] ?: 0) + 1).coerceAtMost(50)
            while (m.size > MAX_NEXT_PER_PAIR) {
                val victim = m.keys.firstOrNull { it != w } ?: break
                m.remove(victim)
            }
            while (pairs.size > MAX_PAIR_KEYS) {
                val victim = pairs.keys.firstOrNull { it != p } ?: break
                pairs.remove(victim)
            }
        }
        cache.clear()
    }

    fun candidates(rawWord: String, prevWord: String? = null, max: Int = DEFAULT_MAX): List<String> {
        if ((words.isEmpty() && tail == null) || max <= 0) return emptyList()
        if (!EnglishInputPolicy.isCandidateToken(rawWord)) return emptyList()
        val q = rawWord.lowercase()
        val ctx = prevWord?.lowercase().orEmpty()
        val cacheKey = "$q|$ctx|$max"
        cache[cacheKey]?.let { return it }

        val scored = LinkedHashMap<String, Double>()
        // 1) 前缀补全：二分定位前缀范围，按词频/用户历史/上下文排序
        // 兜底常见单字母词 a / i（数据库 Top12k 快照不含单字母条），避免前缀把 a/i 误替换成 and/in 等
        val builtinExact = q == "a" || q == "i"
        val start = lowerBound(q)
        var exactFound = builtinExact
        var exactWeight = 0L
        var maxPrefixWeight = 0L
        if (builtinExact) scored[q] = 200.0
        var scanned = 0
        var i = start
        while (i < words.size && scanned < 2048) {
            val e = words[i]
            if (!e.word.startsWith(q)) break
            // 词频权重放大到 30 分制，让高频补全与纠错候选能在同一尺度比较（原 2 分制下任意低频前缀都压过纠错）
            val s = 100.0 + freqScore(e.weight) * 30.0 + boosts(e.word, ctx)
            scored[e.word] = s
            if (e.weight > maxPrefixWeight) maxPrefixWeight = e.weight
            if (e.word == q) { exactFound = true; exactWeight = e.weight }
            scanned++
            i++
        }

        // 2) 纠错：Damerau-Levenshtein ≤2（相邻换位算 1 次编辑），只在非合法词且前缀召回很弱时补充
        // （正常前缀已有很多候选时跳过 O(n) 纠错扫描，降低逐键延迟并避免误纠正常输入）
        if (!exactFound && scored.size < 3 && q.length >= 3 && q.length <= MAX_LEN) {
            val qLen = q.length
            val corrections = ArrayList<Pair<Double, String>>()
            for (len in (qLen - MAX_EDIT).coerceAtLeast(1)..(qLen + MAX_EDIT).coerceAtMost(MAX_LEN)) {
                val list = byLen[len] ?: continue
                for (e in list) {
                    if (e.word == q) continue
                    val d = EnglishDistance.bounded(q, e.word, MAX_EDIT, dpA, dpB, dpC)
                    if (d > MAX_EDIT) continue
                    // 前缀很弱（<3 条）时给纠错候选小幅基础优先（+12），并按 11 分/编辑距离惩罚，确保 1 编辑纠错压过 2 编辑高频词
                    val s = 112.0 - d * 11.0 + freqScore(e.weight) * 30.0 + boosts(e.word, ctx)
                    corrections.add(s to e.word)
                }
            }
            corrections.sortWith(compareByDescending<Pair<Double, String>> { it.first }.thenBy { it.second })
            var take = 0
            for ((s, w) in corrections) {
                if (take >= MAX_CORRECTIONS) break
                if (!scored.containsKey(w)) {
                    scored[w] = s
                    take++
                }
            }
        }

        val ranked = scored.entries.sortedWith(
            compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }
        ).map { it.key }.take(max)
        // 输入串本身已是合法词且词频不低于最高频补全的 25% 时，保证它排第一（空格保持原文；用户可再点其它候选补全）。
        // 低频精确词（如 goo/comp/int 这类缩写或罕用词）不再压过高频常用补全（good/company/into），交给统一词频排序。
        // v0.9.96：长尾词始终只作为后备，不参与精确词置顶（否则全量词典里的 definately 等常见错拼变体会
        // 顶掉 definately→definitely 纠错）；Top12k 精确词仍沿用原有 exactCompetitive 规则。
        val exactCompetitive = builtinExact || (exactFound && exactWeight * 4L >= maxPrefixWeight.coerceAtLeast(1L))
        val baseResult = if (exactCompetitive && ranked.firstOrNull() != q) listOf(q) + ranked.filter { it != q }.take(max - 1) else ranked
        // v0.9.96：Top12k + 纠错排完后若仍有空位，再用 mmap 长尾索引补后备前缀候选。
        // 只在“已有结果不足 max”时按匹配补足；绝不插入高频/纠错候选之前，
        // 因此不会压过 Top12k 高频词或破坏 teh→the 等纠错；长尾词不在堆里常驻。
        val result: List<String> = if (tail == null || q.length < 3) {
            baseResult
        } else {
            // v0.9.96：Top12k 结果不足 max 时全部补足；已满时仅在尾部保留最多 3 个后备位给长尾词，
            // 绝不改动 Top5 与正常候选相对顺序（高频词/纠错仍优先），让 andro→android 等长尾也可见。
            val reserve = if (baseResult.size >= max) minOf(3, max - 1).coerceAtLeast(0) else 0
            val extra = tail.prefixMatches(q, 16)
            if (extra.isEmpty()) baseResult else {
                val keepBase = (max - reserve).coerceAtLeast(1)
                val out = ArrayList<String>(max)
                for (w in baseResult) {
                    if (out.size >= keepBase || out.size >= max) break
                    out.add(w)
                }
                for (m in extra) {
                    if (out.size >= max) break
                    if (!scored.containsKey(m.word) && !out.contains(m.word)) out.add(m.word)
                }
                // 若长尾没有带来新词，恢复完整 baseResult（不因预留位丢失正常候选）
                if (out.size < max && baseResult.size > out.size) {
                    for (w in baseResult) {
                        if (out.size >= max) break
                        if (!out.contains(w)) out.add(w)
                    }
                }
                out
            }
        }
        cache[cacheKey] = result
        return result
    }

    /** 空格提交用：返回排好序的首选（与候选栏第一项一致）。 */
    fun bestCandidate(rawWord: String, prevWord: String? = null): String? =
        candidates(rawWord, prevWord, 1).firstOrNull()

    private fun boosts(word: String, ctx: String): Double {
        var b = 0.0
        val u = user[word] ?: 0
        if (u > 0) b += 4.0 + ln(1.0 + u) * 2.5
        if (ctx.isNotEmpty()) {
            val p = pairs[ctx]?.get(word) ?: 0
            if (p > 0) b += 3.0 + ln(1.0 + p) * 2.0
        }
        return b
    }

    private fun freqScore(weight: Long): Double = ln(1.0 + weight.coerceAtLeast(1L)) / maxLogWeight

    private fun lowerBound(key: String): Int {
        var lo = 0
        var hi = words.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (words[mid].word < key) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        const val DEFAULT_MAX = 8
        const val MAX_LEN = 24
        const val MAX_EDIT = 2
        const val MAX_CORRECTIONS = 16
        const val MAX_USER_WORDS = 200
        const val MAX_PAIR_KEYS = 128
        const val MAX_NEXT_PER_PAIR = 64
    }
}

/** Damerau-Levenshtein（最优字符串对齐）有界距离，支持相邻换位；调用方复用三行缓冲，热路径零分配。 */
object EnglishDistance {
    fun bounded(a: String, b: String, maxDist: Int, p2: IntArray, p1: IntArray, cur: IntArray): Int {
        val n = a.length
        val m = b.length
        if (abs(n - m) > maxDist) return maxDist + 1
        for (j in 0..m) p1[j] = j
        var prev2 = p2
        var prev1 = p1
        var row = cur
        for (i in 1..n) {
            row[0] = i
            val ca = a[i - 1]
            for (j in 1..m) {
                val cost = if (ca == b[j - 1]) 0 else 1
                var v = minOf(prev1[j] + 1, row[j - 1] + 1, prev1[j - 1] + cost)
                if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == b[j - 1]) {
                    val trans = prev2[j - 2] + 1
                    if (trans < v) v = trans
                }
                row[j] = v
            }
            val tmp = prev2
            prev2 = prev1
            prev1 = row
            row = tmp
        }
        return prev1[m]
    }

    fun distance(a: String, b: String, maxDist: Int = 4): Int {
        val size = maxOf(a.length, b.length) + 2
        return bounded(a, b, maxDist, IntArray(size), IntArray(size), IntArray(size))
    }
}
