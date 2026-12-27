//! 上屏后联想应给足常用搭配（上限 48），只含中文、不混普通英文。
use std::path::{Path, PathBuf};
use msime_engine::{Command, DictionaryAccess, FuzzyPinyinOptions, Session, SessionOptions, prepare_runtime_paths_without_english};

fn session(tag: &str) -> (Session, PathBuf) {
    let dict = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-pred-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let paths = prepare_runtime_paths_without_english(&dict, &work.join("user"), &work.join("cache"), "eval").unwrap();
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut o = SessionOptions::new(paths);
    o.learning = true;
    o.next_word_prediction = true;
    o.fuzzy_pinyin = FuzzyPinyinOptions { rules: 0 };
    (Session::new(o).unwrap(), work)
}

#[test]
fn prediction_after_commit_is_rich_chinese_only() {
    let (mut s, work) = session("rich");
    for b in b"wo" { s.character(*b, false); }
    s.command(Command::CommitCandidate);
    let snap = s.display_snapshot();
    assert!(snap.prediction, "上屏后应进入联想态");
    let words: Vec<String> = snap.candidates.iter().map(|c| c.word.to_string()).collect();
    assert!(words.len() >= 24, "联想词过少: {} -> {:?}", words.len(), words);
    assert!(words.len() <= 48);
    assert!(words.iter().any(|w| w == "们"), "我 后应有 我们/我 们: {:?}", &words[..words.len().min(10)]);
    assert!(words.iter().any(|w| w == "的"), "高频搭配 我的 应靠前");
    for w in &words {
        assert!(w.chars().all(|c| c >= '\u{4e00}' && c <= '\u{9fff}'), "联想不得混入英文/符号: {}", w);
    }
    let _ = std::fs::remove_dir_all(work);
}
