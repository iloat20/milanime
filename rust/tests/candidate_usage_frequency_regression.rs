//! v0.9.101 回归：
//! 1) 每键最多 40 个候选（单字母展开 / 普通候选 / 展示快照 / 选词下标映射一致）；
//! 2) 真正的累计频率排序：按 (编码/上下文, 候选词) 持久记录选择次数，按次数降序稳定排序，
//!    次数相同保持原有静态/神经/句模型顺序；A 选 3 次 > B 选 1 次（即使 B 后选），跨会话/重启保持；
//! 3) 单字、词组、单字母展开、模糊音、简拼均生效；重置学习数据清空计数；未使用词不被误伤。
use std::path::{Path, PathBuf};

use milanime::engine::UiSnapshot;

/// 复制真实词典（不含 4.5MiB 句模型，避免后台异步句模型回填带来的排序时序抖动；
/// 神经重排 msime-rerank.bin 仍保留，验证累计频率排序叠加在原有重排之后）。
fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!(
        "milanime-usage-{}-{}",
        tag,
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() {
            continue;
        }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".safetensors") {
            continue;
        }
        if name.ends_with(".db") || name.ends_with(".idx") || name.ends_with(".bin") {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    (work, dict)
}

fn candidates_for(input: &str) -> UiSnapshot {
    milanime::engine::reset();
    let mut snap = UiSnapshot::default();
    for ch in input.chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    assert!(!snap.prediction, "{input} 应为组字态");
    assert!(snap.candidates.len() <= 40, "{input} 候选不得超过 40: {}", snap.candidates.len());
    snap
}

/// 按当前展示快照中的下标选中指定词，返回实际上屏文本；用于验证选词映射未因学习重排错位。
fn pick_word(input: &str, word: &str) -> String {
    let snap = candidates_for(input);
    let idx = snap
        .candidates
        .iter()
        .position(|w| w == word)
        .unwrap_or_else(|| panic!("输入 {input} 候选未包含「{word}」: {:?}", snap.candidates));
    let (text, _) = milanime::engine::select_snapshot(idx);
    milanime::engine::reset();
    text
}

fn is_han(w: &str) -> bool {
    !w.is_empty() && w.chars().all(|c| ('\u{4e00}'..='\u{9fff}').contains(&c))
}

fn first_unused_candidate<'a>(snap: &'a UiSnapshot, used: &[&str], min_chars: usize) -> &'a str {
    snap.candidates
        .iter()
        .find(|w| is_han(w) && w.chars().count() >= min_chars && !used.contains(&w.as_str()))
        .map(String::as_str)
        .unwrap_or_else(|| panic!("找不到可用候选: {:?}", snap.candidates))
}

#[test]
fn cumulative_usage_orders_a3_before_b1_across_restart_and_reset_clears_counts() {
    let (work, dict) = setup_dict("ni");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");

    let base = candidates_for("ni");
    assert_eq!(base.candidates.len(), 40, "普通整句/词组候选应按 40 上限展示");
    let a = base.candidates[5].clone();
    let b = base.candidates[6].clone();
    assert_ne!(a, b);
    assert!(is_han(&a) && is_han(&b), "回归词应选单字: {a} {b}");

    // A 选 3 次、B 最后才选 1 次：真正累计次数排序应让 A 排在 B 前（不是最近选择的 B 优先）。
    for _ in 0..3 {
        assert_eq!(pick_word("ni", &a), a, "展示下标选词必须上屏同一词");
    }
    let after_a = candidates_for("ni");
    assert_eq!(after_a.candidates[0], a, "选 3 次后 A 应排第 1");
    assert!(after_a.candidates.len() <= 40);

    assert_eq!(pick_word("ni", &b), b, "展示下标选词必须上屏同一词");
    let learned = candidates_for("ni");
    assert_eq!(learned.candidates.len(), 40);
    assert_eq!(learned.candidates[0], a, "A(3次) 应压过更近但只选 1 次的 B");
    assert_eq!(learned.candidates[1], b, "B(1次) 应排第 2");
    assert_eq!(pick_word("ni", &b), b, "重排后展示下标仍必须正确映射到 B");

    // 未使用词不被误伤：过滤 A/B 后，其余候选保持原静态/神经顺序。
    let rest_before: Vec<&String> = base.candidates.iter().filter(|w| **w != a && **w != b).collect();
    let rest_after: Vec<&String> = learned.candidates.iter().filter(|w| **w != a && **w != b).collect();
    assert_eq!(rest_after, rest_before, "未使用候选的相对顺序不得改变");

    // 换会话/重启后仍保持累计排序。
    milanime::engine::shutdown();
    assert!(milanime::engine::init(dict_dir), "engine re-init failed");
    let restarted = candidates_for("ni");
    assert_eq!(restarted.candidates, learned.candidates, "重启后累计频率排序必须保持");

    // 用户配置页“重置学习数据”应清空计数，回到原始静态顺序。
    assert!(milanime::engine::reset_learning(), "reset_learning failed");
    let cleared = candidates_for("ni");
    assert_eq!(cleared.candidates, base.candidates, "重置学习数据后累计次数与排序应清空");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn single_letter_expansion_uses_forty_cap_and_learned_char_rises_to_front() {
    let (work, dict) = setup_dict("single");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");

    let base = candidates_for("n");
    assert_eq!(base.candidates.len(), 40, "单字母展开必须收敛为 40 个候选");
    let a = base.candidates[8].clone();
    let b = base.candidates[9].clone();
    assert_ne!(a, b);
    assert!(a.chars().count() == 1 && b.chars().count() == 1);

    for _ in 0..2 {
        assert_eq!(pick_word("n", &a), a);
    }
    assert_eq!(pick_word("n", &b), b);
    // 单字母再次按键仍走展开路径（expand_single_letter_from_buf），快照须保持 40 上限并应用累计排序。
    let learned = candidates_for("n");
    assert_eq!(learned.candidates.len(), 40);
    assert_eq!(learned.candidates[0], a, "单字母展开快照里 A(2次) 应排第 1");
    assert_eq!(learned.candidates[1], b, "单字母展开快照里 B(1次) 应排第 2");

    // 重复读取当前快照（不按键）保持同一累计排序，不被重新展开打回原顺序。
    let same = milanime::engine::snapshot();
    assert_eq!(same.candidates, learned.candidates);

    milanime::engine::shutdown();
    assert!(milanime::engine::init(dict_dir), "engine re-init failed");
    let restarted = candidates_for("n");
    assert_eq!(restarted.candidates.len(), 40);
    assert_eq!(restarted.candidates[0], a, "重启后单字母展开累计排序保持");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn phrase_fuzzy_and_jianpin_usage_ranking_persist_and_reset_clears_all() {
    let (work, dict) = setup_dict("contexts");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");

    // 1) 词组/整句（完整全拼 nihao）：选一个非首选双字词
    let base_nihao = candidates_for("nihao");
    assert!(base_nihao.candidates.len() > 1);
    assert!(base_nihao.candidates.len() <= 40);
    let phrase = first_unused_candidate(&base_nihao, &[base_nihao.candidates[0].as_str()], 2).to_owned();
    for _ in 0..2 {
        assert_eq!(pick_word("nihao", &phrase), phrase);
    }
    let learned_nihao = candidates_for("nihao");
    assert_eq!(learned_nihao.candidates[0], phrase, "词组累计选择后应稳定置前");

    // 2) 模糊音（z/zh 模糊串 zongguo）：v0.9.125 模糊与精确同层竞争，累计次数可把用户选过的词提到首位。
    let base_fuzzy = candidates_for("zongguo");
    assert!(base_fuzzy.candidates.len() >= 2, "模糊音串应有至少 2 个候选: {:?}", base_fuzzy.candidates);
    assert_eq!(base_fuzzy.candidates[0], "中国", "zongguo 首选应为模糊整词中国");
    assert_eq!(base_fuzzy.sources[0], milanime::engine::CAND_SOURCE_FUZZY);
    let fuzzy_word = base_fuzzy.candidates[1].clone();
    let first_fuzzy_pos = |snap: &milanime::engine::UiSnapshot| {
        snap.sources.iter().position(|&s| s == milanime::engine::CAND_SOURCE_FUZZY)
    };
    assert!(first_fuzzy_pos(&base_fuzzy).is_some(), "zongguo 应有模糊来源候选");
    for _ in 0..2 {
        assert_eq!(pick_word("zongguo", &fuzzy_word), fuzzy_word);
    }
    let learned_fuzzy = candidates_for("zongguo");
    assert_eq!(learned_fuzzy.candidates[0], fuzzy_word, "同层内累计频率应把选过的模糊候选提到首位");

    // 3) 声母简拼（zg）：选一个非首选汉字词
    let base_jianpin = candidates_for("zg");
    assert!(base_jianpin.candidates.len() >= 2, "简拼 zg 应有至少 2 个候选: {:?}", base_jianpin.candidates);
    let jianpin_word = first_unused_candidate(&base_jianpin, &[base_jianpin.candidates[0].as_str()], 1).to_owned();
    for _ in 0..2 {
        assert_eq!(pick_word("zg", &jianpin_word), jianpin_word);
    }
    let learned_jianpin = candidates_for("zg");
    assert_eq!(learned_jianpin.candidates[0], jianpin_word, "简拼路径也应按累计次数排序");

    // 重启后三类上下文均保持
    milanime::engine::shutdown();
    assert!(milanime::engine::init(dict_dir), "engine re-init failed");
    assert_eq!(candidates_for("nihao").candidates[0], phrase, "重启后词组累计排序保持");
    let restarted_fuzzy = candidates_for("zongguo");
    assert_eq!(restarted_fuzzy.candidates[0], fuzzy_word, "重启后模糊同层累计排序保持");
    assert_eq!(candidates_for("zg").candidates[0], jianpin_word, "重启后简拼累计排序保持");

    // 重置学习数据清空全部累计计数，恢复原始顺序
    assert!(milanime::engine::reset_learning(), "reset_learning failed");
    assert_eq!(candidates_for("nihao").candidates, base_nihao.candidates, "重置后 nihao 应恢复原始顺序");
    assert_eq!(candidates_for("zongguo").candidates, base_fuzzy.candidates, "重置后 zongguo 应恢复原始顺序");
    assert_eq!(candidates_for("zg").candidates, base_jianpin.candidates, "重置后 zg 应恢复原始顺序");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn private_mode_keeps_learned_ranking_and_composition_but_mutes_new_writes() {
    let (work, dict) = setup_dict("privacy");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");

    let base = candidates_for("ni");
    let a = base.candidates[5].clone();
    let b = base.candidates[6].clone();
    assert_ne!(a, b);
    assert!(is_han(&a) && is_han(&b));

    // 公开输入里学习 A 两次，建立学习排序基线。
    for _ in 0..2 {
        assert_eq!(pick_word("ni", &a), a);
    }
    let learned = candidates_for("ni");
    assert_eq!(learned.candidates[0], a, "A 学习后应排第一");

    // 进入私有输入：只静音写入，不重建会话、不清当前组字，候选顺序保持学习后的结果。
    milanime::engine::reset();
    let mut composing = UiSnapshot::default();
    for ch in "ni".chars() {
        composing = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    let before_private = composing.clone();
    assert!(milanime::engine::set_learning_enabled(false));
    let in_private = milanime::engine::snapshot();
    assert_eq!(in_private.preedit, before_private.preedit, "静音写入不得清空当前组字");
    assert_eq!(in_private.candidates, before_private.candidates, "静音写入不得改变候选排序");
    assert_eq!(in_private.candidates[0], a, "私有输入仍应读到已学排序");

    // 私有输入中连续选 B 三次：排序保持 A 在前，B 的选择次数不得写入学习库。
    for _ in 0..3 {
        assert_eq!(pick_word("ni", &b), b);
    }
    let still_private = candidates_for("ni");
    assert_eq!(still_private.candidates, learned.candidates, "私有输入选择不得改变候选排序");

    // 恢复公开并重启：确认私有输入期间的选择没有持久化。
    assert!(milanime::engine::set_learning_enabled(true));
    milanime::engine::shutdown();
    assert!(milanime::engine::init(dict_dir), "engine re-init failed");
    let restarted = candidates_for("ni");
    assert_eq!(restarted.candidates, learned.candidates, "私有输入期间的选词不得写入持久化学习");

    // 公开输入里重新学习 B 三次，超过 A 的两次，确认写入开关恢复正常。
    for _ in 0..3 {
        assert_eq!(pick_word("ni", &b), b);
    }
    let after_public = candidates_for("ni");
    assert_eq!(after_public.candidates[0], b, "恢复公开后新选择应正常参与累计排序");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn hidden_words_sync_filters_rust_snapshot_and_restores_order() {
    let (work, dict) = setup_dict("hidden");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");

    let base = candidates_for("ni");
    assert!(base.candidates.len() >= 3);
    let victim = base.candidates[0].clone();

    // 隐藏词集合同步到 Rust 候选策略层后，当前快照重新生成并剔除该词，其余顺序不变。
    milanime::engine::set_hidden_words(vec![victim.clone()]);
    let filtered = candidates_for("ni");
    assert!(!filtered.candidates.contains(&victim), "隐藏词不得出现在 Rust 快照");
    assert_eq!(filtered.candidates, base.candidates[1..].to_vec(), "隐藏后其余候选顺序应保持不变");

    // 清空隐藏词集合并重新取快照，原候选与顺序恢复。
    milanime::engine::set_hidden_words(Vec::new());
    let restored = candidates_for("ni");
    assert_eq!(restored.candidates, base.candidates, "清空隐藏词后应恢复完整候选顺序");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
