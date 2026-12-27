//! 全拼模糊音开启/关闭对照回归（真实词典、真实引擎 Session）：
//! - 开启：zongguo 出「中国」(zh/z)，sinan 出「石栏」(sh/s)，fang 出 h 声母模糊词，j't'b 简拼仍出「津贴表」；
//! - 关闭：上述非字面拼音不得出现模糊命中（zongguo 无「中国」、sinan 无「石栏」），gao 字面候选仍正常。
use std::path::{Path, PathBuf};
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

fn dict_dir() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict")
}

fn make_session(tag: &str, rules: u32) -> (Session, PathBuf) {
    let work = std::env::temp_dir().join(format!("milanime-fuzzy-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let user = work.join("user");
    let cache = work.join("cache");
    let paths = prepare_runtime_paths_without_english(&dict_dir(), &user, &cache, tag).unwrap();
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut options = SessionOptions::new(paths);
    options.learning = true;
    options.fuzzy_pinyin = FuzzyPinyinOptions { rules };
    options.autocorrect_types = request_autocorrect_mask(true, true);
    options.personal_context = true;
    options.quick_phrase_candidates = true;
    let session = Session::new(options).unwrap();
    (session, work)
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

fn has(words: &[String], word: &str) -> bool {
    words.iter().any(|w| w == word)
}

#[test]
fn fuzzy_enabled_matches_and_disabled_is_strict() {
    let (mut on, work_on) = make_session("on", FUZZY_RULES);
    let on_zongguo = query(&mut on, "zongguo");
    assert!(has(&on_zongguo, "中国"), "zongguo 应模糊匹配「中国」(zh/z)");
    let on_sinan = query(&mut on, "sinan");
    assert!(has(&on_sinan, "石栏") || has(&on_sinan, "侍郎"), "sinan 应模糊匹配 sh 声母 (sh/s)");
    let on_fang = query(&mut on, "fang");
    assert!(
        has(&on_fang, "航") || has(&on_fang, "行"),
        "fang 应模糊匹配 h 声母 (f/h), got top={:?}",
        on_fang.iter().take(10).collect::<Vec<_>>()
    );
    let on_abbr = query(&mut on, "j't'b");
    assert!(has(&on_abbr, "津贴表"), "开启模糊音后 j't'b 简拼仍应出「津贴表」");
    let on_gao = query(&mut on, "gao");
    assert!(has(&on_gao, "高") && has(&on_gao, "搞"), "gao 首选区应有 高/搞");
    assert!(!has(&on_gao, "gaol"), "gao 合法拼音不得混入 gaol");

    let (mut off, work_off) = make_session("off", 0);
    let off_zongguo = query(&mut off, "zongguo");
    assert!(!has(&off_zongguo, "中国"), "关闭模糊音后 zongguo 不得出「中国」");
    let off_sinan = query(&mut off, "sinan");
    assert!(!has(&off_sinan, "石栏"), "关闭模糊音后 sinan 不得出「石栏」");
    let off_gao = query(&mut off, "gao");
    assert!(has(&off_gao, "高") && has(&off_gao, "搞"), "关闭模糊音后 gao 字面候选仍正常");
    let off_abbr = query(&mut off, "j't'b");
    assert!(has(&off_abbr, "津贴表"), "关闭模糊音后 j't'b 简拼仍应出「津贴表」");

    let _ = std::fs::remove_dir_all(work_on);
    let _ = std::fs::remove_dir_all(work_off);
}
