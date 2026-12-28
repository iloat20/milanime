//! 词库调取修复的产品回归验收探针。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-abbrev-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() {
            continue;
        }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".db")
            || name.ends_with(".qj")
            || name.ends_with(".bin")
            || name.ends_with(".safetensors")
        {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    (work, dict)
}

fn type_keys(text: &str) -> milanime::engine::UiSnapshot {
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in text.chars() {
        if ch == '\'' {
            continue;
        }
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

#[test]
fn lexicon_lookup_acceptance_probes() {
    let (work, dict) = setup_dict("lookup");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    let renmb = type_keys("renmb");
    assert_eq!(
        renmb.candidates.first().map(String::as_str),
        Some("人民币"),
        "Top12={:?}",
        &renmb.candidates.iter().take(12).collect::<Vec<_>>()
    );

    let waijb = type_keys("waijb");
    assert_eq!(
        waijb.candidates.first().map(String::as_str),
        Some("外交部"),
        "Top12={:?}",
        &waijb.candidates.iter().take(12).collect::<Vec<_>>()
    );

    let waib = type_keys("waib");
    assert!(waib.candidates.len() <= 40);
    let longer: Vec<&String> = waib
        .candidates
        .iter()
        .filter(|w| w.chars().count() > 2)
        .collect();
    assert!(
        longer.is_empty(),
        "waib 不允许跨音节长词，实际长候选={longer:?}, Top40={:?}",
        &waib.candidates
    );
    // v0.9.145：混合前缀「wai'b」只保留常用整词补全，词库尾部低频行（外嬖/外坝/外鼻/歪脖…）不再铺满候选项。
    assert_eq!(
        waib.candidates.iter().take(5).map(String::as_str).collect::<Vec<_>>(),
        ["外部", "外包", "外表", "外边", "外币"],
        "waib 常用两字词顺序应保持，实际 Top40={:?}",
        &waib.candidates
    );
    for rare in ["外嬖", "外坝", "外鼻", "外播", "歪脖"] {
        assert!(!waib.candidates.iter().any(|w| w == rare), "waib 不应出现低频词 {rare}: {:?}", &waib.candidates);
    }
    assert!(!waib.candidates.iter().any(|w| w == "外部环境" || w == "外包公司"));
    assert!(waib.candidates.iter().any(|w| w == "外部"));

    assert_eq!(type_keys("zongguo").candidates.first().map(String::as_str), Some("中国"));
    assert_eq!(type_keys("shgf").candidates.first().map(String::as_str), Some("神火股份"));
    assert_eq!(type_keys("nih").candidates.first().map(String::as_str), Some("你好"));
    assert_eq!(type_keys("ni'h'b'j").candidates.first().map(String::as_str), Some("你好北京"));
    assert_eq!(type_keys("nihaobj").candidates.first().map(String::as_str), Some("你好北京"));
    assert_eq!(type_keys("mtyqq").candidates.first().map(String::as_str), Some("每天一起去"));
    assert_eq!(
        type_keys("wmyqqgy").candidates.first().map(String::as_str),
        Some("我们一起去公园")
    );

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn near_pinyin_whole_word_fallback_enters_top40_as_correction() {
    let (work, dict) = setup_dict("near-pinyin");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    for (input, expected) in [
        ("zhangshijian", "长时间"),
        ("nipoer", "尼泊尔"),
        ("hafudaxue", "哈佛大学"),
        ("fuluolida", "佛罗里达"),
        ("hongdoulasi", "洪都拉斯"),
        ("fuluolidazhou", "佛罗里达州"),
        ("sidalingelei", "斯大林格勒"),
    ] {
        let snap = type_keys(input);
        let index = snap.candidates.iter().take(40).position(|word| word == expected);
        assert!(
            index.is_some(),
            "{input} 的 Top40 应包含 {expected}，实际={:?}",
            &snap.candidates.iter().take(40).collect::<Vec<_>>()
        );
        assert_eq!(
            snap.sources.get(index.unwrap()).copied(),
            Some(milanime::engine::CAND_SOURCE_CORRECTION),
            "{input} 的 {expected} 应来自整词近读音纠错兜底"
        );
    }

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
#[test]
fn common_spoken_phrases_are_direct_top1_candidates() {
    let (work, dict) = setup_dict("daily-spoken");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // v0.9.224：补齐高频聊天口语短语后，全拼输入应直接命中整句首选。
    for (input, expected) in [
        ("zai'ma", "在吗"),
        ("ying'gai'de", "应该的"),
        ("mei'shi'ya", "没事呀"),
        ("hao'hao'hao", "好好好"),
        ("xie'xie'xie'xie", "谢谢谢谢"),
        ("wan'dian'jian", "晚点见"),
        ("wo'zai'ne", "我在呢"),
        ("en'en", "嗯嗯"),
        ("en'ne", "嗯呢"),
        ("en'na", "嗯呐"),
        ("za'gao'de", "咋搞的"),
        ("zui'jin'za'yang", "最近咋样"),
        ("bu'yao'nao'le", "不要闹了"),
        ("da'shi'pin", "打视频"),
        ("zhuan'wen'zi", "转文字"),
        ("qu'bing", "去冰"),
        ("re'dian'ming'cheng", "热点名称"),
        ("deng'ji'le", "等急了"),
    ] {
        let snap = type_keys(input);
        assert_eq!(
            snap.candidates.first().map(String::as_str),
            Some(expected),
            "{input} 首选应为 {expected}，实际前 8={:?}",
            snap.candidates.iter().take(8).collect::<Vec<_>>()
        );
    }

    // v0.9.227：混合末声母输入也应给出同键的多个三字整词，不能只留权重最高的一条。
    let abbrev = type_keys("deng'ji'l");
    assert_eq!(
        abbrev.candidates.iter().take(3).map(String::as_str).collect::<Vec<_>>(),
        ["等急了", "登记了", "登机了"],
        "deng'ji'l 前 3 应为同键三字整词，实际={:?}",
        &abbrev.candidates.iter().take(8).collect::<Vec<_>>()
    );

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
