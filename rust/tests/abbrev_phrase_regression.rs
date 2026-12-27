//! v0.9.135 回归：混合简拼/全拼词组组合（ni'h'b'j → Top1 你好北京）与上屏映射。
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
fn mixed_abbreviation_phrase_combines_and_commits() {
    let (work, dict) = setup_dict("main");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    let snap = type_keys("ni'h'b'j");
    assert_eq!(snap.preedit, "ni'h'b'j");
    assert!(snap.composing);
    assert!(snap.candidates.len() <= 40);
    assert_eq!(snap.candidates.len(), snap.sources.len());
    assert_eq!(
        snap.candidates.first().map(String::as_str),
        Some("你好北京"),
        "ni'h'b'j 首选应为 你好北京，实际前 12={:?}",
        snap.candidates.iter().take(12).collect::<Vec<_>>()
    );
    assert_eq!(snap.sources[0], milanime::engine::CAND_SOURCE_JIANPIN);
    // 其他两词组合仍可见，便于用户改选
    let top12 = snap.candidates.iter().take(12).collect::<Vec<_>>();
    assert!(top12.iter().any(|w| w.as_str() == "你好比较"), "应同时保留 你好比较 候选：{top12:?}");
    assert!(top12.iter().any(|w| w.as_str() == "你好毕竟"), "应同时保留 你好毕竟 候选：{top12:?}");

    // 点选合成首选必须直接上屏整句并清掉组字，不能错选到引擎原始下标候选
    let (text, after) = milanime::engine::select_snapshot(0);
    assert_eq!(text, "你好北京");
    assert!(!after.composing, "选后应清空组字，实际 preedit={:?}", after.preedit);
    assert!(after.preedit.is_empty());

    // 完整词 + 缩写词：nihaobj → 你好北京；bei'jing'n'h → 北京你好。
    let mixed = type_keys("nihaobj");
    assert_eq!(
        mixed.candidates.first().map(String::as_str),
        Some("你好北京"),
        "nihaobj 首选应为 你好北京，实际前 8={:?}",
        mixed.candidates.iter().take(8).collect::<Vec<_>>()
    );
    let (mixed_commit, mixed_after) = milanime::engine::select_snapshot(0);
    assert_eq!(mixed_commit, "你好北京");
    assert!(!mixed_after.composing);
    let full_first = type_keys("beijingnh");
    assert_eq!(
        full_first.candidates.first().map(String::as_str),
        Some("北京你好"),
        "beijingnh 首选应为 北京你好，实际前 8={:?}",
        full_first.candidates.iter().take(8).collect::<Vec<_>>()
    );

    // 4 段纯声母简拼：两词各两字且含地名时也能正确提升（nhbj → 你好北京），
    // 原本 vendor 已正确组合的 zgrm（中国人民）不被高频误切改写。
    let pure = type_keys("nhbj");
    assert_eq!(
        pure.candidates.first().map(String::as_str),
        Some("你好北京"),
        "nhbj 首选应为 你好北京，实际前 8={:?}",
        pure.candidates.iter().take(8).collect::<Vec<_>>()
    );
    let zgrm = type_keys("zgrm");
    assert_eq!(
        zgrm.candidates.first().map(String::as_str),
        Some("中国人民"),
        "zgrm 首选应保持 中国人民，实际前 8={:?}",
        zgrm.candidates.iter().take(8).collect::<Vec<_>>()
    );

    // 7 段长句混合缩写：大概 + 还有 + 多少人（v0.9.203 修复 7 段被 MAX_SEGMENTS=6
    // 与“左右各 ≤3 段”双门槛整体跳过的问题）。
    let long_sentence = type_keys("dag'hai'y'd's'r");
    assert_eq!(
        long_sentence.candidates.first().map(String::as_str),
        Some("大概还有多少人"),
        "dag'hai'y'd's'r 首选应为 大概还有多少人，实际前 12={:?}",
        long_sentence.candidates.iter().take(12).collect::<Vec<_>>()
    );
    assert_eq!(long_sentence.sources[0], milanime::engine::CAND_SOURCE_JIANPIN);
    let (long_commit, long_after) = milanime::engine::select_snapshot(0);
    assert_eq!(long_commit, "大概还有多少人");
    assert!(!long_after.composing, "长句上屏后应清空组字，实际 preedit={:?}", long_after.preedit);

    // 全拼与纯简拼既有路径不回归
    let full = type_keys("ni'hao'bei'jing");
    assert_eq!(full.candidates.first().map(String::as_str), Some("你好北京"));
    let jp = type_keys("mtyqq");
    assert!(
        jp.candidates.iter().take(8).any(|w| w == "明天一起去"),
        "mtyqq Top8 应仍含 明天一起去，实际={:?}",
        jp.candidates.iter().take(8).collect::<Vec<_>>()
    );

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
#[test]
fn colloquial_three_char_pronoun_phrase_is_composable() {
    let (work, dict) = setup_dict("pronoun-ne");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // 用户反馈「ni'r'n」打不出「你人呢」：单字主谓短语走混合缩写整词命中，
    // 必须排在模糊音节候选之前，且点选直接上屏整句。
    let snap = type_keys("ni'r'n");
    assert_eq!(snap.preedit, "ni'r'n");
    assert_eq!(
        snap.candidates.first().map(String::as_str),
        Some("你人呢"),
        "ni'r'n 首选应为 你人呢，实际前 12={:?}",
        snap.candidates.iter().take(12).collect::<Vec<_>>()
    );
    assert_eq!(snap.sources[0], milanime::engine::CAND_SOURCE_JIANPIN);
    let (commit, after) = milanime::engine::select_snapshot(0);
    assert_eq!(commit, "你人呢");
    assert!(!after.composing, "上屏后应清空组字，实际 preedit={:?}", after.preedit);

    // 全拼同样应首选「你人呢」；同类高频口语短语保留一致行为。
    let full = type_keys("ni'ren'ne");
    assert_eq!(
        full.candidates.first().map(String::as_str),
        Some("你人呢"),
        "ni'ren'ne 首选应为 你人呢，实际前 8={:?}",
        full.candidates.iter().take(8).collect::<Vec<_>>()
    );
    let wo = type_keys("wo'r'n");
    assert_eq!(
        wo.candidates.first().map(String::as_str),
        Some("我人呢"),
        "wo'r'n 首选应为 我人呢，实际前 8={:?}",
        wo.candidates.iter().take(8).collect::<Vec<_>>()
    );
    let tamen = type_keys("ta'men'r'n");
    assert_eq!(
        tamen.candidates.first().map(String::as_str),
        Some("他们呢"),
        "ta'men'r'n 首选应为 他们呢，实际前 8={:?}",
        tamen.candidates.iter().take(8).collect::<Vec<_>>()
    );

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
