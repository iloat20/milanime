//! v0.9.155：数字后量词调频 + 回头码掉头回归。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-wanrules-{}-{}", tag, std::process::id()));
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
    for ch in text.chars() { snap = milanime::engine::push_key_snapshot(&ch.to_string()); }
    snap
}

#[test]
fn classifier_after_digit_promotes_unit_word_only_with_numeric_context() {
    let (work, dict) = setup_dict("classifier");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::set_rescoring_context("买了3");
    let snap = type_snapshot("jin");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("斤"), "数字后 jin 首选应为斤: {:?}", snap.candidates.iter().take(8).collect::<Vec<_>>());
    milanime::engine::set_rescoring_context("今天天气很好");
    let snap2 = type_snapshot("jin");
    assert_ne!(snap2.candidates.first().map(String::as_str), Some("斤"), "非数字上下文不应把斤提到首位: {:?}", snap2.candidates.iter().take(8).collect::<Vec<_>>());
    milanime::engine::reset();
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn backspace_delete_all_then_retype_same_code_swaps_previous_word_down() {
    let (work, dict) = setup_dict("fallback");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::set_rescoring_context("");
    milanime::engine::reset();
    for ch in "nihao".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    let (text, _) = milanime::engine::select_snapshot(0);
    assert_eq!(text, "你好");
    // 模拟用户把刚上屏的「你好」两字整段退格删光。
    milanime::engine::note_backspace();
    milanime::engine::note_backspace();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in "nihao".chars() { snap = milanime::engine::push_key_snapshot(&ch.to_string()); }
    assert!(snap.candidates.len() >= 2, "候选不足两个无法掉头: {:?}", snap.candidates);
    assert_eq!(snap.candidates[1], "你好", "回头重打同码后上次选中的词应降到第二位: {:?}", snap.candidates.iter().take(6).collect::<Vec<_>>());
    assert_ne!(snap.candidates.first().map(String::as_str), Some("你好"));
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn previous_committed_word_promotes_its_following_word() {
    let (work, dict) = setup_dict("nextwordctx");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::set_rescoring_context("今天天气很好");
    let baseline = type_snapshot("jiyao");
    assert_eq!(baseline.candidates.first().map(String::as_str), Some("既要"), "无前词上下文时 jiyao 首选应为既要: {:?}", baseline.candidates.iter().take(8).collect::<Vec<_>>());

    milanime::engine::set_rescoring_context("会议室开会议");
    let contextual = type_snapshot("jiyao");
    assert_eq!(contextual.candidates.first().map(String::as_str), Some("纪要"), "「会议」后 jiyao 应提升下一词「纪要」: {:?}", contextual.candidates.iter().take(8).collect::<Vec<_>>());
    assert_eq!(contextual.candidates.iter().filter(|w| *w == "纪要").count(), 1, "候选不应重复: {:?}", contextual.candidates.iter().take(8).collect::<Vec<_>>());

    milanime::engine::set_rescoring_context("今天天气很好");
    assert_eq!(type_snapshot("haoma").candidates.first().map(String::as_str), Some("好吗"));
    milanime::engine::set_rescoring_context("我的手机");
    assert_eq!(type_snapshot("haoma").candidates.first().map(String::as_str), Some("号码"), "「手机」后 haoma 应提升号码: {:?}", type_snapshot("haoma").candidates.iter().take(8).collect::<Vec<_>>());
    milanime::engine::reset();
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn pronoun_context_keeps_lexicon_leader_for_single_char_homophones() {
    let (work, dict) = setup_dict("ma-after-pronoun");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    // 上下文末字「己」在字符模型里没有观察到到「马/吗」的 bigram；
    // 二级 charLM 不得仅凭 WFQ1 维基词频把低频「马」提到高频「吗」前。
    milanime::engine::set_rescoring_context("");
    let base = type_snapshot("ma");
    assert_eq!(base.candidates.first().map(String::as_str), Some("吗"), "无上下文 ma 首选应为吗: {:?}", base.candidates.iter().take(8).collect::<Vec<_>>());
    milanime::engine::set_rescoring_context("你自己");
    let snap = type_snapshot("ma");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("吗"), "你自己 + ma 首选应为吗: {:?}", snap.candidates.iter().take(8).collect::<Vec<_>>());
    assert_eq!(snap.candidates, base.candidates, "无观察到字符 bigram 时上下文不得改写单字候选顺序");
    milanime::engine::reset();
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn confident_exact_single_syllable_stays_first_over_fuzzy_neighbor() {
    let (work, dict) = setup_dict("ne-fuzzy-guard");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    // ne 的精确单字「呢」词频 262461，模糊 n/l 召回的「了」(le) 词频 1758342，约 6.7 倍；
    // 未达到一个数量级的模糊接管门槛，应保留精确「呢」首选（si → 是 等低置信精确仍可被接管）。
    milanime::engine::set_rescoring_context("");
    let base = type_snapshot("ne");
    assert_eq!(base.candidates.first().map(String::as_str), Some("呢"), "无上下文 ne 首选应为呢: {:?}", base.candidates.iter().take(8).collect::<Vec<_>>());
    assert!(base.candidates.iter().take(8).any(|w| w == "了"), "ne 仍应召回 n/l 模糊候选「了」: {:?}", base.candidates.iter().take(8).collect::<Vec<_>>());
    milanime::engine::set_rescoring_context("你自己");
    let ctx = type_snapshot("ne");
    assert_eq!(ctx.candidates.first().map(String::as_str), Some("呢"), "你自己 + ne 首选应为呢: {:?}", ctx.candidates.iter().take(8).collect::<Vec<_>>());
    assert_eq!(ctx.candidates, base.candidates, "无观察到字符 bigram 时上下文不得改动单字候选顺序");
    milanime::engine::reset();
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
