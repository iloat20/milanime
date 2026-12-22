//! 回归 v0.9.94：单字母/短拼音展开候选，补足被首屏 24 行上限暂存的单字。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-single-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() {
            continue;
        }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".db") || name.ends_with(".idx") || name.ends_with(".bin") || name.ends_with(".safetensors") {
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
fn single_initial_letters_expand_to_full_host_cap_and_keep_prefix_order() {
    let (work, dict) = setup_dict("expand");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    for (letter, old_top, cap) in [
        ("d", vec!["的", "得", "地", "对", "但", "等", "都", "到"], 40),
        ("s", vec!["是", "上", "说", "所", "随", "数", "书", "三"], 40),
        ("n", vec!["你", "年", "呢", "能", "那", "念", "哪", "内"], 40),
        ("a", vec!["啊", "按", "安", "哎", "案", "暗", "俺", "唉"], 34),
    ] {
        let snap = type_snapshot(letter);
        assert_eq!(snap.preedit, letter);
        // 一级字表严格收敛后，部分声母可用单字少于 40（如 a 仅 34），仍不得越过宿主上限 40。
        assert_eq!(snap.candidates.len(), cap, "{letter} 展开数量应与可用一级单字一致，实际 {:?}", snap.candidates);
        assert_eq!(&snap.candidates[..8], old_top.as_slice(), "{letter} 展开后前 8 顺序不得变化");
        let mut uniq = snap.candidates.clone();
        uniq.sort();
        uniq.dedup();
        assert_eq!(uniq.len(), snap.candidates.len(), "{letter} 候选必须去重");
        assert!(snap.candidates.iter().all(|w| !w.is_empty()));
        // 展开后第 25 个及以后仍有单字（此前被 24 行上限截掉）
        assert!(snap.candidates[24..].iter().all(|w| w.chars().count() == 1),
            "{letter} 展开尾部应仍是去重单字: {:?}", &snap.candidates[24..]);
    }

    // v0.9.95：合法音节错拼与末尾重复字母笔误由 probe 权重门禁确认（不硬编码词表）
    milanime::engine::reset();
    for ch in "zhonggou".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    let transposed = milanime::engine::probe_corrections("zhongguo");
    assert_eq!(transposed.first().map(String::as_str), Some("zhongguo"), "zhonggou 应探测到 zhongguo: {:?}", transposed);
    assert_eq!(transposed.get(1).map(String::as_str), Some("中国"));
    // 正常正确串 zhongguo 的换位探针必须被权重门禁拒绝，不改动首选
    milanime::engine::reset();
    for ch in "zhongguo".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    assert!(milanime::engine::probe_corrections("zhonggou").is_empty(), "正常 zhongguo 不得被 zhonggou 换位覆盖");
    // 末尾重复字母：删掉最后一个 o 后，正确整句词频与带「哦」错串接近也应按精确音节长度优先
    milanime::engine::reset();
    for ch in "jintiantianqizhenhaoo".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    let dup_tail = milanime::engine::probe_corrections("jintiantianqizhenhao");
    assert_eq!(dup_tail.first().map(String::as_str), Some("jintiantianqizhenhao"), "末尾重复 o 应识别为删一字母: {:?}", dup_tail);
    assert_eq!(dup_tail.get(1).map(String::as_str), Some("今天天气真好"));

    // 多字母路径不得误触发/回归：常见双拼仍是词候选而非单字堆
    let nihao = type_snapshot("nihao");
    assert!(nihao.candidates.iter().take(8).any(|w| w == "你好"),
        "nihao 应保留 你好，Top8={:?}", nihao.candidates.iter().take(8).collect::<Vec<_>>());
    assert!(nihao.candidates.len() <= 40);

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn backspace_to_single_letter_reexpands_and_plain_snapshot_is_stable() {
    let (work, dict) = setup_dict("backspace");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    milanime::engine::reset();
    let _ = milanime::engine::push_key_snapshot("n");
    let _ = milanime::engine::push_key_snapshot("i");
    let back = milanime::engine::push_key_snapshot("backspace");
    assert_eq!(back.preedit, "n");
    assert_eq!(back.candidates.len(), 40, "删除回单字母 n 后也应展开到 40");

    // 重复读取当前快照（不按键）保持同样 40 条且不重复请求引擎展开导致状态损坏
    let again = milanime::engine::snapshot();
    assert_eq!(again.preedit, "n");
    assert_eq!(again.candidates, back.candidates);
    // 多次重复快照仍稳定（expanded_initial 标记命中，不反复调用 expand_initial_candidates）
    for _ in 0..20 {
        let s = milanime::engine::snapshot();
        assert_eq!(s.candidates, back.candidates);
    }
    // 选中上屏后重开同字母组字（会 commit 并清空字典缓存），仍应展开到 40 且顺序一致
    let committed = milanime::engine::select(0);
    assert!(!committed.is_empty());
    let reopened = milanime::engine::push_key_snapshot("n");
    assert_eq!(reopened.preedit, "n");
    assert_eq!(reopened.candidates.len(), 40);
    assert_eq!(reopened.candidates, back.candidates);
    // reset/退格切换后再次输入同一字母也不回归
    milanime::engine::reset();
    let after_reset = milanime::engine::push_key_snapshot("n");
    assert_eq!(after_reset.candidates, back.candidates);

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
