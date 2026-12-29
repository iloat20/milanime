//! v0.9.239 现代语境词与现代同音词校准回归（真实词典、真实 Session，产品默认 10 组模糊音）。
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

fn dict_dir() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict")
}

fn make_session(tag: &str) -> (Session, PathBuf) {
    let work = std::env::temp_dir().join(format!("milanime-modern-v10-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let paths = prepare_runtime_paths_without_english(
        &dict_dir(),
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
    options.personal_context = true;
    options.quick_phrase_candidates = true;
    (Session::new(options).unwrap(), work)
}

fn top(session: &mut Session, input: &str) -> Vec<String> {
    session.command(Command::Cancel);
    for b in input.bytes() {
        session.character(b, false);
    }
    session
        .display_snapshot()
        .candidates
        .iter()
        .take(8)
        .map(|c| c.word.to_string())
        .collect()
}

#[test]
fn modern_v10_words_and_calibrated_homophones_lead_first_screen() {
    let (mut session, _work) = make_session("modern");
    for (input, expected) in [
        ("tongyiqianwen", "通义千问"),
        ("pangdonglai", "胖东来"),
        ("ganfan", "干饭"),
        ("fengdian", "风电"),
        ("xinxinggongyehua", "新型工业化"),
    ] {
        let rows = top(&mut session, input);
        assert_eq!(rows.first().map(String::as_str), Some(expected), "{input}: {rows:?}");
    }
    // 原始 Session 里 shuzhihua 会被纠错候选「手指画」插到前面（产品宿主路径会把它滤掉，数智化首位）；
    // 这里锁定数智化已抬权进入前三，未被同音「数值化」等挤出首屏。
    let rows = top(&mut session, "shuzhihua");
    assert!(rows.iter().take(3).any(|w| w == "数智化"), "shuzhihua: {rows:?}");
}
