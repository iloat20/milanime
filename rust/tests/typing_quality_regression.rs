//! v0.9.126 打字质量回归：常用短语/公司、大小写归一、10 组模糊音覆盖简拼/混合简拼（不做 k/g；v0.9.228 取消 n/l，v0.9.229 取消 f/h）。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-quality-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() { continue; }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".db") || name.ends_with(".qj") || name.ends_with(".bin") || name.ends_with(".safetensors") {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    (work, dict)
}

fn type_snapshot(text: &str) -> milanime::engine::UiSnapshot {
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in text.chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

fn assert_top(snap: &milanime::engine::UiSnapshot, word: &str, tag: &str) {
    assert!(snap.candidates.len() <= 40, "{tag}: 候选上限必须保持 40，实际 {}", snap.candidates.len());
    assert_eq!(
        snap.candidates.first().map(String::as_str),
        Some(word),
        "{tag}: 首选应为 {word}，实际前 8={:?}",
        snap.candidates.iter().take(8).collect::<Vec<_>>()
    );
}

#[test]
fn common_phrase_and_company_are_directly_typed() {
    let (work, dict) = setup_dict("lexicon");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    for input in ["buff", "bff", "bu'ff"] {
        let snap = type_snapshot(input);
        assert_top(&snap, "不丰富", input);
    }
    for input in ["shgf", "Shgf", "SHGF"] {
        let snap = type_snapshot(input);
        assert_top(&snap, "神火股份", input);
    }
    for input in ["shenhuogufen", "senhuogufen", "senhuogf", "shenhuogf"] {
        let snap = type_snapshot(input);
        assert_top(&snap, "神火股份", input);
    }
    // 全拼首选不回归
    let full = type_snapshot("bufengfu");
    assert_top(&full, "不丰富", "bufengfu");
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn ten_fuzzy_rules_cover_abbreviation_and_mixed_paths_without_kg() {
    let (work, dict) = setup_dict("fuzzy");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    // k/g 不做模糊：kai 不应召回 gai 声母的「该/改/盖」，gai 不应召回 kai 声母的「开/凯」
    let kai = type_snapshot("kai");
    assert!(
        !kai.candidates.iter().any(|w| w == "该" || w == "改" || w == "盖"),
        "kai 不得因 k/g 模糊召回 gai 声母候选: {:?}",
        kai.candidates.iter().take(12).collect::<Vec<_>>()
    );
    let gai = type_snapshot("gai");
    assert!(
        !gai.candidates.iter().any(|w| w == "开" || w == "凯"),
        "gai 不得因 k/g 模糊召回 kai 声母候选: {:?}",
        gai.candidates.iter().take(12).collect::<Vec<_>>()
    );
    // un/ong：输入 dun 可经模糊命中 dong 声母候选「东/动」
    let dun = type_snapshot("dun");
    assert!(
        dun.candidates.iter().take(40).any(|w| w == "东" || w == "动" || w == "懂"),
        "dun 应经 un/ong 模糊命中 dong 候选: {:?}",
        dun.candidates.iter().take(12).collect::<Vec<_>>()
    );
    // n/l 已取消：ne 不得召回 le 声母的「了」，ni 不得召回 li 声母的「里/理」
    let ne = type_snapshot("ne");
    assert!(
        !ne.candidates.iter().take(12).any(|w| w == "了"),
        "n/l 模糊音已取消，ne 不得召回「了」: {:?}",
        ne.candidates.iter().take(12).collect::<Vec<_>>()
    );
    let ni = type_snapshot("ni");
    assert!(
        !ni.candidates.iter().take(40).any(|w| w == "里" || w == "理"),
        "n/l 模糊音已取消，ni 不得召回 li 声母候选: {:?}",
        ni.candidates.iter().take(40).collect::<Vec<_>>()
    );
    // f/h 已取消：fang 不得召回 h 声母的「航/行」
    let fang = type_snapshot("fang");
    assert!(
        !fang.candidates.iter().take(40).any(|w| w == "航" || w == "行"),
        "f/h 模糊音已取消，fang 不得召回 h 声母候选: {:?}",
        fang.candidates.iter().take(40).collect::<Vec<_>>()
    );
    // 大小写归一：大写全拼/简拼不应影响候选
    let upper = type_snapshot("HLL");
    assert_eq!(upper.candidates.first().map(String::as_str), Some("回来了"));
    assert!(upper.candidates.len() <= 40);
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn single_syllable_rare_resegmented_words_are_dropped_but_common_kept() {
    let (work, dict) = setup_dict("single-syllable-resplit");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    let liang = type_snapshot("liang");
    for bad in ["里昂", "利昂", "李昂", "里昂市", "利昂内尔", "立昂技术"] {
        assert!(
            !liang.candidates.iter().any(|w| w == bad),
            "单音节 liang 不应再出现低频重切词 {bad}: {:?}",
            liang.candidates.iter().take(40).collect::<Vec<_>>()
        );
    }
    assert!(liang.candidates.iter().any(|w| w == "两"));
    assert!(liang.candidates.iter().any(|w| w == "量"));
    // 高频重切词保留给 Kotlin 排在单字之后：西安（xi'an）、提案（ti'an）
    let xian = type_snapshot("xian");
    assert!(
        xian.candidates.iter().any(|w| w == "西安"),
        "xian 应保留高频重切词 西安: {:?}",
        xian.candidates.iter().take(12).collect::<Vec<_>>()
    );
    let tian = type_snapshot("tian");
    assert!(
        tian.candidates.iter().any(|w| w == "提案"),
        "tian 应保留高频重切词 提案: {:?}",
        tian.candidates.iter().take(12).collect::<Vec<_>>()
    );
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn mixed_complete_syllable_plus_trailing_initial_keeps_common_completions_only() {
    let (work, dict) = setup_dict("mixed-trailing-initial");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // da'g：整音节 da + 末声母 g，应给「大概/大哥/打工…」并补足同音节二字节词（最多 24 个，按词频取），
    // 不得混入整串简拼召回的三音节错误词「档案馆/大阿哥/档案柜」，词库尾部超低频词仍被丢弃，并保留单字兜底。
    let dag = type_snapshot("dag");
    assert_eq!(dag.candidates.first().map(String::as_str), Some("大概"), "dag 首选应为 大概: {:?}", dag.candidates.iter().take(8).collect::<Vec<_>>());
    for top in ["大概", "大哥", "打工", "大纲"] {
        assert!(dag.candidates.iter().take(6).any(|w| w == top), "dag 前排应含 {top}: {:?}", dag.candidates.iter().take(8).collect::<Vec<_>>());
    }
    for bad in ["档案馆", "大阿哥", "档案柜", "打糕", "大官", "大瓜", "搭盖", "大观", "大罐", "打钩"] {
        assert!(!dag.candidates.iter().any(|w| w == bad), "dag 不应出现音节数不符/尾部候选 {bad}: {:?}", dag.candidates);
    }
    for good in ["大公", "打滚", "大锅", "大狗", "搭个"] {
        assert!(dag.candidates.iter().any(|w| w == good), "dag 二字节词配额应保留常用词 {good}: {:?}", dag.candidates);
    }
    let dag_two = dag.candidates.iter().filter(|w| w.chars().count() == 2).count();
    assert!((20..=24).contains(&dag_two), "dag 两字词数量应在配额内，实际 {dag_two}: {:?}", dag.candidates);
    assert!(dag.candidates.iter().any(|w| w == "打"), "dag 应保留首选单字兜底");

    // an'x：不得再出现「安宁县/埃内西」这类三音节整串简拼词，也不得混入 暗匣/鞍形/安溪/谙晓 等低频词。
    let anx = type_snapshot("anx");
    assert_eq!(anx.candidates.first().map(String::as_str), Some("安心"), "anx 首选应为 安心: {:?}", anx.candidates.iter().take(8).collect::<Vec<_>>());
    for top in ["安心", "按下", "按需", "安息", "安详"] {
        assert!(anx.candidates.iter().take(8).any(|w| w == top), "anx 前排应含 {top}: {:?}", anx.candidates.iter().take(8).collect::<Vec<_>>());
    }
    for bad in ["安宁县", "埃内西", "暗匣", "鞍形", "安溪", "岸西", "谙晓", "安姓", "岸线", "安歇"] {
        assert!(!anx.candidates.iter().any(|w| w == bad), "anx 不应出现音节数不符/尾部候选 {bad}: {:?}", anx.candidates);
    }
    let anx_two = anx.candidates.iter().filter(|w| w.chars().count() == 2).count();
    assert!(anx_two >= 12, "anx 应保留足量两字词，实际 {anx_two}: {:?}", anx.candidates);
    assert!(anx.candidates.iter().any(|w| w == "按"), "anx 应保留首选单字兜底");

    // 其他音节同样生效：sh'g 不得出现「烧火棍/山海关/谁还敢」，ni'h 不得出现低频生僻词。
    let shg = type_snapshot("shg");
    for bad in ["烧火棍", "山海关", "谁还敢", "双簧管", "水壶盖", "酸黄瓜", "涮火锅"] {
        assert!(!shg.candidates.iter().any(|w| w == bad), "shg 不应出现整串简拼三音节词 {bad}: {:?}", shg.candidates);
    }
    assert!(shg.candidates.iter().take(6).any(|w| w == "是个" || w == "说过" || w == "身高"), "shg 应给出二音节常用补全: {:?}", shg.candidates.iter().take(8).collect::<Vec<_>>());

    let nih = type_snapshot("nih");
    assert_eq!(nih.candidates.first().map(String::as_str), Some("你好"), "nih 首选应为 你好: {:?}", nih.candidates.iter().take(8).collect::<Vec<_>>());
    for bad in ["泥蚶", "霓凰", "溺海", "倪鸿"] {
        assert!(!nih.candidates.iter().any(|w| w == bad), "nih 不应出现尾部低频候选 {bad}: {:?}", nih.candidates);
    }

    // 纯简拼/整串缩写不回归：zgr、sgf、payh 仍走整串简拼直查。
    let zgr = type_snapshot("zgr");
    assert_eq!(zgr.candidates.first().map(String::as_str), Some("中国人"), "zgr 首选应为 中国人: {:?}", zgr.candidates.iter().take(6).collect::<Vec<_>>());
    let sgf = type_snapshot("sgf");
    assert_eq!(sgf.candidates.first().map(String::as_str), Some("神火股份"), "sgf 首选应为 神火股份: {:?}", sgf.candidates.iter().take(6).collect::<Vec<_>>());
    let payh = type_snapshot("payh");
    assert_eq!(payh.candidates.first().map(String::as_str), Some("平安银行"), "payh 首选应为 平安银行: {:?}", payh.candidates.iter().take(6).collect::<Vec<_>>());

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn incomplete_prefix_plus_trailing_syllable_expands_to_two_char_words() {
    let (work, dict) = setup_dict("incomplete-prefix-tail");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // do 是 dou/dong 的未完成音节前缀，y 是末声母：doy 不能再只纠成单音节 dou 输出单字，
    // 应像 dou'y 一样给出整排双字词，并把单字作为兜底保留。
    let doy = type_snapshot("doy");
    assert_eq!(doy.candidates.first().map(String::as_str), Some("都有"), "doy 首选应为 都有: {:?}", doy.candidates.iter().take(8).collect::<Vec<_>>());
    for top in ["都有", "都已", "都要", "抖音", "斗鱼"] {
        assert!(doy.candidates.iter().take(12).any(|w| w == top), "doy 前排应含 {top}: {:?}", doy.candidates.iter().take(12).collect::<Vec<_>>());
    }
    let doy_two = doy.candidates.iter().filter(|w| w.chars().count() == 2).count();
    assert!(doy_two >= 20, "doy 应给出足量双字词，实际 {doy_two}: {:?}", doy.candidates);
    assert!(doy.candidates.iter().any(|w| w == "都"), "doy 应保留单字兜底: {:?}", doy.candidates);

    // 同样的前缀补全也覆盖漏打韵母 + 完整第二音节：doyin / doyu 不再只剩单字。
    let doyin = type_snapshot("doyin");
    assert!(doyin.candidates.iter().take(12).any(|w| w == "抖音"), "doyin 应召回 抖音: {:?}", doyin.candidates.iter().take(12).collect::<Vec<_>>());
    let doyu = type_snapshot("doyu");
    assert!(doyu.candidates.iter().take(12).any(|w| w == "斗鱼"), "doyu 应召回 斗鱼: {:?}", doyu.candidates.iter().take(12).collect::<Vec<_>>());

    // 整串换位笔误 sahng 仍按整串纠错读作 shang，不会被拆成 shan + g。
    let sahng = type_snapshot("sahng");
    assert!(sahng.candidates.iter().take(12).any(|w| w == "上"), "sahng 应保留 上 纠错: {:?}", sahng.candidates.iter().take(12).collect::<Vec<_>>());
    assert!(!sahng.candidates.iter().any(|w| w == "山歌"), "sahng 不应被拆成 shan'g: {:?}", sahng.candidates);

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn two_char_word_coverage_expands_for_mixed_initial_and_sparse_exact_keys() {
    let (work, dict) = setup_dict("two-char-coverage");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // bei'j（完整音节 + 末声母）：精确同音词不足一页时，按词频补足同音节二字节词到 24 个，再落到单字。
    let beij = type_snapshot("bei'j");
    let bei_two: Vec<&String> = beij.candidates.iter().filter(|w| w.chars().count() == 2).collect();
    assert!(bei_two.len() >= 20, "bei'j 应至少给出 20 个两字词，实际 {}: {:?}", bei_two.len(), beij.candidates);
    assert_eq!(beij.candidates.first().map(String::as_str), Some("北京"));
    for good in ["北京", "被叫", "杯具", "被禁", "背景", "北极", "北境", "悲剧", "北交", "被拒"] {
        assert!(bei_two.iter().any(|w| w.as_str() == good), "bei'j 两字词应含 {good}: {:?}", beij.candidates);
    }

    // da'yu：精确同音键只有 10 个词条，补充末音节前缀扩展的同音节词（da'yue/da'yuan/da'yun…）后应有 28 个两字词。
    let dayu = type_snapshot("da'yu");
    let yu_two: Vec<&String> = dayu.candidates.iter().filter(|w| w.chars().count() == 2).collect();
    assert!(yu_two.len() >= 24, "da'yu 应至少给出 24 个两字词，实际 {}: {:?}", yu_two.len(), dayu.candidates);
    assert_eq!(dayu.candidates.first().map(String::as_str), Some("大于"));
    for exact in ["大于", "大雨", "大鱼", "大禹", "打鱼", "大宇", "大狱", "打渔", "大渔", "大峪"] {
        assert!(yu_two.iter().any(|w| w.as_str() == exact), "da'yu 精确同音词应含 {exact}: {:?}", dayu.candidates);
    }
    for sibling in ["大约", "大院", "大元", "打晕", "大月", "大运", "大悦", "打援"] {
        assert!(yu_two.iter().any(|w| w.as_str() == sibling), "da'yu 前缀补全两字词应含 {sibling}: {:?}", dayu.candidates);
    }
    assert!(dayu.candidates.iter().any(|w| w == "大于等于"), "da'yu 仍应保留常用长词 大于等于: {:?}", dayu.candidates);
    // 精确同音词必须排在补全词和单字之前（分层不回归）。
    let first_sibling = dayu.candidates.iter().position(|w| w == "大约").unwrap();
    let first_single = dayu.candidates.iter().position(|w| w == "大").unwrap();
    assert!(first_sibling > 9 && first_sibling < first_single, "补全两字词应位于精确词之后、单字之前: {:?}", dayu.candidates);

    // ni'hao：精确同音仅「你好/拟好」且末音节无更长扩展，但词库还有「你好呀/你好漂亮/你好世界」等长词；
    // 稀疏键应放宽长词补全上限，让真实词条先于首音节单字填池，避免 40 格被 29 个单字占满。
    let nihao = type_snapshot("ni'hao");
    assert_eq!(nihao.candidates.first().map(String::as_str), Some("你好"));
    let nihao_words = nihao.candidates.iter().filter(|w| w.chars().count() >= 2).count();
    let nihao_two = nihao.candidates.iter().filter(|w| w.chars().count() == 2).count();
    let nihao_first_single = nihao
        .candidates
        .iter()
        .position(|w| w.chars().count() == 1)
        .unwrap_or(nihao.candidates.len());
    assert!(nihao_two >= 2, "ni'hao 两字词至少应含精确/生成候选（n/l 已取消，不再有 li 声母模糊词），实际 {nihao_two}: {:?}", nihao.candidates);
    // v0.9.267 补全层治理：去掉 5 字以上标题/口号补全、重复词与前缀碎片后保留 13 个多字词，
    // 且单字仍全部排在这些真实词之后。
    assert!(nihao_words >= 12, "ni'hao 多字词应不少于 12 个，实际 {nihao_words}: {:?}", nihao.candidates);
    assert!(nihao_first_single >= 12, "ni'hao 单字应严重后置，实际位置 {nihao_first_single}: {:?}", nihao.candidates);
    for good in ["你好", "拟好", "你好吗", "你好呀", "你好漂亮", "你好世界"] {
        assert!(nihao.candidates.iter().any(|w| w == good), "ni'hao 应含 {good}: {:?}", nihao.candidates);
    }
    for junk in [
        "你耗", "你豪", "你嚎", "你发哦",
        "你好李焕英", "你好我好大家好", "你好你好", "你好我好", "你好好学",
        "你好好学习", "你好骚啊", "你好好休息", "你好好想想",
    ] {
        assert!(!nihao.candidates.iter().any(|w| w == junk), "ni'hao 不应混入补全噪声 {junk}: {:?}", nihao.candidates);
    }

    // yi'ge：精确 6 个 + 末音节补全 6 个，合计仍不足 28；此前因存在补全词跳过扩展，25 个单字占满尾部。
    let yige = type_snapshot("yi'ge");
    let yige_words = yige.candidates.iter().filter(|w| w.chars().count() >= 2).count();
    let yige_first_single = yige
        .candidates
        .iter()
        .position(|w| w.chars().count() == 1)
        .unwrap_or(yige.candidates.len());
    assert_eq!(yige.candidates.first().map(String::as_str), Some("一个"));
    assert!(yige_words >= 30, "yi'ge 多字词应不少于 30 个，实际 {yige_words}: {:?}", yige.candidates);
    assert!(yige_first_single >= 30, "yi'ge 单字应后置，实际位置 {yige_first_single}: {:?}", yige.candidates);
    for good in ["一个", "一哥", "一根", "一个人", "一个月", "一个问题", "一个一个", "一个国家"] {
        assert!(yige.candidates.iter().any(|w| w == good), "yi'ge 应含 {good}: {:?}", yige.candidates);
    }

    // ji'ke：精确 15 个 + 补全 1 个，合计 16 不足 28；此前因精确词达到 12 个而跳过长词扩展，仍有 22 个单字。
    let jike = type_snapshot("ji'ke");
    let jike_words = jike.candidates.iter().filter(|w| w.chars().count() >= 2).count();
    let jike_first_single = jike
        .candidates
        .iter()
        .position(|w| w.chars().count() == 1)
        .unwrap_or(jike.candidates.len());
    assert_eq!(jike.candidates.first().map(String::as_str), Some("即可"));
    assert!(jike_words >= 28, "ji'ke 多字词应不少于 28 个，实际 {jike_words}: {:?}", jike.candidates);
    assert!(jike_first_single >= 28, "ji'ke 单字应后置，实际位置 {jike_first_single}: {:?}", jike.candidates);
    for good in ["即可", "极客", "既可以", "即可获得", "极客学院", "饥渴难耐"] {
        assert!(jike.candidates.iter().any(|w| w == good), "ji'ke 应含 {good}: {:?}", jike.candidates);
    }

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn dense_exact_keys_and_jianpin_still_surface_lexicon_words() {
    let (work, dict) = setup_dict("dense-lexicon-longer");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // shou'ji / you'xi 精确同音词很多，但词库里的真实续接长词不能因此被近音补全词挤光。
    // 旧实现把 30+ 个近音二字节词排在长词续接之前，40 槽截断后手机上/手机号/游戏里等整批消失。
    let shouji = type_snapshot("shouji");
    assert_eq!(shouji.candidates.first().map(String::as_str), Some("手机"));
    for good in ["手机上", "手机里", "手机端", "手机号", "手机壳", "手机号码", "手机厂商"] {
        assert!(
            shouji.candidates.iter().take(40).any(|w| w == good),
            "shouji 前 40 应出现词库长词 {good}: {:?}",
            &shouji.candidates.iter().take(40).collect::<Vec<_>>()
        );
    }
    let youxi = type_snapshot("youxi");
    assert_eq!(youxi.candidates.first().map(String::as_str), Some("游戏"));
    for good in ["游戏里", "游戏中", "游戏机", "游戏公司", "游戏规则", "游戏玩家"] {
        assert!(
            youxi.candidates.iter().take(40).any(|w| w == good),
            "youxi 前 40 应出现词库长词 {good}: {:?}",
            &youxi.candidates.iter().take(40).collect::<Vec<_>>()
        );
    }

    // 遗留治理：sh'g'f'l 不再出现 4+1 合成的「神火股份了」，且真实词库整词「申购费率」优先于
    // 多词合成短语「上海国富论」；sgf 的 神火股份 自身不受影响。
    let shgfl = type_snapshot("sh'g'f'l");
    assert_eq!(shgfl.candidates.first().map(String::as_str), Some("申购费率"));
    assert!(
        !shgfl.candidates.iter().any(|w| w == "神火股份了"),
        "sh'g'f'l 不应再合成 神火股份了: {:?}",
        shgfl.candidates.iter().take(12).collect::<Vec<_>>()
    );
    let sgf = type_snapshot("sgf");
    assert_eq!(sgf.candidates.first().map(String::as_str), Some("神火股份"));

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn first_choice_accuracy_for_typo_shorthand_and_modern_phrases() {
    let (work, dict) = setup_dict("first-choice-v180");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // 重复尾字母笔误：纠错整词必须压过多打字母硬拼出的字面句。
    for (input, expected) in [
        ("zhongguoo", "中国"),
        ("shijiee", "世界"),
        ("wanshanghaoo", "晚上好"),
    ] {
        let snap = type_snapshot(input);
        assert_top(&snap, expected, input);
    }

    // 双字母简拼与常见歧义键：超高频率词/现代常用词应居首。
    for (input, expected) in [("wn", "我们"), ("sm", "什么"), ("xq", "星期")] {
        let snap = type_snapshot(input);
        assert_top(&snap, expected, input);
    }

    // 现代技术/日常搭配：词库真实整词与常见短语优先于同音碎片拼接。
    for (input, expected) in [
        ("woxihuandazhongwen", "我喜欢打中文"),
        ("bangzhuwanchengyijiankunnanrenwu", "帮助完成一件困难任务"),
        ("zhongwenshurufadedifangzhishi", "中文输入法的地方知识"),
    ] {
        let snap = type_snapshot(input);
        assert_top(&snap, expected, input);
    }

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn internet_slang_2026_first_choice_and_short_word_safety() {
    let (work, dict) = setup_dict("internet-slang-v181");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // 2026 流行语/网络常用词：整词应直接进入精确首位，不靠临时拼接。
    for (input, expected) in [
        ("ciyuan", "词元"),
        ("shoucuo", "手搓"),
        ("hangbaole", "夯爆了"),
        ("bushaoxin", "不烧心"),
        ("zhongguogouwukaixiang", "中国购物开箱"),
        ("dajieguo", "大结果"),
        ("yirengongsi", "一人公司"),
        ("ainilaoji", "爱你老己"),
        ("shuziyuangong", "数字员工"),
        ("duanju", "短剧"),
        ("weiduanju", "微短剧"),
        ("manju", "漫剧"),
        ("damoxing", "大模型"),
        ("qingxujiazhi", "情绪价值"),
        ("huorengan", "活人感"),
        ("songchigan", "松弛感"),
        ("banwei", "班味"),
        ("xianyanbao", "显眼包"),
        ("xiexiu", "邪修"),
        ("saiboduizhang", "赛博对账"),
        ("yiduluanhui", "已读乱回"),
        ("chongshangresou", "冲上热搜"),
    ] {
        let snap = type_snapshot(input);
        assert_top(&snap, expected, input);
    }

    // v0.9.197：最新常用词提权后「搭子」优先，「打字」仍保留在前排。
    let dazi = type_snapshot("dazi");
    assert_top(&dazi, "搭子", "dazi");
    assert!(
        dazi.candidates.iter().take(5).any(|w| w == "打字"),
        "dazi 前排应保留高频词 打字: {:?}",
        dazi.candidates.iter().take(8).collect::<Vec<_>>()
    );

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn corrected_pinyin_and_weight_merges_keep_first_choice() {
    let (work, dict) = setup_dict("polyphone-weight-v182");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // v0.9.182 权重/拼音审查修复：同词重复取高先验、pin 压过高基础权重、
    // 多音词保留合法基础读音（美的/回调），并修正「语音转文字」的 zhuan 读音。
    for (input, expected) in [
        ("meidi", "美的"),
        ("yuyinzhuanwenzi", "语音转文字"),
        ("chongcang", "重仓"),
        ("baidu", "百度"),
        ("daikuan", "贷款"),
        ("cunkuan", "存款"),
        ("tesila", "特斯拉"),
        ("wangyi", "网易"),
    ] {
        let snap = type_snapshot(input);
        assert_top(&snap, expected, input);
    }

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn kuai_lian_feedback_prefers_whole_word() {
    let (work, dict) = setup_dict("kuai-lian-v201");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // v0.9.201 用户反馈：kuai'lian 曾只出「酷爱李安/快李安/块料/酷爱」，
    // 补入整词「快连」后应直接首位，且全拼连写一致。
    for input in ["kuai'lian", "kuailian"] {
        let snap = type_snapshot(input);
        assert_top(&snap, "快连", input);
        assert!(
            snap.candidates.iter().take(8).any(|w| w == "酷爱"),
            "{input}: 原有前排候选不应丢失: {:?}",
            snap.candidates.iter().take(8).collect::<Vec<_>>()
        );
    }

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn modern_hot_and_common_idiom_expansion_visible() {
    let (work, dict) = setup_dict("modern-idioms-v202");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // v0.9.202 词库扩容：现代热词与常用成语应整词直达首选；
    // 同时覆盖「超充」2 字地板、多音词「微调/调休」读音修正与成语规范形「颠倒乾坤」。
    for (input, expected) in [
        ("chao'chong", "超充"),
        ("da'mo'xing'ying'yong", "大模型应用"),
        ("shi'pin'hao", "视频号"),
        ("wei'tiao'mo'xing", "微调模型"),
        ("tiao'xiu'shang'ban", "调休上班"),
        ("da'cao'jing'she", "打草惊蛇"),
        ("dian'dao'qian'kun", "颠倒乾坤"),
    ] {
        let snap = type_snapshot(input);
        assert_top(&snap, expected, input);
    }

    // 旧回归不退化：快连仍居首位。
    assert_top(&type_snapshot("kuai'lian"), "快连", "kuai'lian");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn qwen_v12_low_confidence_calibration_raises_recall_without_hijacking_top1() {
    let (work, dict) = setup_dict("qwen-v12-v204");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // v0.9.204：离线 Qwen 多源共识校准抬高低置信既有词，只抬不降且保护同键首词。
    // 断言同键 Top1 不回退，同时被校准词进入 TopN 可见区。
    for (input, top1, boosted, top_n) in [
        ("da'fu", "答复", "大夫", 3),
        ("cheng'fen", "成分", "成份", 2),
        ("chong'zhi", "充值", "重制", 3),
        ("ji'che", "级车", "机车", 2),
        ("bu'shi", "不是", "布什", 8),
    ] {
        let snap = type_snapshot(input);
        assert_top(&snap, top1, input);
        let pos = snap
            .candidates
            .iter()
            .position(|w| w == boosted)
            .unwrap_or(usize::MAX);
        assert!(
            pos < top_n,
            "{input}: {boosted} 应进入 Top{top_n}，实际前 10={:?}",
            snap.candidates.iter().take(10).collect::<Vec<_>>()
        );
    }

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn mixed_initial_probe_and_alternate_split_sentence_stay_ordered() {
    let (work, dict) = setup_dict("mixed-initial-jp-cold");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // 完整音节 + 末声母（ni'y / ka'y）：整串简拼直查不得把另一条切分的生成整句顶到 exact 层首位。
    let niy = type_snapshot("ni'y");
    assert_top(&niy, "你要", "ni'y");
    let kay = type_snapshot("ka'y");
    assert_top(&kay, "卡宴", "ka'y");

    // ka'yi'xia 展示切分是 3 音节；ka'yi'xi'a 只是同字母串的另一条生成整句切分，
    // 不能冒充 exact 压过纠错词「看一下」排在首位。
    let kayixia = type_snapshot("ka'yixia");
    assert_top(&kayixia, "看一下", "ka'yixia");
    assert!(
        !kayixia.candidates.iter().take(5).any(|w| w == "卡以西啊"),
        "ka'yixia Top5 不应出现另一条切分的「卡以西啊」: {:?}",
        kayixia.candidates.iter().take(8).collect::<Vec<_>>()
    );

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn mixed_leading_initial_common_fuzzy_words_rank_before_rare_jianpin_words() {
    // v0.9.272：s'chen = 前导声母 + 完整音节。简拼读法（深沉 shen'chen）与模糊音读法
    // （生成 sheng'cheng、速成 su'cheng、上层 shang'ceng）都读完整条输入，必须按词频同台排序，
    // 不能让「邵辰/水陈/神尘/寿辰」这类低频简拼词整体压住常用模糊整词。
    let (work, dict) = setup_dict("leading-mixed");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    let snap = type_snapshot("s'chen");
    let words: Vec<&str> = snap.candidates.iter().map(String::as_str).collect();
    let seat = |w: &str| {
        words
            .iter()
            .position(|&x| x == w)
            .unwrap_or_else(|| panic!("缺少 {w}: {words:?}"))
    };
    assert_eq!(words.first().copied(), Some("生成"), "s'chen 首选应为高频整词: {words:?}");
    for common in ["生成", "声称", "商城", "速成", "说成", "上层", "俗称"] {
        assert!(seat(common) < seat("邵辰"), "{common} 应排在低频简拼词 邵辰 前: {words:?}");
    }
    for rare in ["邵辰", "水陈", "神尘", "寿辰", "侍臣", "时臣"] {
        assert!(seat(rare) >= 8, "低频简拼词 {rare} 不应挤进前 8: {words:?}");
    }
    // 同形的完整全拼输入保持原有语义（深沉为首选，模糊整词仍后置）。
    let full = type_snapshot("shen'chen");
    assert_eq!(full.candidates.first().map(String::as_str), Some("深沉"));
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
