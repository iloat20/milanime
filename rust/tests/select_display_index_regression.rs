//! 回归：展示快照经过去重 + 神经重排后顺序会与引擎原始候选表不同；
//! 点击候选必须按展示下标对应的「词」去选原始候选，不能直接拿展示下标调用 Session::select。
//! 真机反馈：输入 sj 后点「设计」却上屏行内时间「下午5:08」；行内日期/时间/星期/农历都会进入同一快照。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-select-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() { continue; }
        std::fs::copy(entry.path(), dict.join(entry.file_name())).unwrap();
    }
    (work, dict)
}

fn snapshot_for(input: &str) -> milanime::engine::UiSnapshot {
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in input.chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

#[test]
fn displayed_candidate_index_commits_the_same_word_across_dynamic_inputs() {
    let (work, dict) = setup_dict("all");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // 多种会混入行内动态候选（日期/时间/星期/农历）及普通词组的输入
    for input in ["sj", "rq", "xq", "nongli", "riqi", "shijian", "jintian"] {
        let base = snapshot_for(input);
        assert!(!base.candidates.is_empty(), "{input} 应有候选");
        // 覆盖前排动态候选、被重排挪动的普通词与尾部若干位（去重/重排最容易错位的区域）
        let mut probes: Vec<usize> = (0..base.candidates.len().min(12)).collect();
        if base.candidates.len() > 12 {
            probes.push(base.candidates.len() / 2);
            probes.push(base.candidates.len() - 1);
        }
        for &idx in &probes {
            let shown = snapshot_for(input);
            let expected = shown.candidates[idx].clone();
            let (text, after) = milanime::engine::select_snapshot(idx);
            if text.is_empty() && after.composing {
                // 「🕒时间」「📅日期」菜单入口：设计为打开日期/时间选择页，不上屏任何文本
                assert!(expected.contains("时间") || expected.contains("日期") || expected.starts_with('🕒') || expected.starts_with('📅'),
                    "输入 {input} 点第 {idx} 位「{expected}」意外没有上屏");
            } else {
                assert_eq!(text, expected, "输入 {input} 点展示第 {idx} 位「{expected}」上屏了别的词");
            }
        }
    }

    // 明确覆盖真机 sj 场景：设计 与 行内时间候选同时存在
    let sj = snapshot_for("sj");
    let design_idx = sj.candidates.iter().position(|w| w == "设计").expect("sj 候选应含「设计」");
    let time_word = sj.candidates.iter().find(|w| w.contains("下午") || w.contains(':')).expect("sj 应含行内时间候选").clone();
    let (text, _) = milanime::engine::select_snapshot(design_idx);
    assert_eq!(text, "设计", "点设计不得上屏时间候选 {time_word}");
    let sj2 = snapshot_for("sj");
    let time_idx = sj2.candidates.iter().position(|w| w == &time_word).unwrap();
    assert_eq!(milanime::engine::select_snapshot(time_idx).0, time_word, "点时间候选应上屏它本身");

    // 联想态：选词后快照候选也要按展示下标正确选中（预测列表同样经过快照打包）
    milanime::engine::reset();
    let _ = milanime::engine::push_key_snapshot("n");
    let _ = milanime::engine::push_key_snapshot("i");
    let (_, after) = milanime::engine::select_snapshot(0);
    if after.candidates.len() >= 4 {
        let pred_expected = after.candidates[after.candidates.len() - 1].clone();
        let pi = after.candidates.len() - 1;
        // 不重复触发组字：直接对当前引擎状态按展示下标选预测词
        let (ptext, _) = milanime::engine::select_snapshot(pi);
        assert_eq!(ptext, pred_expected, "联想态点展示下标应命中同一预测词");
    }

    // v0.9.98 回归：选词后异步联想 pending 尚未回填 → reset → 输入新拼音，不得把旧联想（prediction rows）
    // 回填成新组字快照（修复前 shown.candidates.len()==5 且下标越界）。
    milanime::engine::reset();
    for ch in "nihao".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    let (commit, _) = milanime::engine::select_snapshot(0);
    assert!(!commit.is_empty(), "选词应上屏");
    milanime::engine::reset();
    let mut fresh = milanime::engine::UiSnapshot::default();
    for ch in "ni".chars() { fresh = milanime::engine::push_key_snapshot(&ch.to_string()); }
    assert!(fresh.composing && !fresh.prediction, "reset 后新输入必须是组字态，不得残留旧联想");
    assert!(!fresh.candidates.is_empty() && fresh.candidates.len() > 5, "新输入候选不得被旧联想 5 行覆盖");
    assert!(fresh.candidates.iter().any(|w| w == "你" || w == "尼" || w == "呢" || w == "泥" || w == "拟"), "应回到 ni 的正常候选");

    milanime::engine::reset();
    let _ = std::fs::remove_dir_all(work);
}
