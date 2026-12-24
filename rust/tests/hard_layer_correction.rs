//! v0.9.103 准确纠错硬分层回归：
//! 精确匹配永远占据首屏，模糊/补全/纠错/辅助来源只能按桶依次排在其后；
//! 累计频率与神经重排均不得让低优先级桶跨桶压过精确候选。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-layer-{}-{}", tag, std::process::id()));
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

fn layers(snap: &milanime::engine::UiSnapshot) -> Vec<u8> {
    snap.sources.iter().map(|&s| match s {
        milanime::engine::CAND_SOURCE_EXACT
            | milanime::engine::CAND_SOURCE_JIANPIN
            | milanime::engine::CAND_SOURCE_FUZZY => 0,
        milanime::engine::CAND_SOURCE_COMPLETION => 1,
        milanime::engine::CAND_SOURCE_CORRECTION => 2,
        _ => 3,
    }).collect()
}

fn type_snapshot(text: &str) -> milanime::engine::UiSnapshot {
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in text.chars() {
        if ch != '\'' { snap = milanime::engine::push_key_snapshot(&ch.to_string()); }
    }
    snap
}

fn assert_non_decreasing(snap: &milanime::engine::UiSnapshot, tag: &str) {
    let ls = layers(snap);
    assert_eq!(ls.len(), snap.candidates.len(), "{tag}: sources 必须与候选一一对应");
    for i in 1..ls.len() {
        assert!(ls[i] >= ls[i - 1], "{tag}: 硬分层被打乱 index {i}: {:?} -> {:?}\n{:?}\n{:?}", ls[i - 1], ls[i], snap.sources, snap.candidates);
    }
    assert!(snap.candidates.len() <= 40, "{tag}: 候选不得超过 40");
}

#[test]
fn exact_candidates_stay_first_across_clean_and_noisy_inputs() {
    let (work, dict) = setup_dict("order");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    // 干净输入：精确桶必须包含真实精确候选并占据首位，低优先级桶不得跨桶。
    for (input, expected) in [
        ("nihao", "你好"),
        ("zhongguo", "中国"),
        ("xiexie", "谢谢"),
        ("women", "我们"),
        ("gongyuan", "公园"),
    ] {
        let snap = type_snapshot(input);
        assert_non_decreasing(&snap, input);
        assert_eq!(snap.candidates.first().map(String::as_str), Some(expected), "{input} 精确首选不得被覆盖: {:?}", snap.candidates.first());
        assert_eq!(snap.sources.first().copied(), Some(milanime::engine::CAND_SOURCE_EXACT), "{input} 首选来源应为精确");
    }
    // 带多余尾字母的笔误：多打的尾字母硬拼成的字面句（“中国哦”）降为动态层，
    // 删去重复字母后的纠错整词「中国」居首，不得被字面句压住。
    let dup = type_snapshot("zhongguoo");
    assert_non_decreasing(&dup, "zhongguoo");
    assert_eq!(dup.candidates.first().map(String::as_str), Some("中国"), "zhongguoo 首选应为纠错整词 中国: {:?}", dup.candidates);
    assert_eq!(dup.sources.first().copied(), Some(milanime::engine::CAND_SOURCE_CORRECTION));
    if let Some(pos) = dup.candidates.iter().position(|w| w == "中国哦") {
        assert!(layers(&dup)[pos] >= 3, "字面多打句 中国哦 应降为动态层，不得进入精确桶");
    }
    // 模糊音串：模糊整词与精确同层按词频竞争，zongguo 的「中国」应压过低质替补整句。
    let fuzzy = type_snapshot("zongguo");
    assert_non_decreasing(&fuzzy, "zongguo");
    assert_eq!(fuzzy.candidates.first().map(String::as_str), Some("中国"), "zongguo 模糊首选应为中国: {:?}", fuzzy.candidates.iter().take(8).collect::<Vec<_>>());
    assert_eq!(fuzzy.sources.first().copied(), Some(milanime::engine::CAND_SOURCE_FUZZY));
    // 单音节 s/sh：si 应召回「是/时」等 sh 高频字并与精确字按词频混合。
    let si = type_snapshot("si");
    assert_non_decreasing(&si, "si");
    assert_eq!(si.candidates.first().map(String::as_str), Some("是"), "si 模糊首选应为是: {:?}", si.candidates.iter().take(8).collect::<Vec<_>>());
    assert!(si.candidates.iter().take(10).any(|w| w == "时"), "si 应召回时");
    // un/ong 单音节同样可见；k/g 不再模糊。
    let kai = type_snapshot("kai");
    assert!(!kai.candidates.iter().take(40).any(|w| w == "该" || w == "改"), "kai 不应召回该/改: {:?}", kai.candidates.iter().take(12).collect::<Vec<_>>());
    let dun = type_snapshot("dun");
    assert!(dun.candidates.iter().take(5).any(|w| w == "东" || w == "动"), "dun 应召回东/动: {:?}", dun.candidates.iter().take(8).collect::<Vec<_>>());
    // 非法错拼：原 vendor 纠错整句（如“您靠”）不得排在精确/简拼/补全之前。
    let typo = type_snapshot("nihkao");
    assert_non_decreasing(&typo, "nihkao");
    assert!(!typo.candidates.is_empty());
    // 简拼：真简拼属于精确/简拼主桶。
    let jp = type_snapshot("hll");
    assert_non_decreasing(&jp, "hll");
    assert_eq!(jp.candidates.first().map(String::as_str), Some("回来了"));
    assert_eq!(jp.sources.first().copied(), Some(milanime::engine::CAND_SOURCE_JIANPIN));

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
