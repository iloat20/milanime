//! v0.9.154 万象式错音/错字提示回归：错误码召回目标词、正音提示、直接上屏。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-cuoyin-{}-{}", tag, std::process::id()));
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

#[test]
fn wrong_code_promotes_target_word_and_returns_pronunciation_hint() {
    let (work, dict) = setup_dict("hint");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    // 错音同字母：模板常被误打成 mó bǎn，应提到首位并提示 mú bǎn。
    let snap = type_snapshot("moban");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("模板"), "moban 首位应为模板: {:?}", snap.candidates.iter().take(6).collect::<Vec<_>>());
    assert_eq!(milanime::cuoyin::hint_for("mo'ban", "模板"), "mú bǎn");
    // 错码不同字母：东庠岛正确读音 xiáng，用户打 dong yang dao 也能召回。
    let snap2 = type_snapshot("dongyangdao");
    assert!(snap2.candidates.iter().take(8).any(|w| w == "东庠岛"), "dongyangdao 应召回东庠岛: {:?}", snap2.candidates.iter().take(8).collect::<Vec<_>>());
    assert_eq!(milanime::cuoyin::hint_for("dong'yang'dao", "东庠岛"), "东庠(xiáng)岛");
    // 正确码不触发错误码提示（modan 类不存在；东庠岛正确码 dongxiangdao 不显示错误码提示）。
    assert_eq!(milanime::cuoyin::hint_for("dongxiangdao", "东庠岛"), "");
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn selecting_promoted_cuoyin_word_commits_and_clears_preedit() {
    let (work, dict) = setup_dict("select");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    for ch in "dongyangdao".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    let (text, after) = milanime::engine::select_snapshot(0);
    assert_eq!(text, "东庠岛");
    assert!(after.preedit.is_empty(), "上屏错音提示词后应清空预编辑，实际={}", after.preedit);
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
