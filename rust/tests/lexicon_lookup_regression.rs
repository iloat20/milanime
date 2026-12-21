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
            || name.ends_with(".idx")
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
    assert_eq!(
        waib.candidates.iter().take(18).map(String::as_str).collect::<Vec<_>>(),
        [
            "外部", "外包", "外表", "外边", "外币", "外标", "外埠", "外壁", "外宾", "外丙", "外办",
            "外板", "外邦", "歪脖", "外鼻", "外播", "外嬖", "外坝"
        ],
        "waib 两字词应与 tbl_2_w 的 18 行一致，实际 Top40={:?}",
        &waib.candidates
    );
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