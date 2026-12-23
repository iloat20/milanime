//! v0.9.159：项目补充人名不得压过常用词（h'h 首选应为「还会」而非「何欢」）。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-namepen-{}-{}", tag, std::process::id()));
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

#[test]
fn common_words_rank_above_supplementary_person_name_for_initials() {
    let (work, dict) = setup_dict("hh");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::set_rescoring_context("");
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in "h'h".chars() { snap = milanime::engine::push_key_snapshot(&ch.to_string()); }
    assert_eq!(snap.candidates.first().map(String::as_str), Some("还会"), "h'h 首选应为高频常用词「还会」: {:?}", snap.candidates.iter().take(10).collect::<Vec<_>>());
    assert_ne!(snap.candidates.first().map(String::as_str), Some("何欢"), "人名「何欢」不应抢占首选");
    assert!(snap.candidates.iter().position(|w| w == "何欢").is_some(), "补充人名应保留在候选池后部: {:?}", snap.candidates);
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
