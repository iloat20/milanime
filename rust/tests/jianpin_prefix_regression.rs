//! 回归：非法整串不得丢中间字母做单音节纠错，优先「合法简拼/声母前缀 + 合法全拼后缀」分段。
//! sji -> s + ji（司机/四季等）；dhui -> d + hui（都会/等会等）；siji/sj 不回归。
use std::path::{Path, PathBuf};
use msime_engine::{Command, DictionaryAccess, FuzzyPinyinOptions, Session, SessionOptions, fuzzy_rule, prepare_runtime_paths_without_english, request_autocorrect_mask};

const FUZZY_RULES: u32 = fuzzy_rule::Z_ZH | fuzzy_rule::C_CH | fuzzy_rule::S_SH | fuzzy_rule::N_L
    | fuzzy_rule::F_H | fuzzy_rule::R_L | fuzzy_rule::AN_ANG | fuzzy_rule::EN_ENG
    | fuzzy_rule::IN_ING | fuzzy_rule::IAN_IANG | fuzzy_rule::UAN_UANG
    | fuzzy_rule::UN_ONG;

fn make_session(tag: &str) -> (Session, PathBuf) {
    let dict = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-jp-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let paths = prepare_runtime_paths_without_english(&dict, &work.join("user"), &work.join("cache"), "eval").unwrap();
    let _a = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut opt = SessionOptions::new(paths);
    opt.learning = true;
    opt.fuzzy_pinyin = FuzzyPinyinOptions { rules: FUZZY_RULES };
    opt.autocorrect_types = request_autocorrect_mask(true, true);
    (Session::new(opt).unwrap(), work)
}

fn words(session: &mut Session, input: &str) -> Vec<String> {
    session.command(Command::Cancel);
    for b in input.bytes() { session.character(b, false); }
    session.display_snapshot().candidates.iter().map(|c| c.word.to_string()).collect()
}

#[test]
fn prefix_plus_complete_syllable_beats_single_syllable_correction() {
    let (mut s, w) = make_session("sji");
    let sji = words(&mut s, "sji");
    assert!(sji.iter().take(40).any(|x| x == "司机"), "sji 应在前面给出 司机: {:?}", &sji[..sji.len().min(12)]);
    assert!(sji.iter().take(40).any(|x| x == "四季"), "sji 应给出 四季");
    assert_ne!(sji.first().map(String::as_str), Some("四"), "不得被吞 j 后纠错成 si 单字");
    let dhui = words(&mut s, "dhui");
    assert!(dhui.iter().take(15).any(|x| x == "都会"), "dhui 应给出 都会: {:?}", &dhui[..dhui.len().min(8)]);
    assert!(dhui.iter().take(15).any(|x| x == "等会"), "dhui 应给出 等会");
    assert_ne!(dhui.first().map(String::as_str), Some("对"), "不得被吞 h 后纠错成 dui 单字");
    let siji = words(&mut s, "siji");
    assert_eq!(siji.first().map(String::as_str), Some("司机"), "siji 不回归");
    let sj = words(&mut s, "sj");
    assert!(sj.iter().take(10).any(|x| x == "时间"), "sj 不回归");
    let _ = std::fs::remove_dir_all(w);
}
