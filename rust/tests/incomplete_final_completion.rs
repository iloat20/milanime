//! 未打完韵母回归（真实词典、真实 Session，产品默认 10 组模糊音）：
//! - ni'ha → ni'hao 你好 这类末音节补全应压过整词模糊替换；
//! - bei'ji → 北京、shi'jia → 时间、zhong'gu → 中国 补齐后不得被精确同音词挡在首屏外；
//! - 精确读音完全一致的首选仍保持第一位，多音节长词不越级抢占。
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

fn make_session(tag: &str, rules: u32) -> (Session, PathBuf) {
    let work = std::env::temp_dir().join(format!("milanime-incomplete-{}-{}", tag, std::process::id()));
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
    options.fuzzy_pinyin = FuzzyPinyinOptions { rules };
    options.autocorrect_types = request_autocorrect_mask(true, true);
    options.personal_context = true;
    options.quick_phrase_candidates = true;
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
        .iter()
        .map(|c| c.word.to_string())
        .collect()
}

fn seat(words: &[String], word: &str) -> usize {
    words.iter().position(|w| w == word).unwrap_or_else(|| panic!("缺少 {word}: {words:?}"))
}

#[test]
fn incomplete_final_completions_enter_first_screen_without_stealing_exact_leader() {
    let (mut session, _work) = make_session("product", PRODUCT_FUZZY);

    let beiji = query(&mut session, "beiji");
    assert_eq!(beiji[0], "北极", "精确首位保持: {beiji:?}");
    assert!(seat(&beiji, "北京") < 8, "北京应进首屏: {beiji:?}");
    assert!(seat(&beiji, "北京") < seat(&beiji, "背记"), "北京应排在低频同音词前: {beiji:?}");

    let shijia = query(&mut session, "shijia");
    assert_eq!(shijia[0], "史家", "精确首位保持: {shijia:?}");
    assert!(seat(&shijia, "时间") < 8, "时间应进首屏: {shijia:?}");

    let zhonggu = query(&mut session, "zhonggu");
    assert_eq!(zhonggu[0], "中古", "精确首位保持: {zhonggu:?}");
    assert!(seat(&zhonggu, "中国") < 8, "中国应进首屏: {zhonggu:?}");

    let shangha = query(&mut session, "shangha");
    assert_eq!(shangha[0], "上海", "无精确同音词时取词频最高的补全词: {shangha:?}");
}

#[test]
fn incomplete_final_completion_beats_fuzzy_whole_word_when_nl_fh_enabled() {
    let (mut session, _work) = make_session("nlfh", PRODUCT_FUZZY | fuzzy_rule::N_L | fuzzy_rule::F_H);
    let niha = query(&mut session, "niha");
    assert_eq!(niha[0], "你好", "ni'ha → ni'hao 你好应压过模糊整词: {niha:?}");
    assert!(seat(&niha, "你好") < seat(&niha, "历法"), "你好应排在模糊替换前: {niha:?}");
}

#[test]
fn incomplete_single_syllable_prefix_leads_fuzzy_expansions() {
    let (mut session, _work) = make_session("single-prefix", PRODUCT_FUZZY);
    let chon = query(&mut session, "chon");
    assert!(seat(&chon, "充") < 5, "直接前缀补全的「充」应进前 5: {chon:?}");
    assert!(seat(&chon, "充") < seat(&chon, "从"), "直接前缀补全应先于模糊展开的「从」: {chon:?}");
}

#[test]
fn multi_syllable_incomplete_finals_complete_to_whole_word() {
    let (mut session, _work) = make_session("multi-prefix", PRODUCT_FUZZY);
    for input in ["zhon'gu", "zhongu", "zhonguo"] {
        let rows = query(&mut session, input);
        assert_eq!(rows.first().map(String::as_str), Some("中国"), "{input}: {rows:?}");
    }
}
