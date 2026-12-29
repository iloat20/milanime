//! 物理单键误触救援回归（真实词典、真实 Session）：
//! 单键相邻替换 / 相邻换位应救回高频整词，但不改合法完整拼音与既有精确首位。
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
    let work = std::env::temp_dir().join(format!("milanime-typo-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let paths = prepare_runtime_paths_without_english(
        &dict,
        &work.join("user"),
        &work.join("cache"),
        tag,
    )
    .unwrap();
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries)
        .unwrap()
        .unwrap();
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
    session
        .display_snapshot()
        .candidates
        .into_iter()
        .map(|c| c.word.to_string())
        .collect()
}

#[test]
fn physical_neighbor_and_transpose_rescue_high_frequency_words() {
    let (mut session, _work) = make_session("rescue");
    for (input, expected) in [
        ("womeb", "我们"),
        ("tameh", "他们"),
        ("yigw", "一个"),
        ("yinweu", "因为"),
        ("dqnshi", "但是"),
        ("supyi", "所以"),
        ("uaishi", "还是"),
        ("yinfi", "因此"),
        ("nave", "那个"),
        ("jiusih", "就是"),
    ] {
        let rows = query(&mut session, input);
        assert_eq!(rows.first().map(String::as_str), Some(expected), "{input}: {rows:?}");
    }
}

#[test]
fn physical_rescue_keeps_valid_full_pinyin_leaders() {
    let (mut session, _work) = make_session("protect");
    for (input, expected) in [("shijia", "史家"), ("zengzong", "曾总"), ("gongyu", "公寓")] {
        let rows = query(&mut session, input);
        assert_eq!(rows.first().map(String::as_str), Some(expected), "{input}: {rows:?}");
    }
}
