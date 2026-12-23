package com.milanime

/**
 * 纯拼音合法音节计数（零 substring 分配）。
 * 生产路径仅 [PinyinSeq2SeqCorrector] 用它判断字母串是否已是完整合法拼音；
 * 候选过滤/重排/纠错已全部迁入 Rust，不再在 Kotlin 侧保留第二套候选管线。
 */
object PinyinSegmenter {
    private const val SYLLABLES = "a ai an ang ao ba bai ban bang bao bei ben beng bi bian biang biao bie bin bing bo bu ca cai can cang cao ce cei cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou cu cuan cui cun cuo da dai dan dang dao de dei den deng di dia dian diao die ding diu dong dou du duan dui dun duo e ei en eng er fa fan fang fei fen feng fo fou fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei ken keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng li lia lian liang liao lie lin ling liu lo long lou lu luan lun luo lv lve ma mai man mang mao me mei men meng mi mian miao mie min ming miu mo mou mu na nai nan nang nao ne nei nen neng ni nian niang niao nie nin ning niu nong nou nu nuan nun nuo nv nve o ou pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun ran rang rao re ren reng ri rong rou ru ruan rui run ruo sa sai san sang sao se sen seng sha shai shan shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai tan tang tao te tei teng ti tian tiao tie ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wu xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo"

    /** 拼音音节前缀树（26 字母扁平数组） */
    private val SYL_NEXT: IntArray
    private val SYL_END: BooleanArray

    init {
        val words = SYLLABLES.split(' ')
        val maxNodes = 1 + words.sumOf { it.length }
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

    /** 最少拼音音节数；无法完整切分为合法音节时返回 -1 */
    fun segmentCount(s: String): Int {
        val n = s.length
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
                    val ch = s[k]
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
}
