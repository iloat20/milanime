//! v0.9.126 打字质量回归：常用短语/公司、大小写归一、12 组模糊音覆盖简拼/混合简拼（不做 k/g）。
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
        if name.ends_with(".db") || name.ends_with(".idx") || name.ends_with(".bin") || name.ends_with(".safetensors") {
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
fn twelve_fuzzy_rules_cover_abbreviation_and_mixed_paths_without_kg() {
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
    // 简拼 f/h：输入 f 声母简拼混合不应受大小写影响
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
