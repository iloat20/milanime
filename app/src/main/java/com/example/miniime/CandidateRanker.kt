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
        val raw: String = "",
        /** 原始串里是否有连续重复字母（如 nihaao / zhongguoo），折叠后若能切成合法拼音则记录音节数 */
        val duplicateCollapsed: Boolean = false,
        val collapsedSyllables: Int = 0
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

    /** 末尾英文词判定：至少 2 个字母、全小写且含元音，避免把随机辅音串当英文候选；
     * 同时排除「单个辅音 + 合法拼音」（如 nxiao），那是拼音串被误拆，不是英文单词。 */
    fun isEnglishLikeTail(s: String): Boolean {
        if (s.length < 2) return false
        var vowels = 0
        for (ch in s) {
            if (ch !in 'a'..'z') return false
            if (ch == 'a' || ch == 'e' || ch == 'i' || ch == 'o' || ch == 'u') vowels++
        }
        return vowels > 0
    }

    /** 识别末尾英文词：例如 wo'yao'meeting → prefix=woyao(2 音节), tail=meeting */
    fun englishTail(preedit: String): Tail? {
        val lower = preedit.lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        for (ch in lower) if (!(ch in 'a'..'z' || ch == '\'')) return null
        // 1) 引擎已按音节分段：只按最后一个分段判断英文词，绝不再把合法拼音重新拆成“前缀+伪英文尾”。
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
                    // 单音节最长 6 字母：分段内末段超过 6 字母，或不是合法拼音且像英文单词（≥3 字母含元音）
                    if (tailLen >= 3 && (tailLen > 6 || segmentCountRange(lower, tailStart, end) < 0)) {
                        val tail = lower.substring(tailStart, end)
                        val ps = segmentCountIgnoringApos(lower, 0, lastSep)
                        if (ps >= 2 && isEnglishLikeTail(tail)) {
                            return Tail(lower.substring(0, lastSep).replace("'", ""), tail, ps)
                        }
                    }
                }
            }
            return null
        }
        // 2) 未分段输入：整串本身就是合法完整拼音时（如 bianxiao），不拆英文尾词；
        // 只有整串拼不成拼音、且尾部是像英文单词的片段时才识别（woyaomeeting / woyaowifi）。
        val raw = lower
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
            val tail = raw.substring(tailStart)
            // 未分段输入里排除「单个辅音 + 合法拼音」（如 nxiao）：那是拼音串被误拆，不是英文单词
            val pinyinLookalike = tail.length in 3..7 && tail[0] !in "aeiou" &&
                segmentCountRange(tail, 1, tail.length) == 1
            if (!pinyinLookalike && isEnglishLikeTail(tail)) {
                val ps = segmentCountRange(raw, 0, tailStart)
                if (ps >= 2 && (ps < bestPs || (ps == bestPs && tailStart > bestStart))) {
                    bestPs = ps
                    bestStart = tailStart
                }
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
        // 连续重复字母笔误（nihaao / zhongguoo / nihaoa 之外的 nihaoo）：折叠后是合法拼音则用于纠错
        var hasDup = false
        for (i in 1 until raw.length) if (raw[i] == raw[i - 1]) { hasDup = true; break }
        var collapsedSyllables = 0
        if (hasDup) {
            val sb = StringBuilder(raw.length)
            var last = '\u0000'
            for (ch in raw) {
                if (ch != last) { sb.append(ch); last = ch }
            }
            val collapsed = sb.toString()
            val c = segmentCount(collapsed)
            if (c > 1) collapsedSyllables = c
        }
        return Plan(total, englishTail(lower), doubleTail, lower, raw, hasDup, collapsedSyllables)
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
        val duplicateTypoSyllables = if (plan.collapsedSyllables > 1) plan.collapsedSyllables else 0
        // 完整拼音的目标音节数：优先按无分隔字母串切分（ni'hao → nihao = 2），
        // 切分失败（如 o'o'y 含不完整音节 y）时退回预编辑分段数。
        val rawSyllables = if (raw.isNotEmpty()) segmentCount(raw) else 0
        val targetSyllables = when {
            rawSyllables > 0 -> rawSyllables
            plan.totalSyllables > 1 -> plan.totalSyllables
            else -> 0
        }

        // 热路径快速返回：中英混输尾词 / 英文完全匹配 / 重复尾字母 / 命中本机搭配 / 重复候选都不存在时，
        // 直接返回 null，不分配 ArrayList / BooleanArray / HashSet（绝大多数逐键刷新走这里）。
        if (!hasTail && exactAsciiIndex < 0 && !hasDoubleTail && duplicateTypoSyllables == 0) {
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
                if (!dup && !needsQualityPass(words, targetSyllables)) return null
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

        // 3) 重复字母笔误（zhongguoo → 中国、nihaao → 你好）：折叠重复字母后按音节数提升纯汉字纠错候选
        if (hasDoubleTail || duplicateTypoSyllables > 0) {
            val targetLen = when {
                duplicateTypoSyllables > 0 -> duplicateTypoSyllables
                else -> {
                    val corrected = if (raw.length > 1) raw.dropLast(1) else raw
                    val segmented = segmentCount(corrected)
                    if (segmented > 0) segmented else totalForTypo - 1
                }
            }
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

        // 5) 候选质量治理：完整拼音输入时优先词长与音节数一致的整词候选，
        //    隐藏明显错切的拼凑候选（如 ni'hao 的「你哈哦」、o'o'y 的「哦哦呀」）。
        val exactLen = targetSyllables
        val qualityManaged = exactLen >= 2 && !hasTail && exactAsciiIndex < 0 && !hasDoubleTail && duplicateTypoSyllables == 0
        if (qualityManaged) {
            // 5a) 精确长度候选：纯汉字且字数 == 音节数（排除感叹词口吃垃圾）
            var exactCount = 0
            for (i in 0 until n) {
                if (usedIdx[i]) continue
                val w = words[i]
                if (isPureHan(w) && w.length == exactLen && !isInterjectionSpam(w)) exactCount++
            }
            val drop = BooleanArray(n)
            // 5b) 超长纯汉字候选必须是某个精确候选的合法补全（前缀匹配且补全首字不与词尾重复，排除「你好好」）
            if (exactCount > 0) {
                for (i in 0 until n) {
                    if (usedIdx[i]) continue
                    val w = words[i]
                    if (!isPureHan(w) || w.length <= exactLen) continue
                    var plausible = false
                    for (j in 0 until n) {
                        if (usedIdx[j] || j == i) continue
                        val p = words[j]
                        if (!isPureHan(p) || p.length != exactLen || isInterjectionSpam(p)) continue
                        if (w.startsWith(p) && w[p.length] != p[p.length - 1]) {
                            plausible = true
                            break
                        }
                    }
                    if (!plausible) drop[i] = true
                }
            }
            // 5c) 感叹词口吃垃圾（3 字及以上且以「哦哦/嗯嗯…」开头）：有其他候选时隐藏
            var nonSpam = 0
            for (i in 0 until n) if (!usedIdx[i] && !drop[i] && !isInterjectionSpam(words[i])) nonSpam++
            if (nonSpam > 0) {
                for (i in 0 until n) {
                    if (!usedIdx[i] && !drop[i] && isInterjectionSpam(words[i])) drop[i] = true
                }
            }
            // 5d) 两趟稳定排列：精确长度整词优先，其余候选保持原顺序
            for (pass in 0 until 2) {
                for (i in 0 until n) {
                    if (usedIdx[i] || drop[i]) continue
                    val w = words[i]
                    val exact = isPureHan(w) && w.length == exactLen && !isInterjectionSpam(w)
                    if ((pass == 0) == exact) addExisting(i)
                }
            }
        } else {
            for (i in 0 until n) addExisting(i)
        }
        var identity = outWords.size == n
        if (identity) {
            for (i in 0 until n) {
                if (outIds[i] != engineIds[i] || outWords[i] != words[i]) { identity = false; break }
            }
        }
        if (identity) return null
        return Ranked(outWords, outIds.toIntArray())
    }

    private const val INTERJECTION_CHARS = "哦噢喔嗯呃啊呀哈嘿喂哎诶唉"

    /** 3 字及以上且以同一感叹词重复开头（如 哦哦呀/哦哦有/嗯嗯嗯）的候选，通常是 ngram 口吃垃圾。 */
    private fun isInterjectionSpam(w: String): Boolean {
        if (w.length < 3 || !isPureHan(w)) return false
        val c = w[0]
        return w[1] == c && INTERJECTION_CHARS.indexOf(c) >= 0
    }

    /** 热路径快速判断是否需要进入候选质量治理（完整拼音且存在词长 != 音节数的纯汉字候选或口吃垃圾）。 */
    private fun needsQualityPass(words: List<String>, exactLen: Int): Boolean {
        if (exactLen < 2) return false
        for (i in words.indices) {
            val w = words[i]
            if (isInterjectionSpam(w)) return true
            if (isPureHan(w) && w.length != exactLen) return true
        }
        return false
    }
}
