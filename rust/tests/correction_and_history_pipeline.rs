//! v0.9.149 回归：纠错合并与已上屏记忆提升迁入 Rust 快照尾声后，
//! 纠错词与记忆词能进入最终候选、合成候选能被显示下标正确选中上屏，私有开关关闭记忆提升。
use std::path::{Path, PathBuf};
use std::sync::Mutex;

static SERIAL: Mutex<()> = Mutex::new(());

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!(
        "milanime-policy-{}-{}",
        tag,
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() {
            continue;
        }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".db") || name.ends_with(".idx") || name.ends_with(".bin") {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    (work, dict)
}

fn type_snapshot(text: &str) -> milanime::engine::UiSnapshot {
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in text.chars() {
        if ch != '\'' {
            snap = milanime::engine::push_key_snapshot(&ch.to_string());
        }
    }
    snap
}

#[test]
fn correction_words_merge_into_snapshot_and_selecting_synthetic_commits_word() {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    let (work, dict) = setup_dict("corr");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::set_typed_history(Vec::new());
    milanime::engine::set_typed_history_allowed(true);
    milanime::engine::set_correction_words(String::new(), Vec::new());

    let snap = type_snapshot("nihkao");
    let preedit = snap.preedit.clone();
    assert!(!preedit.is_empty(), "组字态应有 preedit");
    // 不同 preedit 的纠错状态不得生效
    milanime::engine::set_correction_words("bu'pi'pei".to_owned(), vec!["不匹配".to_owned()]);
    let untouched = milanime::engine::snapshot();
    assert_ne!(untouched.candidates.first().map(String::as_str), Some("不匹配"));

    milanime::engine::set_correction_words(preedit.clone(), vec!["你好".to_owned(), "你好像".to_owned()]);
    let merged = milanime::engine::snapshot();
    assert_eq!(merged.preedit, preedit);
    assert_eq!(merged.candidates.first().map(String::as_str), Some("你好"), "短错拼纠错应可前置: {:?}", merged.candidates);
    assert!(merged.candidates.iter().any(|w| w == "你好像"), "纠错词应进入最终候选: {:?}", merged.candidates);
    let idx = merged.candidates.iter().position(|w| w == "你好").unwrap();
    assert_eq!(merged.sources.len(), merged.candidates.len(), "来源与候选必须对齐");
    let (text, after) = milanime::engine::select_snapshot(idx);
    assert_eq!(text, "你好", "合成纠错候选按显示下标应上屏正确词");
    assert!(after.preedit.is_empty() || !after.candidates.contains(&"你好".to_owned()));

    milanime::engine::shutdown();
    milanime::engine::set_correction_words(String::new(), Vec::new());
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn typed_history_promotes_remembered_word_and_respects_private_switch() {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    let (work, dict) = setup_dict("history");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::set_correction_words(String::new(), Vec::new());

    // 合成记忆词（不在原始候选里）：插入首位、来源 DYNAMIC、可被显示下标正确选中
    milanime::engine::set_typed_history(vec!["nihao\u{1}你好世界".to_owned()]);
    milanime::engine::set_typed_history_allowed(true);
    let snap = type_snapshot("nihao");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("你好世界"), "记忆词应提升到首位: {:?}", snap.candidates);
    assert_eq!(snap.sources.first().copied(), Some(milanime::engine::CAND_SOURCE_DYNAMIC));
    let (text, _) = milanime::engine::select_snapshot(0);
    assert_eq!(text, "你好世界", "合成记忆候选按显示下标应上屏正确词");

    // 已有候选里的记忆词：移动到首位并保持来源
    milanime::engine::set_typed_history(vec!["nihao\u{1}你好".to_owned()]);
    let snap = type_snapshot("nihao");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("你好"));

    // 私有输入/关闭学习：宿主同步 allowed=false，读取候选照常但不提升记忆
    milanime::engine::set_typed_history_allowed(false);
    let muted = type_snapshot("nihao");
    assert!(!muted.candidates.contains(&"你好世界".to_owned()));
    if let Some(pos) = muted.candidates.iter().position(|w| w == "你好") {
        if pos != 0 {
            assert_ne!(muted.candidates.first().map(String::as_str), Some("你好"), "禁用记忆提升后不应把记忆词提到首位");
        }
    }
    milanime::engine::set_typed_history_allowed(true);

    // 增量记录接口：与全量同步一致
    milanime::engine::set_typed_history(Vec::new());
    milanime::engine::remember_typed_history("nihao".to_owned(), "拟好".to_owned());
    let inc = type_snapshot("nihao");
    assert_eq!(inc.candidates.first().map(String::as_str), Some("拟好"));
    // 坏条目被忽略
    milanime::engine::set_typed_history(vec!["no-separator".to_owned()]);
    let cleared = type_snapshot("nihao");
    assert_ne!(cleared.candidates.first().map(String::as_str), Some("拟好"));

    milanime::engine::shutdown();
    milanime::engine::set_typed_history(Vec::new());
    let _ = std::fs::remove_dir_all(work);
}