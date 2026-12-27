//! 离线候选 dump（仅开发机使用，不进入 APK）。
//! 用法: cargo run --release --example host_dump -- <dict_dir> <pinyin1> [pinyin2 ...]
//! 逐串输出全量候选、数量，并标注是否包含指定单字。
use std::path::Path;
use msime_engine::{
    Command, DictionaryAccess, FuzzyPinyinOptions, Session, SessionOptions,
    fuzzy_rule, prepare_runtime_paths_without_english, request_autocorrect_mask,
};

const FUZZY_RULES: u32 = fuzzy_rule::Z_ZH
    | fuzzy_rule::C_CH
    | fuzzy_rule::S_SH
    | fuzzy_rule::N_L
    | fuzzy_rule::F_H
    | fuzzy_rule::R_L
    | fuzzy_rule::AN_ANG
    | fuzzy_rule::EN_ENG
    | fuzzy_rule::IN_ING
    | fuzzy_rule::IAN_IANG
    | fuzzy_rule::UAN_UANG
    | fuzzy_rule::UN_ONG;

/// 这些常用字用于校验单字覆盖是否进入快照。
const CHECK_CHARS: &[&str] = &["挤", "及", "即", "既", "计", "急", "积", "几", "暨", "季", "集", "机"];

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).expect("dict_dir").clone();
    let probes: Vec<String> = args.iter().skip(2).cloned().collect();
    assert!(!probes.is_empty(), "至少给一个拼音");

    let work = std::env::temp_dir().join("milanime_dump");
    let _ = std::fs::remove_dir_all(&work);
    let user = work.join("user");
    let cache = work.join("cache");
    let paths = prepare_runtime_paths_without_english(Path::new(&dict_dir), &user, &cache, "eval_dump").unwrap();
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut options = SessionOptions::new(paths);
    options.learning = true;
    options.fuzzy_pinyin = FuzzyPinyinOptions { rules: FUZZY_RULES };
    options.autocorrect_types = request_autocorrect_mask(true, true);
    options.personal_context = true;
    options.quick_phrase_candidates = true;
    options.next_word_prediction = true;
    let mut session = Session::new(options).unwrap();

    for probe in probes {
        session.command(Command::Cancel);
        for b in probe.bytes() {
            session.character(b, false);
        }
        let snap = session.display_snapshot();
        let words: Vec<String> = snap
            .candidates
            .iter()
            .map(|c| c.word.to_string())
            .collect();
        let hits: Vec<&str> = CHECK_CHARS
            .iter()
            .filter(|c| words.iter().any(|w| w == **c))
            .copied()
            .collect();
        let missing: Vec<&str> = CHECK_CHARS
            .iter()
            .filter(|c| !words.iter().any(|w| w == **c))
            .copied()
            .collect();
        println!("[probe {probe}] count={}", words.len());
        println!("  full={words:?}");
        println!("  hits={hits:?} missing={missing:?}");
    }
}
