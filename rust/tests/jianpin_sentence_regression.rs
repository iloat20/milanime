//! v0.9.96 回归：通用多字母简拼整句合成（词库 DP，不硬编码）+ 来源标签 + 既有输入不回归。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-jps-{}-{}", tag, std::process::id()));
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
        if ch == '\'' { continue; }
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

#[test]
fn jianpin_sentence_generation_and_sources_are_real_but_bounded() {
    let (work, dict) = setup_dict("main");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // 通用 DP：留出集 mtyqq → 明天一起去 进入 Top8（此前 Top80 无整句）
    let m = type_snapshot("mtyqq");
    assert_eq!(m.candidates.len(), m.sources.len(), "候选与来源标签必须一一对应");
    let pos = m.candidates.iter().take(8).position(|w| w == "明天一起去");
    assert!(pos.is_some(), "mtyqq Top8 应含 明天一起去，实际 Top8={:?}", m.candidates.iter().take(8).collect::<Vec<_>>());
    assert_eq!(m.sources[pos.unwrap()], milanime::engine::CAND_SOURCE_JIANPIN);

    // 固定集 wmyqqgy → 我们一起去公园 应进入 Top8（v0.9.127 路线 1 已补充常用短语权重）
    let w = type_snapshot("wmyqqgy");
    let wpos = w.candidates.iter().take(8).position(|w| w == "我们一起去公园");
    assert!(wpos.is_some(), "wmyqqgy Top8 应含 我们一起去公园，实际 Top8={:?}", w.candidates.iter().take(8).collect::<Vec<_>>());
    assert_eq!(w.sources[wpos.unwrap()], milanime::engine::CAND_SOURCE_JIANPIN);

    // 正常完整拼音不触发简拼整句合成；既有首选与来源标签不回归
    let nihao = type_snapshot("nihao");
    assert!(nihao.candidates.first().map(|s| s.as_str()) == Some("你好"));
    assert_eq!(nihao.sources[0], milanime::engine::CAND_SOURCE_EXACT);
    assert!(!nihao.candidates.iter().any(|w| w.chars().count() >= 4 && w.contains("一起")));

    // 2 字母输入 sh 不被简拼整句合成干预（长度门槛 >=4）
    let sh = type_snapshot("sh");
    assert!(!sh.candidates.is_empty());
    assert_eq!(sh.candidates.len(), sh.sources.len());

    // JNI 同路径的 with 接口与拥有型快照输出完全一致（缓冲区复用不改变语义）
    milanime::engine::reset();
    let mut via = (String::new(), Vec::new(), Vec::new());
    for ch in "mtyqq".chars() {
        via = milanime::engine::push_key_snapshot_with(&ch.to_string(), |s| (s.preedit.clone(), s.candidates.clone(), s.sources.clone()));
    }
    milanime::engine::reset();
    let mut last = milanime::engine::UiSnapshot::default();
    for ch in "mtyqq".chars() {
        last = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    assert_eq!(via.0, last.preedit);
    assert_eq!(via.1, last.candidates);
    assert_eq!(via.2, last.sources);
    assert_eq!(last.candidates.len(), last.sources.len());

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
