package com.example.miniime

import java.util.Locale

/**
 * 本地候选重排与中英混输补全（纯 Kotlin，无网络、无额外依赖）：
 * 1. 纯英文输入时把与输入完全一致的英文候选提到首位（如 meeting / AI）；
 * 2. 中英混输时识别末尾英文词（例如 wo'yao'meeting 的 meeting），把「汉字候选 + 英文词」补到首位；
 * 3. 末尾重复字母笔误（zhongguoo / shijiee）时放行并优先提升去掉重复字母的汉字候选；
 * 4. 组字时结合本机学习到的上一词→下一词搭配，把可能接续的词提到前面。
 * display 下标到引擎候选下标的映射由 map 返回；合成候选 map=-1，由 localWordsByDisplay 直接上屏。
 */
object CandidateRanker {
    private const val SYLLABLES = "a ai an ang ao ba bai ban bang bao bei ben beng bi bian biang biao bie bin bing bo bu ca cai can cang cao ce cei cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou cu cuan cui cun cuo da dai dan dang dao de dei den deng di dia dian diao die ding diu dong dou du duan dui dun duo e ei en er fa fan fang fei fen feng fo fou fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei ken keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng li lia lian liang liao lie lin ling liu lo long lou lu luan lun luo lv lve ma mai man mang mao me mei men meng mi mian miao mie min ming miu mo mou mu na nai nan nang nao ne nei nen neng ni nian niang niao nie nin ning niu nong nu nuan nuo nv nve o ou pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun ran rang rao re ren reng ri rong rou ru ruan rui run ruo sa sai san sang sao se sen seng sha shai shan shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai tan tang tao te tei teng ti tian tiao tie ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wu xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo"
    /** 拼音音节前缀树（26 字母扁平数组）：音节匹配全程零 substring 分配 */
    private val SYL_NEXT: IntArray
    private val SYL_END: BooleanArray

    init {
        val words = SYLLABLES.split(' ')
        var maxNodes = 1 + words.sumOf { it.length }
        val next = IntArray(maxNodes * 26)
        val end = BooleanArray(maxNodes)
        var nodes = 1
        for (w in words) {
            var node = 0
            for (ch in w) {
                val idx = ch - 'a'
                var child = next[node * 26 + idx]
                if (child == 0) {
                    child = nodes++
                    next[node * 26 + idx] = child
                }
                node = child
            }
            end[node] = true
        }
        SYL_NEXT = next.copyOf(nodes * 26)
        SYL_END = end.copyOf(nodes)
    }

    data class Tail(val prefix: String, val tail: String, val prefixSyllables: Int)
    data class Plan(
        val totalSyllables: Int,
        val tail: Tail?,
        val doubleTail: Boolean,
        val lower: String = "",
        val raw: String = ""
    )
    data class Ranked(val words: List<String>, val map: IntArray)

    fun isPureHan(text: String): Boolean {
        if (text.isEmpty()) return false
        for (ch in text) if (ch !in '\u4e00'..'\u9fff') return false
        return true
    }

    /** 区间 [from, to) 内的最少拼音音节数；无法完整切分返回 -1（零 substring 分配） */
    private fun segmentCountRange(s: String, from: Int, to: Int): Int {
        val n = to - from
        if (n <= 0) return 0
        val inf = 99
        val dp = IntArray(n + 1) { inf }
        dp[0] = 0
        val next = SYL_NEXT
        val end = SYL_END
        var j = 0
        while (j < n) {
            val cur = dp[j]
            if (cur < inf && cur + 1 < inf) {
                var node = 0
                var k = j
                val limit = minOf(n, j + 6)
                while (k < limit) {
                    val ch = s[from + k]
                    if (ch !in 'a'..'z') break
                    node = next[node * 26 + (ch - 'a')]
                    if (node == 0) break
                    k++
                    if (end[node]) {
                        val v = cur + 1
                        if (v < dp[k]) dp[k] = v
                    }
                }
            }
            j++
        }
        return if (dp[n] >= inf) -1 else dp[n]
    }

    /** 忽略分隔符 `'` 统计 [from, to) 的拼音音节数（供前缀计算，避免拼接字符串） */
    private fun segmentCountIgnoringApos(s: String, from: Int, to: Int): Int {
        val n = to - from
        if (n <= 0) return 0
        val inf = 99
        val dp = IntArray(n + 1) { inf }
        dp[0] = 0
        val next = SYL_NEXT
        val end = SYL_END
        var j = 0
        while (j < n) {
            val ch0 = s[from + j]
            if (ch0 == '\'') {
                val cur = dp[j]
                if (cur < dp[j + 1]) dp[j + 1] = cur
                j++
                continue
            }
            val cur = dp[j]
            if (cur < inf) {
                var node = 0
                var k = j
                val limit = minOf(n, j + 6)
                while (k < limit) {
                    val ch = s[from + k]
                    if (ch !in 'a'..'z') break
                    node = next[node * 26 + (ch - 'a')]
                    if (node == 0) break
                    k++
                    if (end[node]) {
                        val v = cur + 1
                        if (v < dp[k]) dp[k] = v
                    }
                }
            }
            j++
        }
        return if (dp[n] >= inf) -1 else dp[n]
    }

    /** 最少拼音音节数；无法完整切分为合法音节时返回 -1 */
    fun segmentCount(s: String): Int = segmentCountRange(s, 0, s.length)

    private fun letterCount(s: String): Int {
        var c = 0
        for (ch in s) if (ch in 'a'..'z') c++
        return c
    }

    /** 识别末尾英文词：例如 wo'yao'meeting → prefix=woyao(2 音节), tail=meeting */
    fun englishTail(preedit: String): Tail? {
        val lower = preedit.lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        for (ch in lower) if (!(ch in 'a'..'z' || ch == '\'')) return null
        // 1) 引擎已按音节分段：最后一段本身不能完整切分为拼音，且前面至少 2 个音节
        if (lower.contains('\'')) {
            var end = lower.length
            while (end > 0 && lower[end - 1] == '\'') end--
            if (end > 0) {
                var lastSep = -1
                var i = end - 1
                while (i >= 0) {
                    if (lower[i] == '\'') { lastSep = i; break }
                    i--
                }
                if (lastSep >= 0) {
                    val tailStart = lastSep + 1
                    val tailLen = end - tailStart
                    // 单个拼音音节最长 6 个字母（zhuang/shuang）：分段预编辑里末段超过 6 个字母必为英文词
                    if (tailLen >= 2 && (tailLen > 6 || segmentCountRange(lower, tailStart, end) < 0)) {
                        val ps = segmentCountIgnoringApos(lower, 0, lastSep)
                        if (ps >= 2) {
                            return Tail(
                                lower.substring(0, lastSep).replace("'", ""),
                                lower.substring(tailStart, end),
                                ps
                            )
                        }
                    }
                }
            }
        }
        // 2) 原始未分段输入：从尾部枚举切分点，前缀必须能完整切成至少 2 个拼音音节。
        // 选择前缀音节数最少的切分（避免把英文词前缀字母误并进拼音，如 woyaomeeti+ng），
        // 同音节数时优先更长的前缀（如 woyao+meeting 优于 woya+omeeting）。
        val raw = if (lower.indexOf('\'') >= 0) lower.replace("'", "") else lower
        if (raw.length < 4) return null
        val maxTail = minOf(12, raw.length - 2)
        var bestPs = 99
        var bestStart = -1
        var tl = 2
        while (tl <= maxTail) {
            val tailStart = raw.length - tl
            if (tl <= 6 && segmentCountRange(raw, tailStart, raw.length) >= 0) {
                tl++
                continue
            }
            val ps = segmentCountRange(raw, 0, tailStart)
            if (ps >= 2 && (ps < bestPs || (ps == bestPs && tailStart > bestStart))) {
                bestPs = ps
                bestStart = tailStart
            }
            tl++
        }
        if (bestStart > 0) {
            return Tail(raw.substring(0, bestStart), raw.substring(bestStart), bestPs)
        }
        return null
    }

    fun plan(preedit: String): Plan {
        val lower = preedit.lowercase(Locale.ROOT)
        var count = 0
        var seg = 0
        var ok = true
        for (ch in lower) {
            when {
                ch == '\'' -> { if (seg > 0) count++; seg = 0 }
                ch in 'a'..'z' -> seg++
                else -> { ok = false; break }
            }
        }
        if (ok && seg > 0) count++
        var total = if (!ok) 0 else count
        if (total <= 1 && letterCount(lower) > 6) total = 0
        val raw = if (lower.indexOf('\'') >= 0) lower.replace("'", "") else lower
        val doubleTail = ok && raw.length >= 2 && raw[raw.length - 1] == raw[raw.length - 2]
        return Plan(total, englishTail(lower), doubleTail, lower, raw)
    }

    /**
     * 组字态候选重排。words 与 engineIds 一一对应；返回 null 表示保持原顺序。
     */
    fun rerank(
        preedit: String,
        words: List<String>,
        engineIds: IntArray,
        predicted: List<String>
    ): Ranked? = rerank(plan(preedit), preedit, words, engineIds, predicted)

    /** 复用调用方已算好的 plan，避免候选过滤与重排各算一遍英文尾词/重复字母。 */
    fun rerank(
        plan: Plan,
        preedit: String,
        words: List<String>,
        engineIds: IntArray,
        predicted: List<String>
    ): Ranked? {
        val n = words.size
        if (n == 0) return null
        val lower = if (plan.lower.isNotEmpty()) plan.lower else preedit.lowercase(Locale.ROOT)
        val raw = if (plan.raw.isNotEmpty()) plan.raw
            else if (lower.indexOf('\'') >= 0) lower.replace("'", "") else lower
        val tail = plan.tail
        val hasTail = tail != null && tail.tail.length >= 3

        // 纯英文输入：与输入完全一致的英文候选才值得重排；先做无分配探测
        var exactAsciiIndex = -1
        if (lower.isNotEmpty() && lower.all { it in 'a'..'z' } && raw.length >= 2) {
            for (i in 0 until n) {
                val w = words[i]
                if (w.isNotEmpty() && w.all { it in 'a'..'z' || it in 'A'..'Z' } &&
                    w.equals(raw, ignoreCase = true)) {
                    exactAsciiIndex = i
                    break
                }
            }
        }
        val totalForTypo = if (plan.doubleTail) {
            if (plan.totalSyllables > 0) plan.totalSyllables else segmentCount(raw)
        } else 0
        val hasDoubleTail = plan.doubleTail && totalForTypo > 1

        // 热路径快速返回：中英混输尾词 / 英文完全匹配 / 重复尾字母 / 命中本机搭配 / 重复候选都不存在时，
        // 直接返回 null，不分配 ArrayList / BooleanArray / HashSet（绝大多数逐键刷新走这里）。
        if (!hasTail && exactAsciiIndex < 0 && !hasDoubleTail) {
            var predHit = false
            if (predicted.isNotEmpty()) {
                outer@ for (p in predicted) {
                    for (w in words) if (w == p) { predHit = true; break@outer }
                }
            }
            if (!predHit) {
                // 仍要保留去重语义：发现重复候选时走完整重排路径（去重并返回映射）
                var dup = false
                dupCheck@ for (i in 1 until n) {
                    val w = words[i]
                    for (j in 0 until i) if (words[j] == w) { dup = true; break@dupCheck }
                }
                if (!dup) return null
            }
        }

        val outWords = ArrayList<String>(n + 2)
        val outIds = ArrayList<Int>(n + 2)
        val usedIdx = BooleanArray(n)
        val usedWords = HashSet<String>()
        var changed = false

        fun addExisting(i: Int) {
            if (usedIdx[i]) return
            usedIdx[i] = true
            val w = words[i]
            if (!usedWords.add(w)) { changed = true; return }
            outWords.add(w); outIds.add(engineIds[i])
        }
        fun addSynthetic(w: String) {
            if (w.isEmpty() || !usedWords.add(w)) return
            outWords.add(w); outIds.add(-1); changed = true
        }

        // 1) 中英混输：汉字候选 + 末尾英文词，置顶最多 2 条
        if (hasTail && tail != null) {
            var made = 0
            for (i in 0 until n) {
                val w = words[i]
                if (isPureHan(w) && w.length == tail.prefixSyllables) {
                    addSynthetic(w + tail.tail)
                    made++
                    if (made >= 2) break
                }
            }
        }

        // 2) 纯英文输入：与输入完全一致的英文候选提到首位（忽略大小写，保留候选原大小写）
        if (exactAsciiIndex >= 0) {
            if (exactAsciiIndex != 0) changed = true
            addExisting(exactAsciiIndex)
        }

        // 3) 末尾重复字母笔误（zhongguoo → 中国）：优先较短的纯汉字纠错候选
        if (hasDoubleTail) {
            // 末尾重复字母多为多打了一个键：先去掉一个末尾字母再按音节数推算目标汉字长度。
            // 旧实现用 totalForTypo-1，在带分隔符的 zhong'guoo（引擎给 2 段）上得到 1，
            // 永远匹配不到 2 字候选「中国」；未分隔输入的 segmentCount 会把多余字母算成一个音节。
            val corrected = if (raw.length > 1) raw.dropLast(1) else raw
            val segmented = segmentCount(corrected)
            val targetLen = if (segmented > 0) segmented else totalForTypo - 1
            for (i in 0 until n) {
                val w = words[i]
                if (isPureHan(w) && w.length == targetLen) {
                    if (i != 0) changed = true
                    addExisting(i)
                    break
                }
            }
        }

        // 4) 本机学习搭配：上一词之后常接的候选词提前
        if (predicted.isNotEmpty()) {
            for (p in predicted) {
                for (i in 0 until n) {
                    if (!usedIdx[i] && words[i] == p) { addExisting(i); break }
                }
            }
        }

        for (i in 0 until n) addExisting(i)
        if (!changed) {
            var identity = outWords.size == n
            if (identity) for (i in 0 until n) if (outIds[i] != engineIds[i]) { identity = false; break }
            if (identity) return null
        }
        return Ranked(outWords, outIds.toIntArray())
    }
}
