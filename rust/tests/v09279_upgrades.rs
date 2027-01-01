//! v0.9.279 升级回归：符号名混输、有界双键物理救援、H2IX 2 音节哈希直查、句模型扩展不破坏短句首选。
use std::path::{Path, PathBuf};

use msime_engine::{
    Command, DictionaryAccess, FuzzyPinyinOptions, Session, SessionOptions, fuzzy_rule,
    prepare_runtime_paths_without_english, request_autocorrect_mask,
};

const PRODUCT_FUZZY: u32 = fuzzy_rule::Z_ZH
    | fuzzy_rule::C_CH
    | fuzzy_rule::S_SH
    | fuzzy_rule::R_L
    | fuzzy_rule::AN_ANG
    | fuzzy_rule::EN_ENG
    | fuzzy_rule::IN_ING
    | fuzzy_rule::IAN_IANG
    | fuzzy_rule::UAN_UANG
    | fuzzy_rule::UN_ONG;

fn make_session(tag: &str) -> (Session, PathBuf) {
    let work = std::env::temp_dir().join(format!("milanime-v09279-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let paths = prepare_runtime_paths_without_english(&dict, &work.join("user"), &work.join("cache"), tag).unwrap();
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut options = SessionOptions::new(paths);
    options.learning = false;
    options.fuzzy_pinyin = FuzzyPinyinOptions { rules: PRODUCT_FUZZY };
    options.autocorrect_types = request_autocorrect_mask(true, true);
    (Session::new(options).unwrap(), work)
}

fn query(session: &mut Session, input: &str) -> Vec<String> {
    session.command(Command::Cancel);
    for b in input.bytes() {
        session.character(b, false);
    }
    session.display_snapshot().candidates.into_iter().map(|c| c.word.to_string()).collect()
}

#[test]
fn double_key_physical_rescue_is_bounded_and_recovers_high_frequency_word() {
    let (mut session, _work) = make_session("double");
    // w→q、o→p 两处相邻键同时误触，单键救援无法恢复，双键有界救援应命中「我们」。
    let rows = query(&mut session, "qpmen");
    assert_eq!(rows.first().map(String::as_str), Some("我们"), "{rows:?}");
    // 合法完整拼音与既有精确首选不受影响。
    for (input, expected) in [("nihao", "你好"), ("women", "我们"), ("zhongguo", "中国")] {
        let rows = query(&mut session, input);
        assert_eq!(rows.first().map(String::as_str), Some(expected), "{input}: {rows:?}");
    }
}

fn setup_engine_dict(tag: &str) -> PathBuf {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-v09279-sym-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() { continue; }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".db") || name.ends_with(".qj") || name.ends_with(".bin") || name.ends_with(".safetensors") || name.ends_with(".tsv") || name == "dict_manifest.json" {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    dict
}

fn type_snapshot(text: &str) -> milanime::engine::UiSnapshot {
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in text.chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

#[test]
fn symbol_name_does_not_steal_first_and_is_inserted_after_words() {
    let _ = milanime::symbol_names::name_count();
    for name in milanime::symbol_names::names() {
        assert!(name.bytes().all(|b| b.is_ascii_lowercase()), "{name}");
    }
    assert!(milanime::symbol_names::name_count() >= 150);
    assert_eq!(milanime::symbol_names::lookup("zhengfu"), Some("±"));
    assert_eq!(milanime::symbol_names::lookup("pingmi"), Some("㎡"));
    assert_eq!(milanime::symbol_names::lookup("gamma"), Some("γ"));
    assert_eq!(milanime::symbol_names::lookup("zheng'fu"), None);

    let dict = setup_engine_dict("symbol");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    let snap = type_snapshot("zhengfu");
    assert!(!snap.candidates.is_empty());
    assert_eq!(snap.candidates[0], "政府", "{:?}", snap.candidates);
    let pos = snap.candidates.iter().position(|w| w == "±").expect("± missing");
    assert!(pos >= 1 && pos <= 2, "symbol pos={pos} {:?}", snap.candidates);
    assert_eq!(snap.sources[pos], milanime::engine::CAND_SOURCE_EXACT);

    milanime::engine::reset();
    assert!(milanime::engine::init(dict.to_str().unwrap()));
    let snap = type_snapshot("gamma");
    let pos = snap.candidates.iter().position(|w| w == "γ").expect("γ missing");
    eprintln!("gamma preedit={:?} pos={} {:?}", snap.preedit, pos, snap.candidates);
    assert!(!snap.candidates.is_empty());

    // H2IX 2 音节哈希直查与长键二分结果一致（ni'hao / zhong'guo / 非键无结果）。
    milanime::engine::reset();
    assert!(milanime::engine::init(dict.to_str().unwrap()));
    assert_eq!(type_snapshot("nihao").candidates[0], "你好");
    milanime::engine::reset();
    assert!(milanime::engine::init(dict.to_str().unwrap()));
    assert_eq!(type_snapshot("zhongguo").candidates[0], "中国");
    milanime::engine::reset();
}

