//! 回归：v0.9.92 整句多读法候选只在长输入生效；短错拼保留原短词排序。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-sent-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() { continue; }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".db") || name.ends_with(".qj") || name.ends_with(".bin") || name.ends_with(".safetensors") || name.ends_with(".gram") {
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

#[test]
fn long_input_returns_multiple_sentence_readings_and_short_input_does_not_regress() {
    let (work, dict) = setup_dict("alts");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    let long = type_snapshot("bangzhuwanchengyijiankunnanrenwu");
    assert!(long.candidates.len() >= 2, "长句应有多个整句读法，实际={:?}", long.candidates);
    // 困难任务/一件困难任务是 v0.9.180 pin 的整词搭配，不再强求拆成「意见困难任务」这种非自然读法；
    // 另取同样带「一件」的长句验证整句多读法本身仍生效（帮助完成/帮主完成等替代路径）。
    assert!(long.candidates.iter().take(8).any(|w| w == "帮助完成一件困难任务"),
        "长句首选应为 帮助完成一件困难任务，Top8={:?}", long.candidates.iter().take(8).collect::<Vec<_>>());
    let alt = type_snapshot("bangzhuwanchengyijianhaoshi");
    assert!(alt.candidates.iter().take(8).any(|w| w == "帮助完成一件好事"),
        "长句多读法首选缺失，Top8={:?}", alt.candidates.iter().take(8).collect::<Vec<_>>());
    assert!(alt.candidates.iter().take(8).any(|w| w == "帮主完成一件好事"),
        "长句多读法应包含替代路径，Top8={:?}", alt.candidates.iter().take(8).collect::<Vec<_>>());

    // 短输入 pengyo（2 音节）只保留首条整句，朋友仍在前 5，不被近形整句变体挤出
    let short = type_snapshot("pengyo");
    assert!(short.candidates.iter().take(5).any(|w| w == "朋友"),
        "短输入不应被整句变体挤出，Top5={:?}", short.candidates.iter().take(5).collect::<Vec<_>>());

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
