//! v0.9.154 万象式错音/错字提示回归：错误码召回目标词、正音提示、直接上屏。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-cuoyin-{}-{}", tag, std::process::id()));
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
    for ch in text.chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

#[test]
fn wrong_code_promotes_target_word_and_returns_pronunciation_hint() {
    let (work, dict) = setup_dict("hint");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    // 错音同字母：模板常被误打成 mó bǎn，应提到首位并提示 mú bǎn。
    let snap = type_snapshot("moban");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("模板"), "moban 首位应为模板: {:?}", snap.candidates.iter().take(6).collect::<Vec<_>>());
    assert_eq!(milanime::cuoyin::hint_for("mo'ban", "模板"), "mú bǎn");
    // 错码不同字母：东庠岛正确读音 xiáng，用户打 dong yang dao 也能召回。
    let snap2 = type_snapshot("dongyangdao");
    assert!(snap2.candidates.iter().take(8).any(|w| w == "东庠岛"), "dongyangdao 应召回东庠岛: {:?}", snap2.candidates.iter().take(8).collect::<Vec<_>>());
    assert_eq!(milanime::cuoyin::hint_for("dong'yang'dao", "东庠岛"), "东庠(xiáng)岛");
    // 正确码不触发错误码提示（modan 类不存在；东庠岛正确码 dongxiangdao 不显示错误码提示）。
    assert_eq!(milanime::cuoyin::hint_for("dongxiangdao", "东庠岛"), "");
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn rare_cuoyin_target_does_not_override_common_homophones() {
    let (work, dict) = setup_dict("weightgate");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    // 道行 275 vs 导航 25901：常见词仍是首选，错音提示仍可对目标词本身生效。
    let snap = type_snapshot("daohang");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("导航"), "daohang 首位应为导航: {:?}", snap.candidates.iter().take(6).collect::<Vec<_>>());
    assert_eq!(milanime::cuoyin::hint_for("dao'hang", "道行"), "dào héng");
    // 浚县/蔚县/谄媚等生僻错音目标不得压过均线/危险/鲜美。
    for (input, expected) in [("junxian", "均线"), ("weixian", "危险"), ("xianmei", "鲜美")] {
        let snap = type_snapshot(input);
        assert_eq!(snap.candidates.first().map(String::as_str), Some(expected), "{input} 首位应为{expected}: {:?}", snap.candidates.iter().take(6).collect::<Vec<_>>());
    }
    // 无常见整词的错码仍能召回目标词：dongyangdao → 东庠岛。
    let snap2 = type_snapshot("dongyangdao");
    assert!(snap2.candidates.iter().take(8).any(|w| w == "东庠岛"), "dongyangdao 应召回东庠岛: {:?}", snap2.candidates.iter().take(8).collect::<Vec<_>>());
    // 被门控的错音目标仍补到第 2 位，且可直接选中上屏（xianmei → 鲜美 / 谄媚）。
    let snap3 = type_snapshot("xianmei");
    assert_eq!(snap3.candidates.first().map(String::as_str), Some("鲜美"));
    assert_eq!(snap3.candidates.get(1).map(String::as_str), Some("谄媚"), "xianmei 第 2 位应为谄媚: {:?}", snap3.candidates.iter().take(5).collect::<Vec<_>>());
    let (text, _) = milanime::engine::select_snapshot(1);
    assert_eq!(text, "谄媚");
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn zero_initial_resegmentation_words_reach_top() {
    let (work, dict) = setup_dict("zeroinitial");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    for (input, expected) in [
        ("shujuanquan", "数据安全"),
        ("yuezhifu", "余额支付"),
        ("yuebuzu", "余额不足"),
        ("rongziyue", "融资余额"),
        ("lianrenminbi", "离岸人民币"),
        ("juanqimei", "举案齐眉"),
    ] {
        let snap = type_snapshot(input);
        assert_eq!(snap.candidates.first().map(String::as_str), Some(expected), "{input} 首位应为{expected}: {:?}", snap.candidates.iter().take(8).collect::<Vec<_>>());
    }
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn selecting_promoted_cuoyin_word_commits_and_clears_preedit() {
    let (work, dict) = setup_dict("select");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    for ch in "dongyangdao".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    let (text, after) = milanime::engine::select_snapshot(0);
    assert_eq!(text, "东庠岛");
    assert!(after.preedit.is_empty(), "上屏错音提示词后应清空预编辑，实际={}", after.preedit);
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
