//! 万象式错音/错字提示表（v0.9.154）。
//!
//! 设计参考 rime_wanxiang 的 `dicts/cuoyin.dict.yaml`（CC BY 4.0）：用用户容易打错的
//! 无调拼音码召回正确词，并在候选栏给出正确读音/写法提示。米兰键盘只输入无调拼音，
//! 因此这里按「去空格去调字母码」建静态索引：命中错误码时把目标词提到候选首位并显示提示。
//! 数据条目整理自 rime_wanxiang，详见 THIRD_PARTY_NOTICES/wanxiang-cuoyin-NOTICE.md。

pub struct CuoyinEntry {
    pub code: &'static str,
    pub word: &'static str,
    pub hint: &'static str,
}

pub static ENTRIES: &[CuoyinEntry] = &[
    CuoyinEntry { code: "zhumulangma", word: "株木琅玛", hint: "有声" },
    CuoyinEntry { code: "qinheyikan", word: "衾何以堪", hint: "小说" },
    CuoyinEntry { code: "momingqimiao", word: "墨明棋妙", hint: "乐队" },
    CuoyinEntry { code: "yalishanda", word: "压力山大", hint: "网络语" },
    CuoyinEntry { code: "yalishanda", word: "鸭梨山大", hint: "网络语" },
    CuoyinEntry { code: "mamalailai", word: "麻麻赖赖", hint: "网络语" },
    CuoyinEntry { code: "juedaishuangjiao", word: "绝代双椒", hint: "网络语" },
    CuoyinEntry { code: "huirenbujuan", word: "毁人不倦", hint: "歌曲名" },
    CuoyinEntry { code: "fojiaoshengdi", word: "佛教胜地", hint: "佛教(圣)地" },
    CuoyinEntry { code: "shanshanlaichi", word: "杉杉来吃", hint: "书名" },
    CuoyinEntry { code: "shihuashishuo", word: "食话食说", hint: "节目" },
    CuoyinEntry { code: "linglingzongzong", word: "零零总总", hint: "林林总总" },
    CuoyinEntry { code: "qirubilu", word: "弃如敝履", hint: "弃如敝屣(xǐ)" },
    CuoyinEntry { code: "maopeifang", word: "毛坯房", hint: "毛坯(pī)房" },
    CuoyinEntry { code: "buzhaohenji", word: "不着痕迹", hint: "不着(zhuó)痕迹" },
    CuoyinEntry { code: "jinchengsuozhi", word: "精诚所至", hint: "(jīng)非金" },
    CuoyinEntry { code: "bisai", word: "鼻塞", hint: "鼻塞(sè)" },
    CuoyinEntry { code: "gengmi", word: "粳米", hint: "粳(jīng)米" },
    CuoyinEntry { code: "shanmi", word: "籼米", hint: "籼(xiān)米" },
    CuoyinEntry { code: "liangzhuang", word: "靓妆", hint: "靓(jìng)妆" },
    CuoyinEntry { code: "qinglun", word: "腈纶", hint: "腈(jīng)纶" },
    CuoyinEntry { code: "biaoyong", word: "骠勇", hint: "骠(piào)勇" },
    CuoyinEntry { code: "biaohan", word: "剽悍", hint: "剽(piāo)悍" },
    CuoyinEntry { code: "shaoka", word: "哨卡", hint: "哨卡(qiǎ)" },
    CuoyinEntry { code: "judu", word: "句读", hint: "句读(dòu)" },
    CuoyinEntry { code: "tengman", word: "藤蔓", hint: "藤蔓(wàn)" },
    CuoyinEntry { code: "zhire", word: "炽热", hint: "炽(chì)热" },
    CuoyinEntry { code: "milu", word: "秘鲁", hint: "秘(bì)鲁" },
    CuoyinEntry { code: "benlin", word: "贲临", hint: "贲(bì)临" },
    CuoyinEntry { code: "pingxi", word: "屏息", hint: "屏(bǐng)息" },
    CuoyinEntry { code: "caidu", word: "猜度", hint: "猜度(duó)" },
    CuoyinEntry { code: "siye", word: "肄业", hint: "肄(yì)业" },
    CuoyinEntry { code: "zhichu", word: "踟蹰", hint: "踟(chí)蹰" },
    CuoyinEntry { code: "tonghe", word: "恫吓", hint: "恫(dòng)吓" },
    CuoyinEntry { code: "fenjue", word: "分袂", hint: "分袂(mèi)" },
    CuoyinEntry { code: "hali", word: "蛤蜊", hint: "蛤(gé)蜊" },
    CuoyinEntry { code: "huishuo", word: "回溯", hint: "回溯(sù)" },
    CuoyinEntry { code: "xiaodui", word: "校对", hint: "校(jiào)对" },
    CuoyinEntry { code: "guilie", word: "龟裂", hint: "龟(jūn)裂" },
    CuoyinEntry { code: "yuchi", word: "龋齿", hint: "龋(qǔ)齿" },
    CuoyinEntry { code: "yunxi", word: "吮吸", hint: "吮(shǔn)吸" },
    CuoyinEntry { code: "tuoyin", word: "拓印", hint: "拓(tà)印" },
    CuoyinEntry { code: "doushi", word: "豆豉", hint: "豆豉(chǐ)" },
    CuoyinEntry { code: "chicha", word: "叱咤", hint: "叱咤(zhà)" },
    CuoyinEntry { code: "weitan", word: "喟叹", hint: "喟(kuì)叹" },
    CuoyinEntry { code: "niumang", word: "牛虻", hint: "牛虻(méng)" },
    CuoyinEntry { code: "muran", word: "蓦然", hint: "蓦(mò)然" },
    CuoyinEntry { code: "yinhong", word: "殷红", hint: "殷(yān)红" },
    CuoyinEntry { code: "jianyan", word: "箴言", hint: "箴(zhēn)言" },
    CuoyinEntry { code: "zashe", word: "咋舌", hint: "咋(zé)舌" },
    CuoyinEntry { code: "hunyao", word: "混淆", hint: "混淆(xiáo)" },
    CuoyinEntry { code: "xinxinxuezi", word: "莘莘学子", hint: "莘(shēn)莘学子" },
    CuoyinEntry { code: "guaguazhuidi", word: "呱呱坠地", hint: "呱(gū)呱坠地" },
    CuoyinEntry { code: "bowenqiangshi", word: "博闻强识", hint: "博闻强识(zhì)" },
    CuoyinEntry { code: "yibaoshihan", word: "一曝十寒", hint: "一曝(pù)十寒" },
    CuoyinEntry { code: "liushuizongzong", word: "流水淙淙", hint: "流水淙(cóng)淙" },
    CuoyinEntry { code: "gezhiwo", word: "胳肢窝", hint: "胳(gā)肢窝" },
    CuoyinEntry { code: "kakou", word: "卡扣", hint: "qiǎ kòu" },
    CuoyinEntry { code: "kaca", word: "咔嚓", hint: "咔嚓(chā)" },
    CuoyinEntry { code: "weizeng", word: "味噌", hint: "cēng" },
    CuoyinEntry { code: "weizengtang", word: "味噌汤", hint: "味噌(cēng)汤" },
    CuoyinEntry { code: "taichajing", word: "太差劲", hint: "jìn" },
    CuoyinEntry { code: "wenzouzou", word: "文绉绉", hint: "zhōu" },
    CuoyinEntry { code: "dazhalan", word: "大栅栏", hint: "dà shí làn" },
    CuoyinEntry { code: "niantie", word: "粘贴", hint: "粘(zhān)贴" },
    CuoyinEntry { code: "puguang", word: "曝光", hint: "曝(bào)光" },
    CuoyinEntry { code: "dongyangdao", word: "东庠岛", hint: "东庠(xiáng)岛" },
    CuoyinEntry { code: "shiping", word: "视频", hint: "视频(pín)" },
    CuoyinEntry { code: "paofuchan", word: "剖腹产", hint: "剖(pōu)腹产" },
    CuoyinEntry { code: "zusai", word: "阻塞", hint: "阻塞(sè)" },
    CuoyinEntry { code: "mozhua", word: "魔爪", hint: "zhǎo" },
    CuoyinEntry { code: "zhaoxiang", word: "着想", hint: "着(zhuó)想" },
    CuoyinEntry { code: "benkui", word: "崩溃", hint: "崩(bēng)溃" },
    CuoyinEntry { code: "jumang", word: "句芒", hint: "句(gōu)芒" },
    CuoyinEntry { code: "hongpei", word: "烘焙", hint: "hōng bèi" },
    CuoyinEntry { code: "xianmei", word: "谄媚", hint: "chǎn mèi" },
    CuoyinEntry { code: "zhaoluo", word: "着落", hint: "zhuó luò" },
    CuoyinEntry { code: "leicha", word: "胁差", hint: "xié chā" },
    CuoyinEntry { code: "gangjin", word: "刚劲", hint: "gāng jìng" },
    CuoyinEntry { code: "jingjing", word: "井陉", hint: "jǐng xíng" },
    CuoyinEntry { code: "huting", word: "猇亭", hint: "xiāo tíng" },
    CuoyinEntry { code: "hutingqu", word: "猇亭区", hint: "猇(xiāo)亭区" },
    CuoyinEntry { code: "shini", word: "屎溺", hint: "shǐ niào" },
    CuoyinEntry { code: "dongyang", word: "东庠", hint: "dōng xiáng" },
    CuoyinEntry { code: "luxian", word: "莒县", hint: "jǔ xiàn" },
    CuoyinEntry { code: "junxian", word: "浚县", hint: "xùn xiàn" },
    CuoyinEntry { code: "yecheng", word: "郯城", hint: "tán chéng" },
    CuoyinEntry { code: "lishui", word: "丽水", hint: "lí shuǐ" },
    CuoyinEntry { code: "huichun", word: "珲春", hint: "hún chūn" },
    CuoyinEntry { code: "yongzhi", word: "甪直", hint: "lù zhí" },
    CuoyinEntry { code: "wuku", word: "五厍", hint: "wú shè" },
    CuoyinEntry { code: "taizhou", word: "台州", hint: "tāi zhōu" },
    CuoyinEntry { code: "shanzhong", word: "膻中", hint: "膻(dàn)中" },
    CuoyinEntry { code: "yingchi", word: "渑池", hint: "miǎn chí" },
    CuoyinEntry { code: "shengchi", word: "渑池", hint: "miǎn chí" },
    CuoyinEntry { code: "qianshan", word: "铅山", hint: "yán shān" },
    CuoyinEntry { code: "qianshanxian", word: "铅山县", hint: "铅(yán)山县" },
    CuoyinEntry { code: "annai", word: "按耐", hint: "按捺(nà)" },
    CuoyinEntry { code: "bengjie", word: "甭介", hint: "甭价(jie)" },
    CuoyinEntry { code: "biejie", word: "别介", hint: "别价(jie)" },
    CuoyinEntry { code: "binlang", word: "槟榔", hint: "bīng láng" },
    CuoyinEntry { code: "caozhi", word: "草薙", hint: "cǎo tì" },
    CuoyinEntry { code: "chanhe", word: "掺和", hint: "chān huo" },
    CuoyinEntry { code: "chengzhi", word: "称职", hint: "chèn zhí" },
    CuoyinEntry { code: "ciya", word: "龇牙", hint: "zī yá" },
    CuoyinEntry { code: "cizheya", word: "龇着牙", hint: "zī zhe yá" },
    CuoyinEntry { code: "ciyaliezui", word: "龇牙咧嘴", hint: "zī yá liě zuǐ" },
    CuoyinEntry { code: "couhuo", word: "凑活", hint: "凑合(he)" },
    CuoyinEntry { code: "daohang", word: "道行", hint: "dào héng" },
    CuoyinEntry { code: "geiyu", word: "给予", hint: "jǐ yǔ" },
    CuoyinEntry { code: "houpu", word: "厚朴", hint: "hòu pò" },
    CuoyinEntry { code: "hundun", word: "馄饨", hint: "hún tun" },
    CuoyinEntry { code: "jiaose", word: "角色", hint: "jué sè" },
    CuoyinEntry { code: "jiezha", word: "结扎", hint: "jié zā" },
    CuoyinEntry { code: "juhui", word: "钜惠", hint: "(巨)惠" },
    CuoyinEntry { code: "zhujiao", word: "主角", hint: "zhǔ jué" },
    CuoyinEntry { code: "nuzhujiao", word: "女主角", hint: "女主角(jué)" },
    CuoyinEntry { code: "maiyuan", word: "埋怨", hint: "mán yuàn" },
    CuoyinEntry { code: "moban", word: "模板", hint: "mú bǎn" },
    CuoyinEntry { code: "moju", word: "模具", hint: "mú jù" },
    CuoyinEntry { code: "moyang", word: "模样", hint: "mú yàng" },
    CuoyinEntry { code: "renmogouyang", word: "人模狗样", hint: "rén mú góu yàng" },
    CuoyinEntry { code: "yimoyiyang", word: "一模一样", hint: "yì mú yí yàng" },
    CuoyinEntry { code: "youmoyouyang", word: "有模有样", hint: "yǒu mú yǒu yàng" },
    CuoyinEntry { code: "zhuangmozuoyang", word: "装模作样", hint: "zhuāng mú zuò yàng" },
    CuoyinEntry { code: "muna", word: "木讷", hint: "mù nè" },
    CuoyinEntry { code: "nongtang", word: "弄堂", hint: "lòng táng" },
    CuoyinEntry { code: "nuanhe", word: "暖和", hint: "nuǎn huo" },
    CuoyinEntry { code: "nuoda", word: "偌大", hint: "偌(ruò)大" },
    CuoyinEntry { code: "qiangjin", word: "强劲", hint: "qiáng jìng" },
    CuoyinEntry { code: "shuifu", word: "说服", hint: "shuō fú" },
    CuoyinEntry { code: "side", word: "似的", hint: "似(shì)的" },
    CuoyinEntry { code: "tiaohuan", word: "调换", hint: "diào huàn" },
    CuoyinEntry { code: "tongti", word: "胴体", hint: "dòng tǐ" },
    CuoyinEntry { code: "xunma", word: "荨麻", hint: "qián má" },
    CuoyinEntry { code: "qianmazhen", word: "荨麻疹", hint: "xún má zhěn" },
    CuoyinEntry { code: "haozhou", word: "亳州", hint: "bó zhōu" },
    CuoyinEntry { code: "tianpingzuo", word: "天秤座", hint: "秤(chèng)" },
    CuoyinEntry { code: "garanerzhi", word: "戛然而止", hint: "戛(jiá)然而止" },
    CuoyinEntry { code: "ziyuanziai", word: "自怨自艾", hint: "自怨自艾(yì)" },
    CuoyinEntry { code: "hongdong", word: "洪洞", hint: "hóng tóng" },
    CuoyinEntry { code: "weixian", word: "蔚县", hint: "yù xiàn" },
    CuoyinEntry { code: "chengzhou", word: "嵊州", hint: "shèng zhōu" },
    CuoyinEntry { code: "zhisheng", word: "吱声", hint: "zī shēng" },
    CuoyinEntry { code: "bojing", word: "脖颈", hint: "bó gěng" },
    CuoyinEntry { code: "bojinger", word: "脖颈儿", hint: "脖颈(gěng)儿" },
    CuoyinEntry { code: "caozhijian", word: "草薙剑", hint: "草薙(tì)剑" },
    CuoyinEntry { code: "caozhijing", word: "草薙京", hint: "草薙(tì)京" },
    CuoyinEntry { code: "dawanma", word: "大宛马", hint: "大宛(yuān)马" },
    CuoyinEntry { code: "dulele", word: "独乐乐", hint: "dú yuè lè" },
    CuoyinEntry { code: "zhonglele", word: "众乐乐", hint: "zhòng yuè lè" },
    CuoyinEntry { code: "haishenwei", word: "海参崴", hint: "海参崴(wǎi)" },
    CuoyinEntry { code: "jiapingao", word: "贾平凹", hint: "贾平凹(wā)" },
    CuoyinEntry { code: "kabozi", word: "卡脖子", hint: "卡(qiǎ)脖子" },
    CuoyinEntry { code: "liuan", word: "六安", hint: "lù ān" },
    CuoyinEntry { code: "liuanshi", word: "六安市", hint: "lù ān shì" },
    CuoyinEntry { code: "liuanxian", word: "六安县", hint: "lù ān xiàn" },
    CuoyinEntry { code: "liuhequ", word: "六合区", hint: "lù hé qū" },
    CuoyinEntry { code: "anhuiliuan", word: "安徽六安", hint: "ān huī lù ān" },
    CuoyinEntry { code: "nanjingliuhe", word: "南京六合", hint: "nán jīng lù hé" },
    CuoyinEntry { code: "anhuiliuanshi", word: "安徽六安市", hint: "ān huī lù ān shì" },
    CuoyinEntry { code: "nanjingliuhequ", word: "南京六合区", hint: "nán jīng lù hé qū" },
    CuoyinEntry { code: "anhuishengliuanshi", word: "安徽省六安市", hint: "ān huī shěng lù ān shì" },
    CuoyinEntry { code: "nanjingshiliuhequ", word: "南京市六合区", hint: "nán jīng shì lù hé qū" },
    CuoyinEntry { code: "luoshifen", word: "螺蛳粉", hint: "螺蛳(sī)粉" },
    CuoyinEntry { code: "wentingjun", word: "温庭筠", hint: "温庭筠(yún)" },
    CuoyinEntry { code: "guanka", word: "关卡", hint: "guān qiǎ" },
    CuoyinEntry { code: "niupixian", word: "牛皮癣", hint: "(癣)xuǎn" },
    CuoyinEntry { code: "sanweizhenhuo", word: "三昧真火", hint: "三昧(mèi)真火" },
    CuoyinEntry { code: "youhuijuan", word: "优惠券", hint: "优惠券(quàn)" },
    CuoyinEntry { code: "meishizi", word: "没食子", hint: "没(mò)食子" },
    CuoyinEntry { code: "moxiezuo", word: "魔蝎座", hint: "摩羯(jié)座" },
    CuoyinEntry { code: "panyanghu", word: "鄱阳湖", hint: "pó yáng hú" },
    CuoyinEntry { code: "qikefu", word: "契科夫", hint: "契诃(hē)夫" },
    CuoyinEntry { code: "taixingshan", word: "太行山", hint: "太行(háng)山" },
    CuoyinEntry { code: "toupixue", word: "头皮屑", hint: "头皮屑(xiè)" },
    CuoyinEntry { code: "wanbolin", word: "万柏林", hint: "万柏(bǎi)林" },
    CuoyinEntry { code: "xuefolan", word: "雪佛兰", hint: "雪佛(fú)兰" },
    CuoyinEntry { code: "yalujiang", word: "鸭绿江", hint: "yā lù jiāng" },
    CuoyinEntry { code: "zhangbaizhi", word: "张柏芝", hint: "张柏(bó)芝" },
    CuoyinEntry { code: "amituofo", word: "阿弥陀佛", hint: "ē mí tuó fó" },
    CuoyinEntry { code: "namoamituofo", word: "南无阿弥陀佛", hint: "nā mó ē mí tuó fó" },
    CuoyinEntry { code: "nanwuamituofo", word: "南无阿弥陀佛", hint: "nā mó ē mí tuó fó" },
    CuoyinEntry { code: "nanwuemituofo", word: "南无阿弥陀佛", hint: "nā mó ē mí tuó fó" },
    CuoyinEntry { code: "annaibuzhu", word: "按耐不住", hint: "按捺(nà)不住" },
    CuoyinEntry { code: "dafubianbian", word: "大腹便便", hint: "dà fù pián pián" },
    CuoyinEntry { code: "jiesidili", word: "歇斯底里", hint: "xiē sī dǐ lǐ" },
    CuoyinEntry { code: "linengkangding", word: "力能扛鼎", hint: "lì néng gāng dǐng" },
    CuoyinEntry { code: "molingliangke", word: "模棱两可", hint: "mó léng liǎng kě" },
    CuoyinEntry { code: "xinkuantipang", word: "心宽体胖", hint: "心宽体胖(pán)" },
    CuoyinEntry { code: "xuyuweishe", word: "虚与委蛇", hint: "xū yǔ wēi yí" },
    CuoyinEntry { code: "xuemaifenzhang", word: "血脉偾张", hint: "血脉贲(bēn)张 | 血脉偾(fèn)张" },
    CuoyinEntry { code: "xuemaipenzhang", word: "血脉喷张", hint: "血脉贲(bēn)张 | 血脉偾(fèn)张" },
    CuoyinEntry { code: "yinjiujieke", word: "饮鸩解渴", hint: "饮鸩(zhèn)解渴" },
    CuoyinEntry { code: "yinjiuzhike", word: "饮鸩止渴", hint: "饮鸩(zhèn)止渴" },
    CuoyinEntry { code: "muranhuishou", word: "蓦然回首", hint: "蓦(mò)然回首" },
    CuoyinEntry { code: "shijiershang", word: "拾级而上", hint: "拾(shè)级而上" },
    // shuai 少打/错打韵尾 n：输入 shuai 时仍提示并补回「涮」(shuàn)。
    CuoyinEntry { code: "shuai", word: "涮", hint: "涮(shuàn)" },
];
/// 预编辑串规整成纯小写字母码（忽略分隔撇号；出现其他字符则放弃提示）。
pub fn normalize_code(preedit: &str) -> Option<String> {
    let mut out = String::with_capacity(preedit.len());
    for ch in preedit.chars() {
        if ch.is_ascii_alphabetic() {
            out.push(ch.to_ascii_lowercase());
        } else if ch == '\'' || ch == ' ' {
            continue;
        } else {
            return None;
        }
    }
    (!out.is_empty()).then_some(out)
}

fn normalize_into<'a>(preedit: &str, buf: &'a mut [u8; 48]) -> Option<&'a str> {
    let mut len = 0usize;
    for b in preedit.bytes() {
        match b {
            b'\'' | b' ' => continue,
            b'a'..=b'z' | b'A'..=b'Z' => {
                if len >= buf.len() {
                    return None;
                }
                buf[len] = b.to_ascii_lowercase();
                len += 1;
            }
            _ => return None,
        }
    }
    (len > 0).then(|| std::str::from_utf8(&buf[..len]).ok()).flatten()
}

fn index() -> &'static std::collections::HashMap<&'static str, Vec<&'static CuoyinEntry>> {
    static INDEX: std::sync::OnceLock<std::collections::HashMap<&'static str, Vec<&'static CuoyinEntry>>> =
        std::sync::OnceLock::new();
    INDEX.get_or_init(|| {
        let mut map: std::collections::HashMap<&'static str, Vec<&'static CuoyinEntry>> =
            std::collections::HashMap::with_capacity(ENTRIES.len());
        for entry in ENTRIES {
            map.entry(entry.code).or_default().push(entry);
        }
        map
    })
}

/// 当前预编辑码命中的全部错音条目（保持数据表同码顺序），按归一化码哈希索引，不再线性扫表。
fn lookup_entries(preedit: &str) -> &'static [&'static CuoyinEntry] {
    let mut buf = [0u8; 48];
    let Some(code) = normalize_into(preedit, &mut buf) else {
        return &[];
    };
    index().get(code).map(Vec::as_slice).unwrap_or(&[])
}

/// 当前预编辑码命中的全部错音条目（保持数据表顺序）。
pub fn entries_for(preedit: &str) -> impl Iterator<Item = &'static CuoyinEntry> {
    lookup_entries(preedit).iter().copied()
}

/// 取某候选词在当前预编辑码下的正音/正字提示。
pub fn hint_for(preedit: &str, word: &str) -> &'static str {
    if preedit.is_empty() || word.is_empty() {
        return "";
    }
    lookup_entries(preedit)
        .iter()
        .find(|e| e.word == word)
        .map(|e| e.hint)
        .unwrap_or("")
}

/// 错音提示置顶的权重门槛（v0.9.207：定点对数概率域，随 `log1p_milli_v1` 版本化）：
/// - 当前编码已有常见词库整词（raw 权重 > 300 ↔ q > 5707）时，只有目标词本身也是足够常见的候选
///   （概率不低于首位强候选的 15% ↔ 对数差不低于 -1897）才允许顶到首位，避免低频生僻错音词
///   盖过高频同音词；
/// - 编码本身没有常见词（q <= 5707）时，仍允许错音目标词召回并置顶。
const CUOYIN_LEADER_CLEAR_WEIGHT_Q: i64 = 5707;
const CUOYIN_TARGET_MIN_LEADER_LOG_DELTA_Q: i64 = -1897;

/// 根据当前强候选最高对数权重与错音目标词对数权重判断是否应把目标词置顶。
pub fn should_promote(leader_weight: i64, target_weight: i64) -> bool {
    if leader_weight <= CUOYIN_LEADER_CLEAR_WEIGHT_Q {
        return true;
    }
    if target_weight <= 0 {
        return false;
    }
    target_weight.saturating_sub(leader_weight) >= CUOYIN_TARGET_MIN_LEADER_LOG_DELTA_Q
}

/// 把命中的错音目标词移到候选首位；不在原候选表里的目标词直接插到首位（来源记为精确桶 0）。
/// 返回是否改动了候选列表。仅在组字态快照收尾阶段调用，后续不再走排序/分层。
pub fn promote_candidates(preedit: &str, candidates: &mut Vec<String>, sources: &mut Vec<u8>) -> bool {
    let matches = lookup_entries(preedit);
    if matches.is_empty() {
        return false;
    }
    let mut changed = false;
    for entry in matches.iter().rev() {
        if let Some(pos) = candidates.iter().position(|w| w == entry.word) {
            if pos != 0 {
                let word = candidates.remove(pos);
                candidates.insert(0, word);
                if pos < sources.len() {
                    let src = sources.remove(pos);
                    sources.insert(0, src);
                } else {
                    sources.insert(0, 0);
                }
                changed = true;
            }
        } else {
            candidates.insert(0, entry.word.to_string());
            sources.insert(0, 0);
            changed = true;
        }
    }
    changed
}

/// 权重门控未通过时仍保证错音目标词可被召回：不抢首位，只把缺失的目标词补到
/// 首位之后（第 2 位）；已经在候选池里的目标词保持原位置不动。
/// 这样「道行/浚县/秘鲁」等低频或生僻词不会盖过常用词，但用户仍能在候选中找到并选它。
pub fn offer_behind_leader(preedit: &str, candidates: &mut Vec<String>, sources: &mut Vec<u8>) -> bool {
    let matches = lookup_entries(preedit);
    if matches.is_empty() {
        return false;
    }
    let mut changed = false;
    for entry in matches.iter().rev() {
        if candidates.iter().any(|w| w == entry.word) {
            continue;
        }
        let pos = 1.min(candidates.len());
        candidates.insert(pos, entry.word.to_string());
        if pos <= sources.len() {
            sources.insert(pos, 0);
        } else {
            sources.push(0);
        }
        changed = true;
    }
    changed
}

/// 预编辑码是否命中了某条错音目标词（选择上屏时用于识别合成候选）。
pub fn is_target_word(preedit: &str, word: &str) -> bool {
    !hint_for(preedit, word).is_empty()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_codes_and_hints_wrong_reading_words() {
        assert_eq!(normalize_code("Tai'Zhou").as_deref(), Some("taizhou"));
        assert_eq!(hint_for("tai'zhou", "台州"), "tāi zhōu");
        assert_eq!(hint_for("moban", "模板"), "mú bǎn");
        assert_eq!(hint_for("dong'yang'dao", "东庠岛"), "东庠(xiáng)岛");
        assert_eq!(hint_for("muban", "模板"), "");
        assert_eq!(hint_for("shuai", "涮"), "涮(shuàn)");
    }

    #[test]
    fn weight_gate_blocks_rare_targets_over_common_homophones() {
        // 导航 25901 vs 道行 275：低频错音词不得顶掉常用词。
        let q = msime_engine::weight_codec::threshold;
        assert!(!should_promote(q(25901), q(275)));
        // 均线 42605 vs 浚县（不在词库/权重 0）：不得凭空置顶。
        assert!(!should_promote(q(42605), 0));
        // 卡口 1175 vs 卡扣 301（约 25.6%）：允许保留错音提示置顶。
        assert!(should_promote(q(1175), q(301)));
        // 没有常见强词的错码仍允许召回：dongyangdao 等。
        assert!(should_promote(q(269), 0));
        assert!(should_promote(0, 0));
    }

    #[test]
    fn gated_target_stays_reachable_behind_leader() {
        let mut c = vec!["鲜美".to_string(), "纤美".to_string()];
        let mut s = vec![0u8, 0];
        assert!(offer_behind_leader("xian'mei", &mut c, &mut s));
        assert_eq!(c[0], "鲜美");
        assert_eq!(c[1], "谄媚");
        // 已在候选表中时保持原位，不重复插入。
        let mut c2 = vec!["导航".to_string(), "道行".to_string()];
        let mut s2 = vec![0u8, 0];
        assert!(!offer_behind_leader("dao'hang", &mut c2, &mut s2));
        assert_eq!(c2, vec!["导航", "道行"]);
    }

    #[test]
    fn promotes_new_and_existing_candidates_to_front() {
        let mut c = vec!["木板".to_string(), "母版".to_string()];
        let mut s = vec![0u8, 0];
        assert!(promote_candidates("mo'ban", &mut c, &mut s));
        assert_eq!(c[0], "模板");
        assert_eq!(c.len(), 3);
        // 已在候选表中的词也移动到首位，来源同步搬运。
        let mut c2 = vec!["卡口".to_string(), "卡扣".to_string()];
        let mut s2 = vec![0u8, 9];
        assert!(promote_candidates("ka'kou", &mut c2, &mut s2));
        assert_eq!(c2[0], "卡扣");
        assert_eq!(s2[0], 9);
    }
}
