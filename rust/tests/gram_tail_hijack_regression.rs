//! v0.9.190：`.gram` 句尾单字劫持回归。
//!
//! rime-qwen-freq 的 PMI `.gram` 与 Rime 的 contextual_suggestions 联用时，曾出现
//! 上屏任意前文后 `he` 首选从「和」变「呵」、`zai`→「哉」、`ye`→「耶」、`ni`→「呢」。
//! 米兰键盘的 `.gram` 只参与整句/搭配重排，不参与句尾单字重排；本测试固定真实词典与
//! `.gram` 资产，要求已上屏前文后四个高频单字仍保持原首选。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-gram-tail-{}-{}", tag, std::process::id()));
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
            || name.ends_with(".gram")
        {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    (work, dict)
}

fn type_keys(text: &str) -> milanime::engine::UiSnapshot {
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in text.chars().filter(|c| *c != '\'') {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

#[test]
fn gram_never_hijacks_sentence_final_high_frequency_single_chars() {
    let (work, dict) = setup_dict("tail");
    let gram = dict.join("qwen14b-zh-hans.gram");
    assert!(gram.is_file(), "测试需要真实 .gram 资产: {gram:?}");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // 覆盖不同前文语境：代词/时间/指代/问候/人物。
    for (prefix, expected_prefix) in [
        ("women", "我们"),
        ("jintian", "今天"),
        ("zhege", "这个"),
        ("nihao", "你好"),
        ("mingtian", "明天"),
    ] {
        milanime::engine::reset();
        let before = type_keys(prefix);
        assert_eq!(
            before.candidates.first().map(String::as_str),
            Some(expected_prefix),
            "{prefix} 首选应保持 {expected_prefix}: {:?}",
            before.candidates.iter().take(5).collect::<Vec<_>>()
        );
        let (committed, _) = milanime::engine::select_snapshot(0);
        assert_eq!(committed, expected_prefix, "前文上屏失败: {prefix}");

        for (keys, expected) in [("he", "和"), ("zai", "在"), ("ye", "也"), ("ni", "你")] {
            let snap = type_keys(keys);
            assert_eq!(
                snap.candidates.first().map(String::as_str),
                Some(expected),
                "前文「{committed}」后输入 {keys} 首选不得被 .gram 劫持为语气词: {:?}",
                snap.candidates.iter().take(6).collect::<Vec<_>>()
            );
            // 上屏后再测下一个单字，确保没有残留组字串干扰（同时让前文继续累积）。
            let (selected, _) = milanime::engine::select_snapshot(0);
            assert_eq!(selected, expected, "上屏 {keys} 失败");
        }
    }

    milanime::engine::reset();
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
