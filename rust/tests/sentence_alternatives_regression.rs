//! 回归：v0.9.92 整句多读法候选只在长输入生效；短错拼保留原短词排序。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milaniem-sent-{}-{}", tag, std::process::id()));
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

fn type_snapshot(text: &str) -> milaniem::engine::UiSnapshot {
    milaniem::engine::reset();
    let mut snap = milaniem::engine::UiSnapshot::default();
    for ch in text.chars() {
        snap = milaniem::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

#[test]
fn long_input_returns_multiple_sentence_readings_and_short_input_does_not_regress() {
    let (work, dict) = setup_dict("alts");
    assert!(milaniem::engine::init(dict.to_str().unwrap()), "engine init failed");

    let long = type_snapshot("bangzhuwanchengyijiankunnanrenwu");
    assert!(long.candidates.len() >= 2, "长句应有多个整句读法，实际={:?}", long.candidates);
    assert!(long.candidates.iter().take(8).any(|w| w == "帮助完成一件困难任务"),
        "整句多读法应包含 一件/意见 的替代读法，Top8={:?}", long.candidates.iter().take(8).collect::<Vec<_>>());
    assert!(long.candidates.iter().take(8).any(|w| w == "帮助完成意见困难任务"));

    // 短输入 pengyo（2 音节）只保留首条整句，朋友仍在前 5，不被近形整句变体挤出
    let short = type_snapshot("pengyo");
    assert!(short.candidates.iter().take(5).any(|w| w == "朋友"),
        "短输入不应被整句变体挤出，Top5={:?}", short.candidates.iter().take(5).collect::<Vec<_>>());

    milaniem::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
