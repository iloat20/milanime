package com.milanime

import java.util.Locale

/**
 * 本地候选重排（纯 Kotlin，无网络、无额外依赖；v0.9.97 起精简约英文专项，只服务拼音核心）：
 * 1. 纯英文/拼音输入时把与输入完全一致的候选提到首位（如 AI）；
 * 2. 末尾重复字母笔误（zhongguoo / shijiee）时放行并优先提升去掉重复字母的汉字候选；
 * 3. 组字时结合本机学习到的上一词→下一词搭配，把可能接续的词提到前面。
 * display 下标到引擎候选下标的映射由 map 返回；不再合成英文尾词候选。
 */
object CandidateRanker {
    private const val SYLLABLES = "a ai an ang ao ba bai ban bang bao bei ben beng bi bian biang biao bie bin bing bo bu ca cai can cang cao ce cei cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou cu cuan cui cun cuo da dai dan dang dao de dei den deng di dia dian diao die ding diu dong dou du duan dui dun duo e ei en eng er fa fan fang fei fen feng fo fou fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei ken keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng li lia lian liang liao lie lin ling liu lo long lou lu luan lun luo lv lve ma mai man mang mao me mei men meng mi mian miao mie min ming miu mo mou mu na nai nan nang nao ne nei nen neng ni nian niang niao nie nin ning niu nong nou nu nuan nun nuo nv nve o ou pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun ran rang rao re ren reng ri rong rou ru ruan rui run ruo sa sai san sang sao se sen seng sha shai shan shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai tan tang tao te tei teng ti tian tiao tie ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wu xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo"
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

    data class Plan(
        val totalSyllables: Int,
        val doubleTail: Boolean,
        val lower: String = "",
        val raw: String = "",
        /** 原始串里是否有连续重复字母（如 nihaao / zhongguoo），折叠后若能切成合法拼音则记录音节数 */
        val duplicateCollapsed: Boolean = false,
        val collapsedSyllables: Int = 0
    )
    data class Ranked(val words: List<String>, val map: IntArray, val sources: IntArray? = null)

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

    fun plan(preedit: String): Plan {
        // 组字预编辑通常已是全小写；仅遇到大写字母时才走 Locale.lowercase，省掉每键一份 lower 串。
        var needsLower = false
        for (ch in preedit) {
            if (ch.isUpperCase()) { needsLower = true; break }
        }
        val lower = if (needsLower) preedit.lowercase(Locale.ROOT) else preedit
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
        return Plan(total, doubleTail, lower, raw, hasDup, collapsedSyllables)
    }

    /**
     * 组字态候选重排。words 与 engineIds 一一对应；返回 null 表示保持原顺序。
     */
    fun rerank(
        preedit: String,
        words: List<String>,
        engineIds: IntArray,
        predicted: List<String>,
        sources: IntArray? = null
    ): Ranked? = rerank(plan(preedit), preedit, words, engineIds, predicted, sources)

    /** 复用调用方已算好的 plan，避免候选过滤与重排各算一遍英文尾词/重复字母。 */
    fun rerank(
        plan: Plan,
        preedit: String,
        words: List<String>,
        engineIds: IntArray,
        predicted: List<String>,
        sources: IntArray? = null
    ): Ranked? {
        val n = words.size
        if (n == 0) return null
        val lower = if (plan.lower.isNotEmpty()) plan.lower else preedit.lowercase(Locale.ROOT)
        val raw = if (plan.raw.isNotEmpty()) plan.raw
            else if (lower.indexOf('\'') >= 0) lower.replace("'", "") else lower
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
        // 完整拼音的目标音节数：优先按无分隔字母串切分（ni'hao → nihao = 2），
        // 切分失败（如 o'o'y 含不完整音节 y）时退回预编辑分段数。
        val rawSyllables = if (raw.isNotEmpty()) segmentCount(raw) else 0
        // v0.9.95：声母简拼（如 h'l'l → raw=hll）末尾重复的只是相同声母字母，
        // 不能当成「多打一字母」笔误去把 2 字词顶到首位（会破坏 回来了 首选）；要求 raw 本身可切成合法音节。
        val hasDoubleTail = plan.doubleTail && totalForTypo > 1 && rawSyllables > 0
        val duplicateTypoSyllables = if (plan.collapsedSyllables > 1) plan.collapsedSyllables else 0
        // 无分隔 raw 无法切成合法音节（如 xiexe / nihkao）时不按预编辑分段数硬做词长治理：
        // 否则 xiexe 会被当成 3 音节把首位「谢谢」降到 3 字词之后；此时交给重复字母纠错/探针纠错/原顺序。
        val targetSyllables = when {
            rawSyllables > 0 -> rawSyllables
            raw.isNotEmpty() -> 0
            plan.totalSyllables > 1 -> plan.totalSyllables
            else -> 0
        }

        // 热路径快速返回：中英混输尾词 / 英文完全匹配 / 重复尾字母 / 命中本机搭配 / 重复候选都不存在时，
        // 直接返回 null，不分配 ArrayList / BooleanArray / HashSet（绝大多数逐键刷新走这里）。
        val src = sources?.takeIf { it.size == n }
        if (exactAsciiIndex < 0 && !hasDoubleTail && duplicateTypoSyllables == 0) {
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
                if (!dup && !needsQualityPass(words, targetSyllables, src)) {
                    // 来源隔离配额在快速路径也必须生效（检查并返回溢出重排）
                    if (src != null) {
                        // enforceQuota 只读 map；非空结果自带重排后的新 IntArray，无需每键 copyOf 整个映射。
                        val quota = CandidateSources.enforceQuota(words, engineIds, null, src)
                        if (quota != null) return Ranked(quota.words, quota.map ?: engineIds, quota.sources)
                    }
                    return null
                }
            }
        }

        val outWords = ArrayList<String>(n + 2)
        val outIds = ArrayList<Int>(n + 2)
        val outSrc = if (src != null) ArrayList<Int>(n + 2) else null
        val usedIdx = BooleanArray(n)
        val usedWords = HashSet<String>()
        var changed = false

        fun addExisting(i: Int) {
            if (usedIdx[i]) return
            usedIdx[i] = true
            val w = words[i]
            if (!usedWords.add(w)) { changed = true; return }
            outWords.add(w); outIds.add(engineIds[i])
            outSrc?.add(src?.get(i) ?: CandidateSources.EXACT)
        }
        // 1) 纯英文/拼音输入：与输入完全一致的英文候选提到首位（忽略大小写，保留候选原大小写）
        if (exactAsciiIndex >= 0) {
            if (exactAsciiIndex != 0) changed = true
            addExisting(exactAsciiIndex)
        }

        // 2) 重复字母笔误（zhongguoo → 中国、nihaao → 你好）：折叠重复字母后按音节数提升纯汉字纠错候选
        if (hasDoubleTail || duplicateTypoSyllables > 0) {
            val targetLen = when {
                duplicateTypoSyllables > 0 -> duplicateTypoSyllables
                else -> {
                    val corrected = if (raw.length > 1) raw.dropLast(1) else raw
                    val segmented = segmentCount(corrected)
                    if (segmented > 0) segmented else totalForTypo - 1
                }
            }
            // v0.9.127：重复尾字母优先取引擎纠错来源（如 shijiee→世界、wanshanghaoo→晚上好），
            // 不再被排序更靠前的模糊候选（四姐/网上好）抢走目标词长首槽。
            var pick = -1
            if (src != null) {
                for (i in 0 until n) {
                    val w = words[i]
                    if (isPureHan(w) && w.length == targetLen && src[i] == CandidateSources.CORRECTION) {
                        pick = i
                        break
                    }
                }
            }
            if (pick < 0) {
                for (i in 0 until n) {
                    val w = words[i]
                    if (isPureHan(w) && w.length == targetLen) {
                        pick = i
                        break
                    }
                }
            }
            if (pick >= 0) {
                if (pick != 0) changed = true
                addExisting(pick)
            }
        }

        // 3) 本机学习搭配：上一词之后常接的候选词提前
        if (predicted.isNotEmpty()) {
            for (p in predicted) {
                for (i in 0 until n) {
                    if (!usedIdx[i] && words[i] == p) { addExisting(i); break }
                }
            }
        }

        // 4) 候选质量治理：完整拼音输入时优先词长与音节数一致的整词候选，
        //    隐藏明显错切的拼凑候选（如 ni'hao 的「你哈哦」、o'o'y 的「哦哦呀」）。
        val exactLen = targetSyllables
        val qualityManaged = exactLen >= 1 && exactAsciiIndex < 0 && !hasDoubleTail && duplicateTypoSyllables == 0
        if (qualityManaged && exactLen == 1) {
            // 4s) 完整单音节：精确单字 > 模糊/其它单字 > 重切多字词。
            //     例如 liang 先给「两/量/良/亮/辆/凉/梁/粮」，再给模糊单字（年/连/念），
            //     最后才可能保留高频重切词（如 xian 的「西安」）；低频重切词由 Rust 词频阈值过滤。
            for (pass in 0 until 3) {
                for (i in 0 until n) {
                    if (usedIdx[i]) continue
                    val w = words[i]
                    val single = isPureHan(w) && w.length == 1 && !isInterjectionSpam(w)
                    val exact = single && (src?.get(i) ?: CandidateSources.EXACT) == CandidateSources.EXACT
                    val bucket = when {
                        exact -> 0
                        single -> 1
                        else -> 2
                    }
                    if (bucket == pass) addExisting(i)
                }
            }
        } else if (qualityManaged) {
            // 4a) 精确长度候选：纯汉字且字数 == 音节数（排除感叹词口吃垃圾）
            var exactCount = 0
            for (i in 0 until n) {
                if (usedIdx[i]) continue
                val w = words[i]
                if (isPureHan(w) && w.length == exactLen && !isInterjectionSpam(w)) exactCount++
            }
            val drop = BooleanArray(n)
            // 4b) 超长纯汉字候选必须是某个精确候选的合法补全（前缀匹配且补全首字不与词尾重复，排除「你好好」）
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
            // 4c) 感叹词口吃垃圾（3 字及以上且以「哦哦/嗯嗯…」开头）：有其他候选时隐藏
            var nonSpam = 0
            for (i in 0 until n) if (!usedIdx[i] && !drop[i] && !isInterjectionSpam(words[i])) nonSpam++
            if (nonSpam > 0) {
                for (i in 0 until n) {
                    if (!usedIdx[i] && !drop[i] && isInterjectionSpam(words[i])) drop[i] = true
                }
            }
            // 4d) 两趟稳定排列：精确长度整词优先，其余候选保持原顺序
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
        var outMap = outIds.toIntArray()
        var outWordsFinal: List<String> = outWords
        var outSourcesFinal: IntArray? = outSrc?.toIntArray()
        var quotaChanged = false
        if (src != null && outSourcesFinal != null) {
            val quota = CandidateSources.enforceQuota(outWordsFinal, outMap, null, outSourcesFinal)
            if (quota != null) {
                outWordsFinal = quota.words
                outMap = quota.map ?: outMap
                outSourcesFinal = quota.sources
                quotaChanged = true
            }
        }
        if (identity && !quotaChanged) return null
        return Ranked(outWordsFinal, outMap, outSourcesFinal)
    }

    private const val INTERJECTION_CHARS = "哦噢喔嗯呃啊呀哈嘿喂哎诶唉"

    /** 3 字及以上且以同一感叹词重复开头（如 哦哦呀/哦哦有/嗯嗯嗯）的候选，通常是 ngram 口吃垃圾。 */
    private fun isInterjectionSpam(w: String): Boolean {
        if (w.length < 3 || !isPureHan(w)) return false
        val c = w[0]
        return w[1] == c && INTERJECTION_CHARS.indexOf(c) >= 0
    }

    /** 热路径快速判断是否需要进入候选质量治理（完整拼音且存在词长 != 音节数的纯汉字候选、顺序倒置或口吃垃圾）。 */
    private fun needsQualityPass(words: List<String>, exactLen: Int, sources: IntArray?): Boolean {
        if (exactLen <= 0) return false
        if (exactLen == 1) {
            var seenNonExactSingle = false
            for (i in words.indices) {
                val w = words[i]
                if (isInterjectionSpam(w)) return true
                if (!isPureHan(w)) continue
                if (w.length != 1) return true
                val exact = (sources?.getOrNull(i) ?: CandidateSources.EXACT) == CandidateSources.EXACT
                if (exact) {
                    if (seenNonExactSingle) return true
                } else {
                    seenNonExactSingle = true
                }
            }
            return false
        }
        for (i in words.indices) {
            val w = words[i]
            if (isInterjectionSpam(w)) return true
            if (isPureHan(w) && w.length != exactLen) return true
        }
        return false
    }
}
